// AppFunctions host: the Dart half of Android's AppFunctions service.
//
// The native `HermesAppFunctionService` (Android 16+) runs each function in a
// headless Flutter engine whose entrypoint is `appFunctionsMain` in main.dart.
// That engine answers one MethodChannel; this file holds the logic behind it.
// Every function calls the same dashboard REST routes the app's own screens
// use (bots: `GET /api/profiles`, Kanban: `/api/plugins/kanban/*`, routines:
// `/api/cron/jobs`, status: `GET /api/status`), so a function never does
// anything the app cannot do from its UI.
//
// Replies are plain maps. A failure is `{'error': {'kind': ..., 'message':
// ...}}`; the native side turns each kind into the matching
// AppFunctionException subclass, so an agent learns why a call failed and
// what to do next.
import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:http/http.dart' as http;

import 'dashboard_api_client.dart';
import 'hermes_sign_in.dart';

/// The channel the native service and the headless engine share.
const appFunctionsChannelName = 'com.hermesagent.hermes_android/app_functions';

/// Failure kinds the native side maps to AppFunctionException subclasses.
abstract final class AfError {
  static const invalidArgument = 'invalid_argument';
  static const notFound = 'not_found';
  static const denied = 'denied';
  static const unavailable = 'unavailable';
  static const unsupported = 'unsupported';
}

class AppFunctionFailure implements Exception {
  const AppFunctionFailure(this.kind, this.message);
  final String kind;
  final String message;

  Map<String, Object?> toReply() => {
    'error': {'kind': kind, 'message': message},
  };

  @override
  String toString() => '$kind: $message';
}

/// One dashboard request against a server (`DashboardClient.apiRequest`).
typedef AfRequest =
    Future<http.Response> Function(
      String method,
      String endpoint, {
      Object? body,
      Map<String, String>? query,
    });

/// A saved server, as the functions see it.
class AfServer {
  const AfServer({
    required this.id,
    required this.name,
    required this.request,
    this.close,
  });

  /// The saved connection's id; stable across launches.
  final String id;
  final String name;
  final AfRequest request;
  final void Function()? close;
}

/// The device state a call needs: the saved servers and whether the app
/// lock is on. Loaded fresh for every call so a change in the app (a new
/// server, the lock switched on) applies to the next call.
class AfState {
  const AfState({required this.servers, required this.appLocked});
  final List<AfServer> servers;
  final bool appLocked;
}

/// Ids are `<serverId>/<part>[/<part>]`, each part URI-encoded (which
/// encodes `/`), so a connection id, a profile or a slug can never collide
/// with the separator.
@visibleForTesting
String afId(List<String> parts) => parts.map(Uri.encodeComponent).join('/');

@visibleForTesting
List<String>? afParseId(String? raw, int parts) {
  final value = raw?.trim() ?? '';
  if (value.isEmpty) return null;
  final split = value.split('/');
  if (split.length != parts) return null;
  try {
    final decoded = split.map(Uri.decodeComponent).toList();
    return decoded.any((p) => p.isEmpty) ? null : decoded;
  } on ArgumentError {
    return null;
  }
}

/// Upper bounds on model-generated text, matching what the app's own
/// editors accept comfortably.
const afMaxTitle = 200;
const afMaxBody = 8000;
const afMaxPrompt = 8000;

class AppFunctionsHost {
  AppFunctionsHost(
    this._load, {
    this.timeout = const Duration(seconds: 12),
  });

  final Future<AfState> Function() _load;
  final Duration timeout;

  /// Runs [method] with [args]; never throws. The reply is the function's
  /// value under `'value'`, or an `'error'`.
  Future<Map<String, Object?>> handle(
    String method,
    Map<String, Object?> args,
  ) async {
    AfState? state;
    try {
      final run = _functions[method];
      if (run == null) {
        throw AppFunctionFailure(
          AfError.unsupported,
          'z0 Agent has no function named $method.',
        );
      }
      state = await _load();
      if (state.appLocked) {
        throw const AppFunctionFailure(
          AfError.denied,
          'z0 Agent has App Lock on, so it shares nothing with other apps. '
          'Open z0 Agent, or turn App Lock off in Settings → Security.',
        );
      }
      if (state.servers.isEmpty) {
        throw const AppFunctionFailure(
          AfError.notFound,
          'No servers are set up in z0 Agent. Add a Hermes server in the '
          'app first.',
        );
      }
      return {'value': await run(this, state, args)};
    } on AppFunctionFailure catch (f) {
      return f.toReply();
    } catch (e) {
      return AppFunctionFailure(
        AfError.unavailable,
        'z0 Agent could not finish $method: ${_short(e)}',
      ).toReply();
    } finally {
      for (final s in state?.servers ?? const <AfServer>[]) {
        s.close?.call();
      }
    }
  }

