// Device access over the host's `hermes-mobile-device-access` plugin
// (protocol_version 2, docs/device-tools.md). The host's agent calls tools
// such as mobile_calendar_events; the plugin queues a request for a paired
// device. This service pairs the phone with the connected host, claims those
// requests while the app is open, runs them natively (DeviceBridge.kt) and
// posts the results. Nothing is sent while every source is off.
import 'dart:async';
import 'dart:convert';
import 'dart:math';

import 'package:crypto/crypto.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:http/http.dart' as http;
import 'package:uuid/uuid.dart';

import 'connection_manager.dart';

/// One dashboard request; production uses [DashboardClient.apiRequest].
typedef DeviceBridgeRequest =
    Future<http.Response> Function(
      String method,
      String endpoint, {
      Object? body,
      Map<String, String>? queryParameters,
      Map<String, String>? headers,
    });

/// The native side (DeviceAccessChannel): what the phone shares and runs.
class DeviceBridgePlatform {
  const DeviceBridgePlatform();

  static const channel = MethodChannel(
    'com.hermesagent.hermes_android/device_access',
  );

  Future<Map<String, dynamic>> capabilities() async => _map(
    await channel.invokeMapMethod<String, dynamic>('capabilities') ?? {},
  );

  Future<Map<String, dynamic>> execute(
    String id,
    String operation,
    Map<String, dynamic> arguments,
  ) async => _map(
    await channel.invokeMapMethod<String, dynamic>('execute', {
          'id': id,
          'operation': operation,
          'arguments': arguments,
        }) ??
        const {'status': 'failed', 'error': 'No result from the phone.'},
  );

  Future<void> rollback(String id) =>
      channel.invokeMethod<void>('rollback', {'id': id});

  static Map<String, dynamic> _map(Map<Object?, Object?> raw) =>
      jsonDecode(jsonEncode(raw)) as Map<String, dynamic>;
}

/// What Settings → Device access shows about the host link.
@immutable
class DeviceBridgeState {
  const DeviceBridgeState(this.text, {this.sharing = false});
  final String text;
  final bool sharing;
}

class DeviceBridgeService with WidgetsBindingObserver {
  DeviceBridgeService({
    DeviceBridgePlatform platform = const DeviceBridgePlatform(),
    CredentialStore? store,
    DeviceBridgeRequest Function(SavedConnection)? transport,
    this.pollInterval = const Duration(seconds: 3),
    this.registrationInterval = const Duration(minutes: 5),
    DateTime Function()? clock,
  }) : _platform = platform,
       _store = store ?? FlutterSecureCredentialStore(),
       _transport = transport ?? _dashboard,
       _clock = clock ?? DateTime.now;

  static final shared = DeviceBridgeService();
  static const plugin = 'plugins/hermes-mobile-device-access';
  static const writes = {'alarms.create', 'timers.start', 'alarms.cancel'};
  static const _maxResultChars = 120000;

  final DeviceBridgePlatform _platform;
  final CredentialStore _store;
  final DeviceBridgeRequest Function(SavedConnection) _transport;
  final Duration pollInterval;
  final Duration registrationInterval;
  final DateTime Function() _clock;

  final state = ValueNotifier(
    const DeviceBridgeState('Not connected to a Hermes host.'),
  );

  SavedConnection? _connection;
  DeviceBridgeRequest? _request;
  bool _observing = false;
  bool _foreground = true;
  int _epoch = 0;
  Timer? _timer;
  Future<void>? _flight;
  bool _again = false;
  // Per attached connection: the host's answer to /setup and the last
  // registration this phone sent (so a change re-registers at once).
  bool? _hostSupported;
  String? _registered;
  DateTime? _registeredAt;

  static DeviceBridgeRequest _dashboard(SavedConnection c) {
    final client = DashboardClient.fromConnection(c);
    return (
      method,
      endpoint, {
      body,
      queryParameters,
      headers,
    }) => client.apiRequest(
      method,
      endpoint,
      body: body,
      queryParameters: queryParameters,
      headers: headers,
    );
  }

