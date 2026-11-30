import 'dart:async';
import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_android/core/services/app_functions_host.dart';
import 'package:http/http.dart' as http;

/// One recorded dashboard call.
class _Call {
  _Call(this.method, this.endpoint, this.body, this.query);
  final String method;
  final String endpoint;
  final Object? body;
  final Map<String, String>? query;
}

/// A fake server: answers by `METHOD endpoint` (query ignored) and records
/// every call.
class _Fake {
  _Fake(this.id, this.name, this.routes);
  final String id;
  final String name;
  final Map<String, Object? Function(_Call)> routes;
  final calls = <_Call>[];
  var closed = 0;

  AfServer get server => AfServer(
    id: id,
    name: name,
    close: () => closed++,
    request: (method, endpoint, {body, query}) async {
      final call = _Call(method, endpoint, body, query);
      calls.add(call);
      final route = routes['$method $endpoint'];
      if (route == null) return http.Response('{"detail":"Not Found"}', 404);
      final out = route(call);
      if (out is http.Response) return out;
      if (out is Exception) throw out;
      return http.Response(jsonEncode(out), 200);
    },
  );
}

AppFunctionsHost _host(List<_Fake> fakes, {bool locked = false}) =>
    AppFunctionsHost(
      () async => AfState(
        servers: [for (final f in fakes) f.server],
        appLocked: locked,
      ),
      timeout: const Duration(milliseconds: 200),
    );

Map<String, Object?> _err(Map<String, Object?> reply) =>
    reply['error']! as Map<String, Object?>;

final _profiles = {
  'GET profiles': (_) => {
    'profiles': [
      {'name': 'default', 'is_default': true, 'model': 'gpt-x'},
      {'name': 'tek', 'display_name': 'Tek'},
    ],
  },
};