  static final Map<
    String,
    Future<Object?> Function(AppFunctionsHost, AfState, Map<String, Object?>)
  >
  _functions = {
    'getServerStatus': (h, s, a) => h._serverStatus(s),
    'listBots': (h, s, a) => h._listBots(s),
    'listRoutines': (h, s, a) => h._listRoutines(s, _string(a['botId'])),
    'runRoutine': (h, s, a) => h._runRoutine(s, _string(a['routineId'])),
    'listKanbanBoards': (h, s, a) => h._listBoards(s),
    'addKanbanTask': (h, s, a) => h._addTask(
      s,
      title: _string(a['title']),
      body: _string(a['body']),
      boardId: _string(a['boardId']),
    ),
  };

  // ---------------------------------------------------------------- status

  Future<List<Map<String, Object?>>> _serverStatus(AfState s) =>
      Future.wait([
        for (final server in s.servers)
          () async {
            try {
              final res = await server
                  .request('GET', 'status')
                  .timeout(timeout);
              if (res.statusCode != 200) {
                return _status(
                  server,
                  reachable: false,
                  problem:
                      'The server answered ${res.statusCode}: '
                      '${dashboardErrorMessage(res)}',
                );
              }
              final body = jsonDecode(res.body);
              if (body is! Map<String, dynamic>) {
                return _status(
                  server,
                  reachable: false,
                  problem: 'The server did not return a Hermes status.',
                );
              }
              final st = GatewayStatus.fromJson(body);
              return _status(
                server,
                reachable: true,
                version: st.version,
                gatewayRunning: st.gatewayRunning,
                activeSessions: st.activeSessions,
              );
            } catch (e) {
              return _status(
                server,
                reachable: false,
                problem: 'Could not reach the server: ${_short(e)}',
              );
            }
          }(),
      ]);

  Map<String, Object?> _status(
    AfServer server, {
    required bool reachable,
    String? version,
    bool gatewayRunning = false,
    int activeSessions = 0,
    String? problem,
  }) => {
    'serverId': afId([server.id]),
    'serverName': server.name,
    'reachable': reachable,
    'version': version,
    'gatewayRunning': gatewayRunning,
    'activeSessions': activeSessions,
    'problem': problem,
  };

  // ------------------------------------------------------------------ bots

  Future<List<_Bot>> _bots(AfServer server) async {
    final rows = await _json(server, 'GET', 'profiles');
    final list = rows is Map ? rows['profiles'] : rows;
    return [
      for (final r in (list is List ? list : const []).whereType<Map>())
        _Bot.fromJson(server, Map<String, dynamic>.from(r)),
    ];
  }

  Future<List<Map<String, Object?>>> _listBots(AfState s) async {
    final out = <Map<String, Object?>>[];
    final problems = <AppFunctionFailure>[];
    for (final server in s.servers) {
      try {
        out.addAll([for (final b in await _bots(server)) b.toReply()]);
      } on AppFunctionFailure catch (f) {
        problems.add(f);
      }
    }
    if (out.isEmpty && problems.isNotEmpty) throw _combined(problems);
    return out;
  }

  /// The bot [botId] names, or the only bot when [botId] is empty.
  Future<_Bot> _bot(AfState s, String? botId) async {
    if (botId == null) {
      final all = <_Bot>[];
      for (final server in s.servers) {
        all.addAll(await _bots(server));
      }
      if (all.length == 1) return all.single;
      throw const AppFunctionFailure(
        AfError.invalidArgument,
        'Several bots are set up. Pass a botId from listBots.',
      );
    }
    final id = afParseId(botId, 2);
    if (id == null) {
      throw const AppFunctionFailure(
        AfError.invalidArgument,
        'botId must be an id that listBots returned.',
      );
    }
    final server = _server(s, id[0]);
    final bot = (await _bots(
      server,
    )).where((b) => b.profile == id[1]).firstOrNull;
    if (bot == null) {
      throw const AppFunctionFailure(
        AfError.notFound,
        'No bot has this botId. It may have been removed; listBots returns '
        'the current ids.',
      );
    }
    return bot;
  }

  // -------------------------------------------------------------- routines

  Future<List<Map<String, Object?>>> _routinesFor(_Bot bot) async {
    final rows = await _json(
      bot.server,
      'GET',
      'cron/jobs',
      query: bot.query,
    );
    final list = rows is Map ? rows['jobs'] : rows;
    return [
      for (final j in (list is List ? list : const []).whereType<Map>())
        if (_string(j['id']) != null)
          {
            'routineId': afId([bot.server.id, bot.profile, '${j['id']}']),
            'name': _string(j['name']) ?? _clip('${j['prompt'] ?? ''}', 60),
            'schedule':
                _string(j['schedule_display']) ??
                _string(j['schedule'] is Map ? j['schedule']['display'] : null),
            'enabled': j['enabled'] != false,
            'botId': bot.id,
            'botName': bot.name,
            'nextRunAt': _string(j['next_run_at']),
            'lastRunAt': _string(j['last_run_at']),
          },
    ];
  }

