// The host approval relay's rolling card in the NextGen chat (t_0905dbb0):
// one card per lane edited in place, ACK only after paint while on screen,
// answers bound to the acknowledged revision, typed answers routed to the
// relay (or nowhere), and retirement on move or reconnect.
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_android/core/services/connection_manager.dart';
import 'package:hermes_android/core/services/ws_client.dart';
import 'package:hermes_android/l10n/app_localizations.dart';
import 'package:hermes_android/nextgen/data/approval_relay.dart';
import 'package:hermes_android/nextgen/data/chat_controller.dart';
import 'package:hermes_android/nextgen/data/nextgen_gateway.dart';
import 'package:hermes_android/nextgen/nextgen_preferences.dart';
import 'package:hermes_android/nextgen/theme/nextgen_theme.dart';
import 'package:hermes_android/nextgen/ui/approval_relay_card.dart';
import 'package:shared_preferences/shared_preferences.dart';

Map<String, dynamic> _item(int n) => {
  'number': n,
  'profile': 'pc',
  'card_id': 't_$n',
  'what': 'run fixture $n',
  'why': 'why $n',
  'risk': 'risk $n',
  'undo': 'undo $n',
  'command': 'printf $n TOKEN=***',
};

Map<String, dynamic> _card({
  String id = 'arc-1',
  String lane = 'studio',
  String epoch = 'e1',
  int revision = 1,
  List<int> items = const [1],
  bool retired = false,
}) => retired
    ? {'message_id': id, 'lane': lane, 'retired': true, 'reason': 'moved'}
    : {
        'message_id': id,
        'lane': lane,
        'epoch': epoch,
        'revision': revision,
        'format': 'plain',
        'retired': false,
        'items': [for (final n in items) _item(n)],
        'notes': [],
      };

