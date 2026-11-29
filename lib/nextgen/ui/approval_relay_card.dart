// The host approval relay's rolling card in a NextGen chat (one per lane),
// and the chat's on-screen state reported as `approval_relay.focus`.
//
// A revision is acknowledged (`approval_relay.ack`) only from the frame that
// painted it, while this chat is on screen: its ticker runs, no other route
// covers it, and the app is in front. Buttons stay off until the host
// accepted that ACK, and answer exactly the message, epoch and item number
// shown. Every string is the host's redacted display text, rendered inert.
import 'package:flutter/material.dart';
import 'package:flutter/scheduler.dart';

import '../data/approval_relay.dart';
import '../data/chat_controller.dart';

class NgApprovalRelayStack extends StatefulWidget {
  const NgApprovalRelayStack({super.key, required this.chat, this.maxHeight});

  final NgChatController chat;

  /// The most height the stack takes above the composer; it scrolls past it.
  final double? maxHeight;

  @override
  State<NgApprovalRelayStack> createState() => _NgApprovalRelayStackState();
}

class _NgApprovalRelayStackState extends State<NgApprovalRelayStack>
    with WidgetsBindingObserver {
  bool _ticking = true;
  bool _routeCurrent = true;
  bool _focused = false;

  bool get _appInFront {
    final state = WidgetsBinding.instance.lifecycleState;
    return state == null || state == AppLifecycleState.resumed;
  }

  bool get _onScreen => mounted && _ticking && _routeCurrent && _appInFront;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    widget.chat.addListener(_chatChanged);
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _ticking = TickerMode.valuesOf(context).enabled;
    _routeCurrent = ModalRoute.isCurrentOf(context) != false;
    _report();
  }

  @override
  void didUpdateWidget(NgApprovalRelayStack oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (!identical(oldWidget.chat, widget.chat)) {
      oldWidget.chat.removeListener(_chatChanged);
      if (_focused) oldWidget.chat.setApprovalRelayFocus(false);
      _focused = false;
      widget.chat.addListener(_chatChanged);
      _report();
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) => _report();

  void _chatChanged() {
    if (!mounted) return;
    // A chat that just attached learns its focus; a new card gets painted.
    _report(force: true);
    setState(() {});
  }

  void _report({bool force = false}) {
    final on = _onScreen;
    if (on == _focused && !force) return;
    _focused = on;
    widget.chat.setApprovalRelayFocus(on);
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    widget.chat.removeListener(_chatChanged);
    if (_focused) widget.chat.setApprovalRelayFocus(false);
    super.dispose();
  }

  void _ackAfterPaint(NgApprovalCard card) {
    SchedulerBinding.instance.addPostFrameCallback((_) {
      if (!mounted || !_onScreen) return;
      if (!widget.chat.approvalRelay.isCurrent(card)) return;
      final box = context.findRenderObject();
      if (box is! RenderBox || !box.attached || !box.hasSize) return;
      if (box.size.height <= 0) return;
      widget.chat.ackApprovalCard(card);
    });
  }

  @override
  Widget build(BuildContext context) {
    final cards = widget.chat.approvalCards;
    if (cards.isEmpty) return const SizedBox.shrink();
    for (final card in cards) {
      if (!widget.chat.approvalRelay.confirmed(card)) _ackAfterPaint(card);
    }
    final column = Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        for (final card in cards)
          NgApprovalRelayCardView(
            key: ValueKey('approval-relay-card-${card.messageId}'),
            card: card,
            chat: widget.chat,
          ),
      ],
    );
    return ConstrainedBox(
      constraints: BoxConstraints(
        maxHeight: widget.maxHeight ?? MediaQuery.sizeOf(context).height * 0.5,
      ),
      child: SingleChildScrollView(child: column),
    );
  }
}

class NgApprovalRelayCardView extends StatelessWidget {
  const NgApprovalRelayCardView({
    super.key,
    required this.card,
    required this.chat,
  });

  final NgApprovalCard card;
  final NgChatController chat;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final relay = chat.approvalRelay;
    final live = relay.confirmed(card) && !relay.answered(card);
    return Card(
      margin: const EdgeInsets.fromLTRB(12, 6, 12, 6),
      child: Padding(
        padding: const EdgeInsets.all(12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          mainAxisSize: MainAxisSize.min,
          children: [
            Text(
              'Approval needed · ${card.lane}',
              key: ValueKey('approval-relay-lane-${card.lane}'),
              style: theme.textTheme.titleSmall,
            ),
            Text(
              'revision ${card.revision}',
              key: const ValueKey('approval-relay-revision'),
              style: theme.textTheme.bodySmall,
            ),
            for (final item in card.items)
              _ItemView(item: item, card: card, chat: chat, live: live),
            for (final note in card.notes)
              Padding(
                padding: const EdgeInsets.only(top: 6),
                child: Text(
                  '${note.number}: ${note.text}',
                  key: ValueKey('approval-relay-note-${note.number}'),
                  style: theme.textTheme.bodySmall,
                ),
              ),
            if (card.items.isNotEmpty)
              Padding(
                padding: const EdgeInsets.only(top: 6),
                child: Text(
                  live
                      ? 'Or type e.g. "${card.items.first.number} yes" here.'
                      : 'Showing this card to the host…',
                  style: theme.textTheme.bodySmall,
                ),
              ),
          ],
        ),
      ),
    );
  }
}

class _ItemView extends StatelessWidget {
  const _ItemView({
    required this.item,
    required this.card,
    required this.chat,
    required this.live,
  });

  final NgApprovalItem item;
  final NgApprovalCard card;
  final NgChatController chat;
  final bool live;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    Widget field(String label, String value) => Padding(
      padding: const EdgeInsets.only(top: 2),
      child: Text('$label: $value', style: theme.textTheme.bodyMedium),
    );
    final n = item.number;
    return Padding(
      key: ValueKey('approval-relay-item-$n'),
      padding: const EdgeInsets.only(top: 10),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        mainAxisSize: MainAxisSize.min,
        children: [
          Text(
            '$n · ${item.profile}${item.cardId.isEmpty ? '' : ' · ${item.cardId}'}',
            style: theme.textTheme.labelLarge,
          ),
          field('WHAT', item.what),
          field('WHY', item.why),
          field('RISK', item.risk),
          field('UNDO', item.undo),
          // The redacted command, collapsed until asked for.
          ExpansionTile(
            key: ValueKey('approval-relay-command-$n'),
            tilePadding: EdgeInsets.zero,
            dense: true,
            title: const Text('Command (redacted)'),
            children: [
              Align(
                alignment: Alignment.centerLeft,
                child: SelectableText(
                  item.command,
                  style: const TextStyle(fontFamily: 'monospace', fontSize: 12),
                ),
              ),
            ],
          ),
          Row(
            children: [
              FilledButton(
                key: ValueKey('approval-relay-yes-$n'),
                onPressed: live
                    ? () => chat.answerApprovalItem(card, n, approve: true)
                    : null,
                child: Text('Approve $n'),
              ),
              const SizedBox(width: 8),
              OutlinedButton(
                key: ValueKey('approval-relay-no-$n'),
                onPressed: live
                    ? () => chat.answerApprovalItem(card, n, approve: false)
                    : null,
                child: Text('Deny $n'),
              ),
            ],
          ),
        ],
      ),
    );
  }
}