  /// The connection the app shows now; null when signed out.
  void attach(SavedConnection? connection) {
    if (!_observing) {
      _observing = true;
      WidgetsBinding.instance.addObserver(this);
      final lifecycle = WidgetsBinding.instance.lifecycleState;
      _foreground = lifecycle == null || lifecycle == AppLifecycleState.resumed;
    }
    if (connection?.id == _connection?.id &&
        connection?.desktopGatewayUrl == _connection?.desktopGatewayUrl &&
        connection?.gatewayProfile == _connection?.gatewayProfile) {
      return;
    }
    _epoch++;
    _timer?.cancel();
    _connection = connection;
    _request = connection == null ? null : _transport(connection);
    _hostSupported = null;
    _registered = null;
    _registeredAt = null;
    _set(
      connection == null
          ? 'Not connected to a Hermes host.'
          : 'Checking ${connection.label}…',
    );
    if (connection != null) unawaited(refresh());
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState lifecycle) {
    _foreground = lifecycle == AppLifecycleState.resumed;
    if (_foreground) {
      unawaited(refresh());
    } else {
      // Requests are claimed only while Hermes is open; the host keeps them
      // queued until they expire (about five minutes) and tells the agent so.
      _timer?.cancel();
    }
  }

  /// Runs one sync now (after a toggle or permission change, or on resume).
  Future<void> refresh() {
    final running = _flight;
    if (running != null) {
      _again = true;
      return running;
    }
    final flight = _cycle().whenComplete(() => _flight = null);
    _flight = flight;
    return flight;
  }

  Future<void> _cycle() async {
    do {
      _again = false;
      final epoch = _epoch;
      final delay = await _syncOnce(epoch);
      if (epoch != _epoch) return;
      _timer?.cancel();
      if (delay != null && _foreground && _connection != null) {
        _timer = Timer(delay, () => unawaited(refresh()));
      }
    } while (_again);
  }

  /// One sync; returns when to poll again, or null to wait for a change.
  Future<Duration?> _syncOnce(int epoch) async {
    final connection = _connection;
    final request = _request;
    if (connection == null || request == null || !_foreground) return null;
    Map<String, dynamic> caps;
    try {
      caps = await _platform.capabilities();
    } on Object {
      _set('Device access is unavailable on this phone.');
      return null;
    }
    final grants = List<String>.from(caps['grants'] as List? ?? const []);
    final key = _identityKey(connection);
    var identity = await _identity(key, create: grants.isNotEmpty);
    if (epoch != _epoch) return null;
    if (identity == null) {
      // Never paired with this host and nothing to share: stay silent.
      _set('Nothing is shared. Turn on a source below to share it.');
      return null;
    }
    final profile = connection.gatewayProfile;
    final query = profile == null ? null : {'profile': profile};
    try {
      if (_hostSupported == null) {
        final res = await request('GET', '$plugin/setup');
        if (epoch != _epoch) return null;
        final body = _json(res);
        _hostSupported =
            res.statusCode == 200 && body['protocol_version'] == 2;
        if (res.statusCode >= 500) _hostSupported = null;
        if (_hostSupported != true) {
          _set(
            res.statusCode >= 500
                ? 'The host did not answer (HTTP ${res.statusCode}).'
                : '${connection.label} does not offer device access. '
                      'Install the hermes-mobile-device-access plugin on the host.',
          );
          return _hostSupported == null ? const Duration(minutes: 1) : null;
        }
      }
      // Asked already: this host has no device access plugin.
      if (_hostSupported != true) return null;
      final registration = {
        'name': _deviceName(caps),
        'grants': grants,
        'token': identity['token'],
        'scope': caps['scope'] ?? const {},
        'features': caps['features'] ?? const [],
      };
      final fingerprint = sha256
          .convert(utf8.encode(jsonEncode(registration)))
          .toString();
      final registeredAt = _registeredAt;
      if (_registered != fingerprint ||
          registeredAt == null ||
          _clock().difference(registeredAt) >= registrationInterval) {
        final res = await request(
          'PUT',
          '$plugin/devices/${identity['id']}',
          body: registration,
          queryParameters: query,
        );
        if (epoch != _epoch) return null;
        if (res.statusCode != 200) {
          _set('The host refused this phone: ${_detail(res)}');
          return const Duration(minutes: 1);
        }
        _registered = fingerprint;
        _registeredAt = _clock();
      }
      if (grants.isEmpty) {
        // Every source is off or revoked: the host now holds no grant for this
        // phone and cancels anything still queued. The pairing is kept so a
        // source turned on again reuses the same device entry.
        _set('Nothing is shared. Turn on a source below to share it.');
        return null;
      }
      _set(
        'Sharing ${_describe(grants)} with ${connection.label}'
        '${profile == null ? '' : ' (profile $profile)'} while Hermes is open.',
        sharing: true,
      );
      final headers = {
        'X-Hermes-Mobile-Device-Token': identity['token'] as String,
      };
      final res = await request(
        'POST',
        '$plugin/devices/${identity['id']}/pending',
        queryParameters: query,
        headers: headers,
      );
      if (epoch != _epoch) return null;
      if (res.statusCode == 403) {
        // The host lost this pairing (store reset): register again.
        _registered = null;
        return pollInterval;
      }
      if (res.statusCode != 200) return pollInterval * 5;
      final pending = _json(res)['requests'];
      if (pending is! List) return pollInterval;
      for (final raw in pending) {
        if (epoch != _epoch) return null;
        if (raw is! Map) continue;
        await _run(
          request,
          identity,
          Map<String, dynamic>.from(raw),
          query,
          headers,
        );
      }
      return pollInterval;
    } on Object catch (e) {
      if (epoch == _epoch) _set('Device access could not reach the host: $e');
      return pollInterval * 10;
    }
  }

