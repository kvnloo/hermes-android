// DeviceBridgeService against a fake hermes-mobile-device-access host:
// silent while nothing is shared, pairs and polls once a source is usable,
// posts results, withdraws grants on revocation and undoes refused writes.
import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_android/core/services/connection_manager.dart';
import 'package:hermes_android/core/services/device_bridge_service.dart';
import 'package:http/http.dart' as http;

class _MemoryStore implements CredentialStore {
  final values = <String, String>{};
  @override
  String? readCached(String key) => values[key];
  @override
  Future<String?> read(String key) async => values[key];
  @override
  Future<void> write(String key, String value) async => values[key] = value;
  @override
  Future<void> delete(String key) async => values.remove(key);
}

class _FakePlatform extends DeviceBridgePlatform {
  List<String> grants = [];
  final executed = <String>[];
  final rolledBack = <String>[];
  Map<String, dynamic> Function(String op, Map<String, dynamic> args)? answer;

  @override
  Future<Map<String, dynamic>> capabilities() async => {
    'grants': grants,
    'scope': {
      'calendar_ids': grants.contains('calendar.read') ? ['1'] : <String>[],
      'calendars': grants.contains('calendar.read')
          ? [
              {'id': '1', 'title': 'Personal', 'writable': false},
            ]
          : <Object>[],
      'health_metrics': <String>[],
      'health_write_metrics': <String>[],
      'contact_fields': <String>[],
    },
    'features': <String>[],
    'device_name': 'Google Pixel 8',
  };

  @override
  Future<Map<String, dynamic>> execute(
    String id,
    String operation,
    Map<String, dynamic> arguments,
  ) async {
    executed.add('$operation:$id');
    return answer?.call(operation, arguments) ??
        {'status': 'succeeded', 'events': <Object>[]};
  }

  @override
  Future<void> rollback(String id) async => rolledBack.add(id);
}

/// The host plugin's routes, in memory.
class _FakeHost {
  int setupStatus = 200;
  int completeStatus = 200;
  int pendingStatus = 200;
  final calls = <String>[];
  final registrations = <Map<String, dynamic>>[];
  final results = <String, Map<String, dynamic>>{};
  final queue = <Map<String, dynamic>>[];
  final headers = <Map<String, String>?>[];
  final queries = <Map<String, String>?>[];

  Future<http.Response> call(
    String method,
    String endpoint, {
    Object? body,
    Map<String, String>? queryParameters,
    Map<String, String>? headers,
  }) async {
    calls.add('$method $endpoint');
    this.headers.add(headers);
    queries.add(queryParameters);
    final path = endpoint.replaceFirst('${DeviceBridgeService.plugin}/', '');
    if (path == 'setup') {
      return http.Response(
        jsonEncode({'protocol_version': 2, 'state': 'ready'}),
        setupStatus,
      );
    }
    if (method == 'PUT') {
      registrations.add(Map<String, dynamic>.from(body! as Map));
      return http.Response('{"status":"registered"}', 200);
    }
    if (path.endsWith('/pending')) {
      final claimed = [...queue];
      queue.clear();
      return http.Response(jsonEncode({'requests': claimed}), pendingStatus);
    }
    if (path.contains('/results/')) {
      final id = path.split('/').last;
      results[id] = Map<String, dynamic>.from(body! as Map);
      return http.Response(
        completeStatus == 200 ? '{}' : '{"detail":"Request expired"}',
        completeStatus,
      );
    }
    return http.Response('{}', 404);
  }
}