void main() {
  test('ids round-trip and reject malformed input', () {
    final id = afId(['conn/1', 'tek~a']);
    expect(afParseId(id, 2), ['conn/1', 'tek~a']);
    expect(afParseId(id, 3), isNull);
    expect(afParseId('', 2), isNull);
    expect(afParseId(null, 2), isNull);
    expect(afParseId('a/', 2), isNull);
    expect(afParseId('%E0%A4%A/x', 2), isNull);
  });

  test('App Lock denies every function before any server is called', () async {
    final s = _Fake('c1', 'Studio', _profiles);
    final reply = await _host([s], locked: true).handle('listBots', {});
    expect(_err(reply)['kind'], AfError.denied);
    expect(_err(reply)['message'], contains('App Lock'));
    expect(s.calls, isEmpty);
  });

  test('no servers is a not-found failure that says what to do', () async {
    final reply = await _host([]).handle('getServerStatus', {});
    expect(_err(reply)['kind'], AfError.notFound);
    expect(_err(reply)['message'], contains('Add a Hermes server'));
  });

  test('an unknown function is unsupported', () async {
    final reply = await _host([_Fake('c1', 'S', {})]).handle('deleteAll', {});
    expect(_err(reply)['kind'], AfError.unsupported);
  });

  test('listBots spans servers and names the default bot Hermes', () async {
    final a = _Fake('c1', 'Studio', _profiles);
    final b = _Fake('c2', 'groot', {
      'GET profiles': (_) => [
        {'name': 'z0'},
      ],
    });
    final reply = await _host([a, b]).handle('listBots', {});
    final bots = reply['value']! as List;
    expect(bots.map((x) => (x as Map)['name']), ['Hermes', 'Tek', 'Z0']);
    expect((bots[0] as Map)['botId'], afId(['c1', 'default']));
    expect((bots[0] as Map)['model'], 'gpt-x');
    expect((bots[2] as Map)['serverName'], 'groot');
    // Every server client is closed after the call.
    expect(a.closed, 1);
    expect(b.closed, 1);
  });

  test('listBots reports an unreachable server instead of an empty list',
      () async {
    final down = _Fake('c1', 'Studio', {
      'GET profiles': (_) => Exception('Connection refused'),
    });
    final reply = await _host([down]).handle('listBots', {});
    expect(_err(reply)['kind'], AfError.unavailable);
    expect(_err(reply)['message'], contains('Studio'));
  });

  test('a 401 is denied and asks for a fresh sign-in', () async {
    final s = _Fake('c1', 'Studio', {
      'GET profiles': (_) => http.Response('{"detail":"no"}', 401),
    });
    final reply = await _host([s]).handle('listBots', {});
    expect(_err(reply)['kind'], AfError.denied);
    expect(_err(reply)['message'], contains('sign in'));
  });

  test('a hung server times out with a useful message', () async {
    final slow = AfServer(
      id: 'c1',
      name: 'Studio',
      request: (m, e, {body, query}) => Completer<http.Response>().future,
    );
    final host = AppFunctionsHost(
      () async => AfState(servers: [slow], appLocked: false),
      timeout: const Duration(milliseconds: 50),
    );
    final reply = await host.handle('listKanbanBoards', {});
    expect(_err(reply)['kind'], AfError.unavailable);
    expect(_err(reply)['message'], contains('did not answer'));
  });

  group('routines', () {
    _Fake server() => _Fake('c1', 'Studio', {
      ..._profiles,
      'GET cron/jobs': (c) => c.query?['profile'] == 'tek'
          ? [
              {
                'id': 'j1',
                'name': 'Morning brief',
                'schedule_display': 'every day 9am',
                'enabled': true,
                'next_run_at': '2026-11-22T09:00:00-06:00',
              },
            ]
          : [
              {
                'id': 'j0',
                'prompt': 'Check the backups',
                'schedule': {'display': 'hourly'},
                'enabled': false,
              },
            ],
      'POST cron/jobs/j1/trigger': (_) => {'ok': true},
    });

    test('listRoutines covers every bot and scopes by profile', () async {
      final s = server();
      final reply = await _host([s]).handle('listRoutines', {});
      final rows = (reply['value']! as List).cast<Map>();
      expect(rows.map((r) => r['name']), ['Check the backups', 'Morning brief']);
      expect(rows[0]['enabled'], false);
      expect(rows[0]['schedule'], 'hourly');
      expect(rows[1]['botName'], 'Tek');
      // The default profile sends no profile, like the app's own calls.
      final cron = s.calls.where((c) => c.endpoint == 'cron/jobs').toList();
      expect(cron.map((c) => c.query?['profile']), [null, 'tek']);
    });

    test('listRoutines with a botId lists only that bot', () async {
      final reply = await _host([server()]).handle('listRoutines', {
        'botId': afId(['c1', 'tek']),
      });
      expect((reply['value']! as List).single['routineId'],
          afId(['c1', 'tek', 'j1']));
    });

    test('runRoutine triggers the job under its profile', () async {
      final s = server();
      final reply = await _host([s]).handle('runRoutine', {
        'routineId': afId(['c1', 'tek', 'j1']),
      });
      expect((reply['value']! as Map)['name'], 'Morning brief');
      final trigger = s.calls.last;
      expect(trigger.method, 'POST');
      expect(trigger.endpoint, 'cron/jobs/j1/trigger');
      expect(trigger.query, {'profile': 'tek'});
    });

    test('runRoutine rejects a malformed id and a stale one', () async {
      final s = server();
      final bad = await _host([s]).handle('runRoutine', {'routineId': 'j1'});
      expect(_err(bad)['kind'], AfError.invalidArgument);
      final stale = await _host([s]).handle('runRoutine', {
        'routineId': afId(['c1', 'tek', 'gone']),
      });
      expect(_err(stale)['kind'], AfError.notFound);
      expect(_err(stale)['message'], contains('listRoutines'));
      expect(s.calls.where((c) => c.method == 'POST'), isEmpty);
    });

    test('a botId for a removed server is not found', () async {
      final reply = await _host([server()]).handle('listRoutines', {
        'botId': afId(['old', 'tek']),
      });
      expect(_err(reply)['kind'], AfError.notFound);
    });
  });

  group('kanban', () {
    Map<String, Object? Function(_Call)> boards(List<Map> rows) => {
      'GET plugins/kanban/boards': (_) => {
        'boards': rows,
        'current': rows.isEmpty ? null : rows.first['slug'],
      },
      'POST plugins/kanban/tasks': (c) => {
        'task': {
          'id': 't_1',
          'title': (c.body! as Map)['title'],
          'status': 'todo',
        },
      },
    };

    test('listKanbanBoards skips archived boards and plugin-less servers',
        () async {
      final a = _Fake('c1', 'Studio', boards([
        {'slug': 'default', 'name': 'Default', 'total': 3},
        {'slug': 'old', 'archived': true},
      ]));
      final b = _Fake('c2', 'groot', {});
      final reply = await _host([a, b]).handle('listKanbanBoards', {});
      final rows = (reply['value']! as List).cast<Map>();
      expect(rows.single['name'], 'Default');
      expect(rows.single['taskCount'], 3);
      expect(rows.single['isCurrent'], true);
    });

    test('addKanbanTask validates title and body', () async {
      final s = _Fake('c1', 'Studio', boards([{'slug': 'default'}]));
      final host = _host([s]);
      expect(_err(await host.handle('addKanbanTask', {'title': '  '}))['kind'],
          AfError.invalidArgument);
      expect(
        _err(await host.handle('addKanbanTask', {
          'title': 'x' * (afMaxTitle + 1),
        }))['kind'],
        AfError.invalidArgument,
      );
      expect(
        _err(await host.handle('addKanbanTask', {
          'title': 'ok',
          'body': 'x' * (afMaxBody + 1),
        }))['kind'],
        AfError.invalidArgument,
      );
      expect(s.calls, isEmpty);
    });

    test('addKanbanTask without boardId uses the only server\'s current board',
        () async {
      final s = _Fake('c1', 'Studio', boards([
        {'slug': 'work'},
        {'slug': 'default'},
      ]));
      final reply = await _host([s]).handle('addKanbanTask', {
        'title': 'Buy milk',
        'body': 'Two litres',
      });
      final v = reply['value']! as Map;
      expect(v['taskId'], 't_1');
      expect(v['boardId'], afId(['c1', 'work']));
      final post = s.calls.last;
      expect(post.query, {'board': 'work'});
      expect(post.body, {'title': 'Buy milk', 'body': 'Two litres'});
    });

    test('addKanbanTask without boardId refuses to guess between servers',
        () async {
      final a = _Fake('c1', 'Studio', boards([{'slug': 'default'}]));
      final b = _Fake('c2', 'groot', boards([{'slug': 'default'}]));
      final reply = await _host([a, b]).handle('addKanbanTask', {'title': 'x'});
      expect(_err(reply)['kind'], AfError.invalidArgument);
      expect(_err(reply)['message'], contains('listKanbanBoards'));
      expect([...a.calls, ...b.calls].where((c) => c.method == 'POST'), isEmpty);
    });

    test('addKanbanTask with a boardId posts to that board only', () async {
      final a = _Fake('c1', 'Studio', boards([{'slug': 'default'}]));
      final b = _Fake('c2', 'groot', boards([{'slug': 'ops'}]));
      final reply = await _host([a, b]).handle('addKanbanTask', {
        'title': 'Rotate logs',
        'boardId': afId(['c2', 'ops']),
      });
      expect((reply['value']! as Map)['serverName'], 'groot');
      expect(a.calls.where((c) => c.method == 'POST'), isEmpty);
      expect(b.calls.last.query, {'board': 'ops'});
    });

    test('addKanbanTask with an archived or unknown board is not found',
        () async {
      final s = _Fake('c1', 'Studio', boards([{'slug': 'default'}]));
      final reply = await _host([s]).handle('addKanbanTask', {
        'title': 'x',
        'boardId': afId(['c1', 'gone']),
      });
      expect(_err(reply)['kind'], AfError.notFound);
    });
  });

  test('getServerStatus reports each server, reachable or not', () async {
    final up = _Fake('c1', 'Studio', {
      'GET status': (_) => {
        'version': '0.23.0',
        'gateway_running': true,
        'active_sessions': 2,
      },
    });
    final down = _Fake('c2', 'groot', {
      'GET status': (_) => Exception('No route to host'),
    });
    final reply = await _host([up, down]).handle('getServerStatus', {});
    final rows = (reply['value']! as List).cast<Map>();
    expect(rows[0], containsPair('reachable', true));
    expect(rows[0], containsPair('version', '0.23.0'));
    expect(rows[0], containsPair('gatewayRunning', true));
    expect(rows[0], containsPair('activeSessions', 2));
    expect(rows[1], containsPair('reachable', false));
    expect(rows[1]['problem'], contains('No route to host'));
  });
}