void main() {
  group('NgApprovalCards', () {
    test('one card per lane, edited in place; older revisions ignored', () {
      final cards = NgApprovalCards();
      expect(cards.apply(_card(revision: 1)), isTrue);
      expect(cards.apply(_card(revision: 2, items: [1, 2])), isTrue);
      expect(cards.apply(_card(revision: 1)), isFalse);
      expect(cards.visible.single.items.map((i) => i.number), [1, 2]);
      expect(cards.apply(_card(id: 'arc-t', lane: 'tek', items: [3])), isTrue);
      expect(cards.visible.length, 2);
    });

    test('retired and rebound messages never come back', () {
      final cards = NgApprovalCards();
      cards.apply(_card());
      expect(cards.apply(_card(retired: true)), isTrue);
      expect(cards.visible, isEmpty);
      expect(cards.apply(_card(revision: 5)), isFalse);
      cards.apply(_card(id: 'arc-2', revision: 1));
      cards.apply(_card(id: 'arc-3', revision: 1));
      expect(cards.apply(_card(id: 'arc-2', revision: 9)), isFalse);
      expect(cards.visible.single.messageId, 'arc-3');
    });

    test('malformed payloads are not shown', () {
      final cards = NgApprovalCards();
      expect(cards.apply({..._card(), 'format': 'html'}), isFalse);
      expect(cards.apply({..._card(), 'revision': '2'}), isFalse);
      expect(
        cards.apply({
          ..._card(),
          'items': [_item(1), _item(1)],
        }),
        isFalse,
      );
      expect(cards.visible, isEmpty);
    });

    test('a typed answer needs one acknowledged card naming every number', () {
      final cards = NgApprovalCards();
      cards.apply(_card(items: [1, 2]));
      final card = cards.visible.single;
      expect(cards.typedTarget('1 yes').refusal, 'stale'); // not acked yet
      expect(cards.beginAck(card), isTrue);
      cards.endAck(card, ok: true);
      expect(cards.typedTarget('1 yes, 2 no').card, same(card));
      expect(cards.typedTarget('3 yes').refusal, 'stale');
      cards.apply(_card(id: 'arc-t', lane: 'tek', items: [3]));
      expect(cards.typedTarget('1 yes').refusal, 'ambiguous');
      cards.clear();
      expect(cards.typedTarget('1 yes').refusal, 'no_card');
    });

    test('the reply grammar is the host one', () {
      expect(ngNormalizeApprovalReply(' 1 YES ,2  no'), '1 yes, 2 no');
      expect(ngNormalizeApprovalReply('yes'), isNull);
      expect(ngNormalizeApprovalReply('1 always'), isNull);
      expect(ngNormalizeApprovalReply('0 yes'), isNull);
    });
  });

  group('NgChatController + NgApprovalRelayStack', () {
    late _RelayGateway gateway;
    late NgChatController chat;

    // The chat attaches (`session.resume`) on the socket first: the relay
    // only hears a viewer attached on the socket it speaks on.
    // (The real attach path is exercised on the real wire by the harness.)
    Future<void> attach(WidgetTester t) async {
      chat.debugRelayAttached();
      await t.pump();
    }

    Future<void> pump(WidgetTester t) async {
      await attach(t);
      await t.pumpWidget(
        MaterialApp(
          localizationsDelegates: AppLocalizations.localizationsDelegates,
          supportedLocales: AppLocalizations.supportedLocales,
          theme: nextGenTheme(Brightness.light, NextGenLook.instance),
          home: Scaffold(body: NgApprovalRelayStack(chat: chat)),
        ),
      );
      await t.pump();
    }

    // A pushed event reaches the chat on a microtask; the card paints on the
    // next frame and its ACK goes out after that frame.
    Future<void> push(WidgetTester t, Map<String, dynamic> payload) async {
      gateway.debugEmit(
        StreamEvent(type: 'approval_relay.card', data: payload, sessionId: 'rt'),
      );
      for (var i = 0; i < 4; i++) {
        await t.pump();
      }
    }

    setUp(() {
      SharedPreferences.setMockInitialValues({});
      gateway = _RelayGateway();
      chat = NgChatController(gateway, sessionId: 'stored')..runtimeId = 'rt';
    });
    tearDown(() {
      chat.dispose();
      gateway.dispose();
    });

    testWidgets('focus, ack after paint, then a button answers that revision', (
      t,
    ) async {
      await pump(t);
      expect(
        [
          for (final c in gateway.calls)
            if (c.$1 == 'approval_relay.focus') c.$2,
        ],
        [
          {'session_id': 'rt', 'focused': true},
        ],
      );
      await push(t, _card(items: [1, 2]));
      expect(find.text('WHAT: run fixture 1'), findsOneWidget);
      expect(find.text('printf 1 TOKEN=***'), findsNothing); // collapsed
      expect(
        gateway.calls.where((c) => c.$1 == 'approval_relay.ack').single.$2,
        {'session_id': 'rt', 'message_id': 'arc-1', 'revision': 1},
      );
      await t.ensureVisible(find.text('Deny 2'));
      await t.pump();
      await t.tap(find.text('Deny 2'));
      await t.pump();
      expect(
        gateway.calls.where((c) => c.$1 == 'approval_relay.answer').single.$2,
        {
          'session_id': 'rt',
          'message_id': 'arc-1',
          'epoch': 'e1',
          'text': '2 no',
        },
      );
      // Answered once: the buttons stay off until the next revision.
      final deny1 = t.widget<OutlinedButton>(
        find.widgetWithText(OutlinedButton, 'Deny 1'),
      );
      expect(deny1.onPressed, isNull);
    });

    testWidgets('an unacknowledged revision cannot be answered', (t) async {
      gateway.ackStatus = 'stale';
      await pump(t);
      await push(t, _card());
      final approve = t.widget<FilledButton>(
        find.widgetWithText(FilledButton, 'Approve 1'),
      );
      expect(approve.onPressed, isNull);
      expect(
        await chat.answerApprovalItem(chat.approvalCards.single, 1,
            approve: true),
        'stale',
      );
      expect(gateway.calls.where((c) => c.$1 == 'approval_relay.answer'),
          isEmpty);
    });

    testWidgets('a hidden chat neither focuses nor acks', (t) async {
      await attach(t);
      await t.pumpWidget(
        MaterialApp(
          home: TickerMode(
            enabled: false,
            child: Scaffold(body: NgApprovalRelayStack(chat: chat)),
          ),
        ),
      );
      await push(t, _card());
      expect(gateway.calls.where((c) => c.$1 == 'approval_relay.ack'), isEmpty);
      expect(
        gateway.calls.where(
          (c) => c.$1 == 'approval_relay.focus' && c.$2['focused'] == true,
        ),
        isEmpty,
      );
    });

    testWidgets('typed answers: routed when unambiguous, else nothing is sent',
        (t) async {
      await pump(t);
      await push(t, _card(items: [1, 2]));
      expect(chat.isApprovalReply('1 yes'), isTrue);
      expect(chat.isApprovalReply('hello'), isFalse);
      expect(await chat.answerApprovalTyped('3 yes'), 'stale');
      expect(gateway.calls.where((c) => c.$1 == 'prompt.submit'), isEmpty);
      gateway.submitResult = {'approval_relay': 'answered'};
      expect(await chat.answerApprovalTyped('1 yes'), 'answered');
      final submit = gateway.calls.where((c) => c.$1 == 'prompt.submit').single;
      expect(submit.$2['text'], '1 yes');
      expect(chat.running, isFalse);
      expect(chat.items.whereType<NgUserItem>(), isEmpty);
    });

    testWidgets('nothing goes to the relay before the chat attached', (
      t,
    ) async {
      await t.pumpWidget(
        MaterialApp(home: Scaffold(body: NgApprovalRelayStack(chat: chat))),
      );
      await push(t, _card());
      expect(find.text('WHAT: run fixture 1'), findsOneWidget);
      expect(
        gateway.calls.where((c) => c.$1.startsWith('approval_relay.')),
        isEmpty,
      );
      // Attaching makes the same painted revision acknowledgeable.
      chat.debugRelayAttached();
      for (var i = 0; i < 4; i++) {
        await t.pump();
      }
      expect(
        gateway.calls.map((c) => c.$1).where((m) => m.startsWith('approval')),
        ['approval_relay.focus', 'approval_relay.ack'],
      );
    });

    testWidgets('a refused focus is said again on the next attach', (t) async {
      gateway.focusStatus = 'refused';
      await pump(t);
      gateway.focusStatus = 'ok';
      chat.debugRelayAttached();
      await t.pump();
      expect(
        gateway.calls.where((c) => c.$1 == 'approval_relay.focus').length,
        2,
      );
    });

    testWidgets('reconnect and move retire the card', (t) async {
      await pump(t);
      await push(t, _card());
      expect(find.text('WHAT: run fixture 1'), findsOneWidget);
      await push(t, _card(retired: true));
      expect(find.text('WHAT: run fixture 1'), findsNothing);
      await push(t, _card(id: 'arc-9'));
      expect(find.text('WHAT: run fixture 1'), findsOneWidget);
      gateway.debugReconnected();
      await t.pump();
      await t.pump();
      expect(find.text('WHAT: run fixture 1'), findsNothing);
    });

    testWidgets('a consumed typed send settles with no turn', (t) async {
      gateway.submitResult = {'approval_relay': 'stale'};
      await attach(t);
      final sent = await chat.send('1 yes');
      expect(
        sent,
        isTrue,
        reason:
            '${chat.items.whereType<NgUserItem>().firstOrNull?.failure} ${chat.error}',
      );
      expect(chat.running, isFalse);
      expect(chat.items.whereType<NgUserItem>(), isEmpty);
    });
  });
}