  Future<List<Map<String, Object?>>> _listRoutines(
    AfState s,
    String? botId,
  ) async {
    if (botId != null) return _routinesFor(await _bot(s, botId));
    final out = <Map<String, Object?>>[];
    for (final server in s.servers) {
      for (final bot in await _bots(server)) {
        out.addAll(await _routinesFor(bot));
      }
    }
    return out;
  }

  Future<Map<String, Object?>> _runRoutine(
    AfState s,
    String? routineId,
  ) async {
    final id = afParseId(routineId, 3);
    if (id == null) {
      throw const AppFunctionFailure(
        AfError.invalidArgument,
        'routineId must be an id that listRoutines returned.',
      );
    }
    final bot = await _bot(s, afId([id[0], id[1]]));
    final routine = (await _routinesFor(
      bot,
    )).where((r) => r['routineId'] == afId(id)).firstOrNull;
    if (routine == null) {
      throw const AppFunctionFailure(
        AfError.notFound,
        'No routine has this routineId. It may have been deleted; '
        'listRoutines returns the current ids.',
      );
    }
    await _json(
      bot.server,
      'POST',
      'cron/jobs/${Uri.encodeComponent(id[2])}/trigger',
      query: bot.query,
    );
    return {
      'routineId': routine['routineId'],
      'name': routine['name'],
      'botName': bot.name,
      'started': true,
    };
  }

  // ---------------------------------------------------------------- kanban

  Future<List<Map<String, Object?>>> _boardsOn(AfServer server) async {
    final res = await _json(server, 'GET', 'plugins/kanban/boards');
    final raw = res is Map ? res['boards'] : null;
    final current = res is Map ? _string(res['current']) : null;
    return [
      for (final b in (raw is List ? raw : const []).whereType<Map>())
        if (_string(b['slug']) != null && b['archived'] != true)
          {
            'boardId': afId([server.id, '${b['slug']}']),
            'name': _string(b['name']) ?? '${b['slug']}',
            'serverName': server.name,
            'taskCount': b['total'] is num ? (b['total'] as num).toInt() : 0,
            'isCurrent': b['slug'] == current,
          },
    ];
  }

  Future<List<Map<String, Object?>>> _listBoards(AfState s) async {
    final out = <Map<String, Object?>>[];
    final problems = <AppFunctionFailure>[];
    for (final server in s.servers) {
      try {
        out.addAll(await _boardsOn(server));
      } on AppFunctionFailure catch (f) {
        // A server without the Kanban plugin answers 404: it has no boards.
        if (f.kind != AfError.notFound) problems.add(f);
      }
    }
    if (out.isEmpty && problems.isNotEmpty) throw _combined(problems);
    return out;
  }

  Future<Map<String, Object?>> _addTask(
    AfState s, {
    String? title,
    String? body,
    String? boardId,
  }) async {
    if (title == null) {
      throw const AppFunctionFailure(
        AfError.invalidArgument,
        'title is required: say what the task is in a few words.',
      );
    }
    if (title.length > afMaxTitle) {
      throw const AppFunctionFailure(
        AfError.invalidArgument,
        'title is longer than $afMaxTitle characters. Put the detail in '
        'body.',
      );
    }
    if (body != null && body.length > afMaxBody) {
      throw const AppFunctionFailure(
        AfError.invalidArgument,
        'body is longer than $afMaxBody characters.',
      );
    }
    final AfServer server;
    final String slug;
    if (boardId != null) {
      final id = afParseId(boardId, 2);
      if (id == null) {
        throw const AppFunctionFailure(
          AfError.invalidArgument,
          'boardId must be an id that listKanbanBoards returned.',
        );
      }
      server = _server(s, id[0]);
      final board = (await _boardsOn(
        server,
      )).where((b) => b['boardId'] == afId(id)).firstOrNull;
      if (board == null) {
        throw const AppFunctionFailure(
          AfError.notFound,
          'No board has this boardId. It may have been archived; '
          'listKanbanBoards returns the current ids.',
        );
      }
      slug = id[1];
    } else {
      final boards = await _listBoards(s);
      final servers = {for (final b in boards) afParseId('${b['boardId']}', 2)![0]};
      if (servers.isEmpty) {
        throw const AppFunctionFailure(
          AfError.notFound,
          'No server has a Kanban board.',
        );
      }
      if (servers.length > 1) {
        throw const AppFunctionFailure(
          AfError.invalidArgument,
          'More than one server has Kanban boards. Pass a boardId from '
          'listKanbanBoards.',
        );
      }
      server = _server(s, servers.single);
      final onServer = boards;
      final pick =
          onServer.where((b) => b['isCurrent'] == true).firstOrNull ??
          onServer.first;
      slug = afParseId('${pick['boardId']}', 2)![1];
    }
    final res = await _json(
      server,
      'POST',
      'plugins/kanban/tasks',
      query: {'board': slug},
      body: {'title': title, 'body': ?body},
    );
    final task = res is Map ? res['task'] : null;
    final taskId = task is Map ? _string(task['id']) : null;
    if (taskId == null) {
      throw const AppFunctionFailure(
        AfError.unavailable,
        'The server did not confirm the new task.',
      );
    }
    return {
      'taskId': taskId,
      'title': _string(task is Map ? task['title'] : null) ?? title,
      'status': _string(task is Map ? task['status'] : null),
      'boardId': afId([server.id, slug]),
      'serverName': server.name,
    };
  }

