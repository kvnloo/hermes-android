import 'dart:async';
import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_android/core/services/connection_manager.dart';
import 'package:hermes_android/core/services/gpt_live_conversation.dart';
import 'package:hermes_android/core/services/hermes_sign_in.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';

import 'support/fake_live_webrtc.dart';

const _capability = 'z0live_ws_ticket';
const _reply = 'z0live.auth.ticket.reply';

void _ask(FakeLiveChannel channel, Object? id) => channel.receive({
  'type': 'z0live.auth.ticket.request',
  'id': id,
  // None of these peer-controlled fields may affect the request.
  'url': 'https://wrong.example/api/auth/ws-ticket',
  'profile': 'wrong-profile',
  'ticket': 'peer-supplied',
});

http.Response _json(Object body) => http.Response(jsonEncode(body), 200);

class _Fixture {
  _Fixture({this.echo = 1}) {
    dashboard = DashboardClient(
      host: 'fixture.example',
      useHttps: true,
      port: 443,
      pathPrefix: '/bound',
      httpClient: MockClient(_request),
    );
    live = GptLiveConversation(
      transport: GptLiveGatewayTransport.fromDashboard(
        dashboard,
        profile: 'fixture-profile',
      ),
      peerConnectionFactory: () async {
        final peer = FakeLivePeer();
        peers.add(peer);
        return peer;
      },
      microphoneFactory: () async => FakeLiveStream(FakeLiveTrack()),
    );
    addTearDown(() {
      live.dispose();
      dashboard.close();
    });
  }

  final Object? echo;
  late final DashboardClient dashboard;
  late final GptLiveConversation live;
  final peers = <FakeLivePeer>[];
  FakeLiveChannel get channel => peers.last.channel;
  final calls = <(String, String, String?)>[];
  bool expired = false;
  int tickets = 0;
  FutureOr<http.Response> Function()? mintOverride;

  Future<bool> start() async {
    await HermesSignInVault.instance.setSession(
      dashboard.baseUrl,
      const NativeSession(
        accessToken: 'fixture-old-access',
        refreshToken: 'fixture-old-refresh',
        expiresAt: 9999999999,
        provider: 'oidc',
      ),
    );
    return live.start();
  }

  Future<http.Response> _request(http.Request request) async {
    final authorization = request.headers['authorization'];
    expect(request.url.host, 'fixture.example');
    expect(request.url.scheme, 'https');
    expect(request.followRedirects, isFalse);
    final path = request.url.path;
    calls.add((request.method, path, authorization));
    switch (path) {
      case '/bound/api/audio/voice-live/status':
        return _json({'ok': true, 'mode': 'gpt-live', 'available': true});
      case '/bound/api/audio/voice-live/session':
        expect(request.method, 'POST');
        expect(authorization, 'Bearer fixture-old-access');
        expect(request.url.queryParameters, {'profile': 'fixture-profile'});
        expect(jsonDecode(request.body), {
          'sdp': fakeLiveOffer,
          _capability: 1,
        });
        return _json({
          'ok': true,
          'transport': {'sdp': 'v=0\r\nanswer\r\n'},
          if (echo != null) _capability: echo,
        });
      case '/bound/api/auth/ws-ticket':
        expect(request.method, 'POST');
        expect(request.url.hasQuery, isFalse);
        expect(request.body, isEmpty);
        if (expired && authorization == 'Bearer fixture-old-access') {
          return http.Response('', 401);
        }
        final mint = mintOverride;
        if (mint != null) return mint();
        return _json({'ticket': 'fixture-ticket-${++tickets}'});
      case '/bound/auth/native/refresh':
        expect(request.method, 'POST');
        expect(jsonDecode(request.body), {
          'refresh_token': 'fixture-old-refresh',
          'provider': 'oidc',
        });
        return _json({
          'access_token': 'fixture-new-access',
          'refresh_token': 'fixture-new-refresh',
          'expires_at': 9999999999,
          'provider': 'oidc',
        });
      default:
        fail('Unexpected fixture request: ${request.method} $path');
    }
  }
}