SavedConnection _connection({String? profile}) => SavedConnection(
  id: 'c1',
  label: 'Studio',
  host: 'studio.invalid',
  port: 9119,
  apiKey: '',
  desktopGatewayUrl: 'https://studio.invalid:9119',
  gatewayProfile: profile,
  singleLogin: true,
  signInMethod: 'password',
);

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  late _FakePlatform platform;
  late _FakeHost host;
  late _MemoryStore store;
  late DeviceBridgeService service;

  setUp(() {
    platform = _FakePlatform();
    host = _FakeHost();
    store = _MemoryStore();
    service = DeviceBridgeService(
      platform: platform,
      store: store,
      transport: (_) => host.call,
      pollInterval: const Duration(hours: 1), // tests drive refresh() by hand
    );
  });

  tearDown(() => service.dispose());

  test('nothing shared and never paired: the host is never contacted', () async {
    service.attach(_connection());
    await service.refresh();
    expect(host.calls, isEmpty);
    expect(store.values, isEmpty);
    expect(service.state.value.text, startsWith('Nothing is shared'));
  });

  test('a usable source pairs, polls, runs and posts the result', () async {
    platform.grants = ['calendar.read'];
    host.queue.add({
      'id': 'req1',
      'lease': 'l' * 32,
      'operation': 'calendar.events',
      'arguments': {'start': '2026-12-02T00:00:00-06:00', 'end': '2026-12-03T00:00:00-06:00'},
      'status': 'running',
    });
    service.attach(_connection(profile: 'z0'));
    await service.refresh();

    expect(host.calls.first, 'GET ${DeviceBridgeService.plugin}/setup');
    final identity = jsonDecode(store.values.values.single) as Map;
    final reg = host.registrations.single;
    expect(reg['grants'], ['calendar.read']);
    expect(reg['token'], identity['token']);
    expect((reg['token'] as String).length, greaterThanOrEqualTo(32));
    expect(reg['name'], 'Google Pixel 8');
    expect((reg['scope'] as Map)['calendar_ids'], ['1']);
    expect(
      host.calls,
      contains('PUT ${DeviceBridgeService.plugin}/devices/${identity['id']}'),
    );
    expect(host.queries.last, {'profile': 'z0'});
    expect(platform.executed, ['calendar.events:req1']);
    expect(host.results['req1'], {
      'lease': 'l' * 32,
      'result': {'status': 'succeeded', 'events': <Object>[]},
    });
    // Device calls carry the pairing token; dashboard auth is the client's.
    expect(host.headers.last, {
      'X-Hermes-Mobile-Device-Token': identity['token'],
    });
    expect(service.state.value.sharing, isTrue);
    expect(service.state.value.text, contains('calendar'));
    expect(service.state.value.text, contains('(profile z0)'));
  });

  test('an unchanged registration is not re-sent on every poll', () async {
    platform.grants = ['location.read'];
    service.attach(_connection());
    await service.refresh();
    int polls() => host.calls.where((c) => c.endsWith('/pending')).length;
    final before = polls();
    await service.refresh();
    expect(host.registrations, hasLength(1));
    expect(polls(), before + 1);
  });

  test('revocation re-registers without the grant and stops polling', () async {
    platform.grants = ['contacts.read', 'location.read'];
    service.attach(_connection());
    await service.refresh();
    platform.grants = ['location.read'];
    await service.refresh();
    expect(host.registrations.last['grants'], ['location.read']);
    platform.grants = [];
    final polls = host.calls.where((c) => c.endsWith('/pending')).length;
    await service.refresh();
    expect(host.registrations.last['grants'], isEmpty);
    expect(host.calls.where((c) => c.endsWith('/pending')), hasLength(polls));
    expect(service.state.value.sharing, isFalse);
    // The pairing survives so turning a source on again reuses it.
    expect(store.values, hasLength(1));
  });

  test('a host without the plugin is reported and left alone', () async {
    platform.grants = ['alarms.manage'];
    host.setupStatus = 404;
    service.attach(_connection());
    await service.refresh();
    expect(host.registrations, isEmpty);
    expect(service.state.value.text, contains('does not offer device access'));
    await service.refresh();
    expect(host.calls.where((c) => c.endsWith('/setup')), hasLength(1));
  });

  test('a write the host refused (expired, cancelled) is undone', () async {
    platform.grants = ['alarms.manage'];
    host.completeStatus = 409;
    platform.answer = (op, args) => {
      'status': 'succeeded',
      'alarm': {'id': 'a1'},
    };
    host.queue.addAll([
      {'id': 'w1', 'lease': 'x' * 32, 'operation': 'alarms.create', 'arguments': {'time': '07:00'}},
      {'id': 'r1', 'lease': 'y' * 32, 'operation': 'alarms.list', 'arguments': <String, Object>{}},
    ]);
    service.attach(_connection());
    await service.refresh();
    expect(platform.executed, ['alarms.create:w1', 'alarms.list:r1']);
    expect(platform.rolledBack, ['w1'], reason: 'reads are not rolled back');
  });

  test('a lost pairing (403) registers again on the next sync', () async {
    platform.grants = ['location.read'];
    service.attach(_connection());
    await service.refresh();
    host.pendingStatus = 403;
    await service.refresh();
    host.pendingStatus = 200;
    await service.refresh();
    expect(host.registrations, hasLength(2));
  });

  test('an oversized result is replaced by a failure', () async {
    platform.grants = ['calendar.read'];
    platform.answer = (op, args) => {
      'status': 'succeeded',
      'events': [for (var i = 0; i < 2000; i++) {'title': 'x' * 100}],
    };
    host.queue.add({'id': 'big', 'lease': 'z' * 32, 'operation': 'calendar.events', 'arguments': {}});
    service.attach(_connection());
    await service.refresh();
    final result = host.results['big']!['result'] as Map;
    expect(result['status'], 'failed');
    expect(result['code'], 'too_large');
  });

  test('signing out detaches and stops talking to the host', () async {
    platform.grants = ['location.read'];
    service.attach(_connection());
    await service.refresh();
    final count = host.calls.length;
    service.attach(null);
    await service.refresh();
    expect(host.calls, hasLength(count));
    expect(service.state.value.text, 'Not connected to a Hermes host.');
  });
}