  // --------------------------------------------------------------- helpers

  /// One failure for a list call no server could answer: the shared kind
  /// when every server failed the same way, else unavailable.
  static AppFunctionFailure _combined(List<AppFunctionFailure> problems) {
    final kinds = {for (final p in problems) p.kind};
    return AppFunctionFailure(
      kinds.length == 1 ? kinds.single : AfError.unavailable,
      problems.map((p) => p.message).join(' '),
    );
  }

  AfServer _server(AfState s, String id) {
    final server = s.servers.where((x) => x.id == id).firstOrNull;
    if (server == null) {
      throw const AppFunctionFailure(
        AfError.notFound,
        'That id names a server that is no longer set up in z0 Agent. '
        'List again for current ids.',
      );
    }
    return server;
  }

  /// Sends one request and decodes its JSON, turning HTTP and network
  /// failures into [AppFunctionFailure]s that say what went wrong.
  Future<Object?> _json(
    AfServer server,
    String method,
    String endpoint, {
    Object? body,
    Map<String, String>? query,
  }) async {
    final http.Response res;
    try {
      res = await server
          .request(method, endpoint, body: body, query: query)
          .timeout(timeout);
    } on TimeoutException {
      throw AppFunctionFailure(
        AfError.unavailable,
        '${server.name} did not answer within ${timeout.inSeconds} s.',
      );
    } catch (e) {
      throw AppFunctionFailure(
        AfError.unavailable,
        'Could not reach ${server.name}: ${_short(e)}',
      );
    }
    if (res.statusCode == 401 || res.statusCode == 403) {
      throw AppFunctionFailure(
        AfError.denied,
        '${server.name} rejected z0 Agent\'s sign-in. Open z0 Agent and sign '
        'in to this server again.',
      );
    }
    if (res.statusCode < 200 || res.statusCode >= 300) {
      throw AppFunctionFailure(
        res.statusCode == 404 ? AfError.notFound : AfError.unavailable,
        '${res.statusCode} from ${server.name}: ${dashboardErrorMessage(res)}',
      );
    }
    try {
      return res.body.isEmpty ? null : jsonDecode(res.body);
    } on FormatException {
      throw AppFunctionFailure(
        AfError.unavailable,
        '${server.name} sent a reply z0 Agent could not read.',
      );
    }
  }
}

class _Bot {
  _Bot(this.server, this.profile, this.isDefault, this.name, this.model);

  factory _Bot.fromJson(AfServer server, Map<String, dynamic> j) {
    final profile = (j['name'] ?? 'default').toString();
    final isDefault = j['is_default'] == true || profile == 'default';
    final display =
        _string(j['display_name']) ??
        _string(j['bot_title']) ??
        (isDefault
            ? 'Hermes'
            : profile[0].toUpperCase() + profile.substring(1));
    return _Bot(server, profile, isDefault, display, _string(j['model']));
  }

  final AfServer server;
  final String profile;
  final bool isDefault;
  final String name;
  final String? model;

  String get id => afId([server.id, profile]);

  /// The default profile sends no `profile`, like the app's own calls.
  Map<String, String>? get query => isDefault ? null : {'profile': profile};

  Map<String, Object?> toReply() => {
    'botId': id,
    'name': name,
    'serverName': server.name,
    'model': model,
    'isDefault': isDefault,
  };
}

String? _string(Object? v) {
  if (v == null) return null;
  final s = '$v'.trim();
  return s.isEmpty ? null : s;
}

String _clip(String s, int n) =>
    s.length <= n ? s : '${s.substring(0, n - 1)}…';

/// An exception's message without stack or secrets-bearing detail.
String _short(Object e) {
  final text = e is DashboardRequestException
      ? e.message
      : e.toString().replaceFirst(RegExp(r'^[A-Za-z]*Exception: '), '');
  return _clip(text.split('\n').first, 160);
}