void main() {
  setUp(() => HermesSignInVault.resetForTesting(MemorySignInSecretStore()));

  test(
    'negotiates once and refreshes the bound dashboard on the same call',
    () async {
      final f = _Fixture();
      expect(await f.start(), isTrue);
      final channel = f.channel;
      _ask(channel, 'before');
      await pumpEventQueue();
      f.expired = true;
      _ask(channel, 'after');
      _ask(channel, 'after');
      await pumpEventQueue();
      _ask(channel, 'after');
      await pumpEventQueue();
      expect(f.live.active, isTrue);
      expect(f.peers, hasLength(1));
      expect(channel.sent, [
        {'type': _reply, 'id': 'before', 'ticket': 'fixture-ticket-1'},
        {'type': _reply, 'id': 'after', 'ticket': 'fixture-ticket-2'},
      ]);
      expect(f.calls.skip(2), [
        ('POST', '/bound/api/auth/ws-ticket', 'Bearer fixture-old-access'),
        ('POST', '/bound/api/auth/ws-ticket', 'Bearer fixture-old-access'),
        ('POST', '/bound/auth/native/refresh', null),
        ('POST', '/bound/api/auth/ws-ticket', 'Bearer fixture-new-access'),
      ]);
    },
  );

  for (final echo in [null, true, '1', 0]) {
    test('does not arm without the numeric echo (answer: $echo)', () async {
      final f = _Fixture(echo: echo);
      expect(await f.start(), isTrue);
      _ask(f.channel, 'ignored');
      await pumpEventQueue();
      expect(f.calls, hasLength(2));
      expect(f.channel.sent, isEmpty);
    });
  }

  test(
    'only channel requests with an ID qualify; failures reply empty',
    () async {
      final f = _Fixture();
      expect(await f.start(), isTrue);
      _ask(f.channel, null);
      _ask(f.channel, 7);
      _ask(f.channel, '');
      f.live.handleEvent(
        jsonEncode({'type': 'z0live.auth.ticket.request', 'id': 'no-channel'}),
      );
      await pumpEventQueue();
      expect(f.calls, hasLength(2));
      f.mintOverride = () => http.Response(
        '',
        307,
        headers: {'location': 'https://wrong.example/api/auth/ws-ticket'},
      );
      _ask(f.channel, 'redirect');
      await pumpEventQueue();
      f.mintOverride = () => http.Response('not json', 200);
      _ask(f.channel, 'malformed');
      await pumpEventQueue();
      f.mintOverride = () => throw StateError('fixture transport failure');
      _ask(f.channel, 'failed');
      await pumpEventQueue();
      expect(f.channel.sent, [
        for (final id in ['redirect', 'malformed', 'failed'])
          {'type': _reply, 'id': id, 'ticket': ''},
      ]);
      expect(f.calls, hasLength(5));
    },
  );

  test(
    'drops late completion after peer replacement, including the same ID',
    () async {
      final f = _Fixture();
      expect(await f.start(), isTrue);
      final old = f.channel;
      final pending = Completer<http.Response>();
      f.mintOverride = () => pending.future;
      _ask(old, 'request');
      await pumpEventQueue();
      expect(f.calls, hasLength(3));
      await f.live.forceClose('fixture');
      expect(await f.live.start(), isTrue);
      _ask(old, 'stale-peer');
      pending.complete(_json({'ticket': 'discard-this'}));
      await pumpEventQueue();
      expect(old.sentOfType(_reply), isEmpty);
      expect(f.channel.sent, isEmpty);
      expect(f.calls, hasLength(5));
      f.mintOverride = null;
      _ask(f.channel, 'request');
      await pumpEventQueue();
      expect(f.channel.sent, [
        {'type': _reply, 'id': 'request', 'ticket': 'fixture-ticket-1'},
      ]);
    },
  );
}