  Future<void> _run(
    DeviceBridgeRequest request,
    Map<String, dynamic> identity,
    Map<String, dynamic> item,
    Map<String, String>? query,
    Map<String, String> headers,
  ) async {
    final id = item['id'];
    final lease = item['lease'];
    final operation = item['operation'];
    if (id is! String || lease is! String || operation is! String) return;
    final arguments = item['arguments'] is Map
        ? Map<String, dynamic>.from(item['arguments'] as Map)
        : <String, dynamic>{};
    Map<String, dynamic> result;
    try {
      result = await _platform.execute(id, operation, arguments);
    } on Object {
      result = {'status': 'failed', 'error': 'Device access failed on the phone.'};
    }
    if (jsonEncode(result).length > _maxResultChars) {
      if (writes.contains(operation)) await _platform.rollback(id);
      result = {
        'status': 'failed',
        'code': 'too_large',
        'error': 'The result is too large; ask for a shorter range.',
      };
    }
    final res = await request(
      'POST',
      '$plugin/devices/${identity['id']}/results/$id',
      body: {'lease': lease, 'result': result},
      queryParameters: query,
      headers: headers,
    );
    if (res.statusCode == 409 && writes.contains(operation)) {
      // Expired or cancelled while the phone ran it: the agent was told it
      // did not happen, so undo it.
      await _platform.rollback(id);
    }
  }

  String _identityKey(SavedConnection c) =>
      'device_bridge:${c.id}:${c.gatewayProfile ?? ''}';

  Future<Map<String, dynamic>?> _identity(
    String key, {
    required bool create,
  }) async {
    final raw = await _store.read(key);
    if (raw != null) {
      try {
        final stored = jsonDecode(raw);
        if (stored is Map<String, dynamic> &&
            stored['id'] is String &&
            stored['token'] is String) {
          return stored;
        }
      } on FormatException {
        // Rewritten below.
      }
    }
    if (!create) return null;
    final random = Random.secure();
    final identity = {
      'id': const Uuid().v4(),
      'token': base64Url
          .encode(List.generate(36, (_) => random.nextInt(256)))
          .replaceAll('=', ''),
    };
    await _store.write(key, jsonEncode(identity));
    return identity;
  }

  static String _deviceName(Map<String, dynamic> caps) {
    final name = (caps['device_name'] as String? ?? '').trim();
    final label = name.isEmpty ? 'Android phone' : name;
    return label.length > 128 ? label.substring(0, 128) : label;
  }

  static const _labels = {
    'health.read': 'steps',
    'calendar.read': 'calendar',
    'contacts.read': 'contacts',
    'location.read': 'approximate location',
    'alarms.manage': 'alarms',
  };

  static String _describe(List<String> grants) =>
      grants.map((g) => _labels[g] ?? g).join(', ');

  static Map<String, dynamic> _json(http.Response res) {
    try {
      final decoded = jsonDecode(res.body);
      return decoded is Map<String, dynamic> ? decoded : const {};
    } on FormatException {
      return const {};
    }
  }

  static String _detail(http.Response res) {
    final detail = _json(res)['detail'];
    return detail is String ? detail : 'HTTP ${res.statusCode}';
  }

  void _set(String text, {bool sharing = false}) {
    final current = state.value;
    if (current.text == text && current.sharing == sharing) return;
    state.value = DeviceBridgeState(text, sharing: sharing);
  }

  @visibleForTesting
  void dispose() {
    _epoch++;
    _timer?.cancel();
    if (_observing) WidgetsBinding.instance.removeObserver(this);
    _observing = false;
  }
}