/// A NextGen gateway whose socket is "up" on a session-authority gateway and
/// whose calls are recorded and answered from fixed replies.
class _RelayGateway extends NextGenGateway {
  _RelayGateway()
    : super(
        SavedConnection(
          id: 'relay',
          label: 'relay',
          host: '10.0.0.5',
          port: 9119,
          apiKey: '',
          desktopGatewayUrl: 'http://10.0.0.5:9119',
          singleLogin: true,
          signInMethod: 'none',
        ),
      ) {
    readyFrame = {
      'params': {
        'type': 'gateway.ready',
        'payload': {'session_authority': true},
      },
    };
  }

  final calls = <(String, Map<String, dynamic>)>[];
  String ackStatus = 'ok';
  String focusStatus = 'ok';
  Map<String, dynamic> submitResult = {'status': 'queued'};
  final _socket = _UpSocket();

  @override
  WsClient? get socket => _socket;

  @override
  Future<Map<String, dynamic>> call(
    String method,
    Map<String, dynamic> params, {
    Duration timeout = const Duration(seconds: 30),
  }) async {
    calls.add((method, Map<String, dynamic>.from(params)));
    return switch (method) {
      'approval_relay.ack' => {'status': ackStatus},
      'approval_relay.answer' => {'status': 'answered'},
      'approval_relay.focus' => {'status': focusStatus},
      'session.resume' => {'session_id': 'rt', 'stored_session_id': 'stored'},
      'prompt.submit' => submitResult,
      _ => <String, dynamic>{},
    };
  }
}

/// Stands in for a connected socket: the controller only asks whether one
/// is up and compares its identity.
class _UpSocket implements WsClient {
  @override
  bool get isConnected => true;

  @override
  int get socketEpoch => 1;

  @override
  dynamic noSuchMethod(Invocation invocation) => null;
}
