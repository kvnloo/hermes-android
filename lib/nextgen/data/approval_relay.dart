// The rolling approval card of the host's approval relay (Hermes
// `gateway/approval_relay/desktop.py`, wire `approval_relay.*`), as one
// NextGen chat holds it.
//
// The host publishes `approval_relay.card` on the session this chat is
// attached to: one card per lane (product), one `message_id` per lane that is
// edited in place (`revision` grows) until the host moves the card to another
// viewer (`retired: true`) or a new relay generation starts (`epoch`). Every
// display string was already redacted and sanitized by the host; it is shown
// as inert text and never parsed back as an answer.
//
// Owner input is bound to what was on screen:
//  * `approval_relay.ack` names the exact revision this chat painted;
//  * buttons answer with explicit stable item numbers (`3 yes`) on the
//    message and epoch shown, and only after that revision was acknowledged;
//  * typed `1 yes, 2 no` goes to the host only while exactly one acknowledged
//    card is shown and every number is on it; otherwise nothing is sent.
import 'dart:collection';

/// The relay's reply grammar (`gateway/approval_relay/relay.py` `_REPLY`).
final RegExp ngApprovalReplyGrammar = RegExp(
  r'^[1-9][0-9]{0,11} (?:yes|no)(?:, *[1-9][0-9]{0,11} (?:yes|no))*$',
);

/// The owner's typed answer in the relay's exact grammar, or null. Only case
/// and whitespace are normalized, as the host does (`render.normalize_reply`).
String? ngNormalizeApprovalReply(String? text) {
  if (text == null || text.length > 160) return null;
  final collapsed = text.trim().toLowerCase().replaceAll(RegExp(r'\s+'), ' ');
  final s = collapsed.replaceAll(RegExp(r'\s*,\s*'), ', ');
  return ngApprovalReplyGrammar.hasMatch(s) ? s : null;
}

/// The item numbers a normalized reply names.
Set<int> ngApprovalReplyNumbers(String reply) => {
  for (final part in reply.split(', ')) int.parse(part.split(' ').first),
};

bool _cleanId(Object? v) =>
    v is String &&
    v.isNotEmpty &&
    v.length <= 256 &&
    v.trim() == v &&
    !v.codeUnits.any((u) => u < 32 || (u >= 127 && u <= 159));

String _text(Object? v, [int max = 2000]) {
  final s = v is String ? v : '';
  return s.length <= max ? s : '${s.substring(0, max)}…';
}

class NgApprovalItem {
  const NgApprovalItem({
    required this.number,
    required this.profile,
    required this.cardId,
    required this.what,
    required this.why,
    required this.risk,
    required this.undo,
    required this.command,
  });

  final int number;
  final String profile;
  final String cardId;
  final String what;
  final String why;
  final String risk;
  final String undo;

  /// The redacted command, shown collapsed.
  final String command;

  static NgApprovalItem? parse(Object? raw) {
    if (raw is! Map) return null;
    final number = raw['number'];
    if (number is! int || number < 1 || number > 999999999999) return null;
    return NgApprovalItem(
      number: number,
      profile: _text(raw['profile'], 300),
      cardId: _text(raw['card_id'], 300),
      what: _text(raw['what'], 300),
      why: _text(raw['why'], 300),
      risk: _text(raw['risk'], 300),
      undo: _text(raw['undo'], 300),
      command: _text(raw['command'], 1700),
    );
  }
}

class NgApprovalNote {
  const NgApprovalNote(this.number, this.text);
  final int number;
  final String text;
}

/// One revision of one lane's card, exactly as the host published it.
class NgApprovalCard {
  const NgApprovalCard({
    required this.messageId,
    required this.lane,
    required this.epoch,
    required this.revision,
    required this.items,
    required this.notes,
  });

  final String messageId;
  final String lane;
  final String epoch;
  final int revision;
  final List<NgApprovalItem> items;
  final List<NgApprovalNote> notes;

  /// The identity of what is on screen: an ACK and an answer name it.
  String get receipt => '$messageId|$epoch|$revision';

  bool get isEmpty => items.isEmpty && notes.isEmpty;

  Set<int> get numbers => {for (final i in items) i.number};

  /// A non-retired card payload, or null when malformed (never shown).
  static NgApprovalCard? parse(Map<String, dynamic> p) {
    final messageId = p['message_id'];
    final lane = p['lane'];
    final epoch = p['epoch'];
    final revision = p['revision'];
    final items = p['items'];
    final notes = p['notes'];
    if (!_cleanId(messageId) ||
        lane is! String ||
        lane.length > 300 ||
        !_cleanId(epoch) ||
        revision is! int ||
        revision < 0 ||
        p['format'] != 'plain' ||
        p['retired'] != false ||
        items is! List ||
        items.length > 8 ||
        (notes != null && notes is! List)) {
      return null;
    }
    final parsed = <NgApprovalItem>[];
    final seen = <int>{};
    for (final raw in items) {
      final item = NgApprovalItem.parse(raw);
      if (item == null || !seen.add(item.number)) return null;
      parsed.add(item);
    }
    return NgApprovalCard(
      messageId: messageId as String,
      lane: lane,
      epoch: epoch as String,
      revision: revision,
      items: List.unmodifiable(parsed),
      notes: List.unmodifiable([
        for (final raw in (notes as List?) ?? const [])
          if (raw is Map && raw['number'] is int)
            NgApprovalNote(raw['number'] as int, _text(raw['text'], 300)),
      ]),
    );
  }
}

/// The cards one chat shows, one per lane, plus what this chat told the host
/// about them. Never answers anything by itself.
class NgApprovalCards {
  final LinkedHashMap<String, NgApprovalCard> _byLane = LinkedHashMap();
  final LinkedHashSet<String> _retired = LinkedHashSet();
  final Set<String> _acked = {};
  final Set<String> _ackInFlight = {};
  final Set<String> _answered = {};
  static const _maxRetired = 128;

  /// The cards with something to show, oldest lane first.
  List<NgApprovalCard> get visible => [
    for (final card in _byLane.values)
      if (!card.isEmpty) card,
  ];

  NgApprovalCard? forLane(String lane) => _byLane[lane];

  /// Whether [card] is still the current revision of its lane.
  bool isCurrent(NgApprovalCard card) =>
      _byLane[card.lane]?.receipt == card.receipt;

  /// The host acknowledged that this exact revision is the one on screen.
  bool confirmed(NgApprovalCard card) =>
      isCurrent(card) && _acked.contains(card.receipt);

  bool answered(NgApprovalCard card) => _answered.contains(card.receipt);

  void _retire(String messageId) {
    _retired.add(messageId);
    while (_retired.length > _maxRetired) {
      _retired.remove(_retired.first);
    }
  }

  /// Applies one `approval_relay.card` payload; true when what is shown
  /// changed. Older revisions, retired messages and malformed payloads are
  /// ignored.
  bool apply(Map<String, dynamic> payload) {
    final messageId = payload['message_id'];
    if (!_cleanId(messageId)) return false;
    if (payload['retired'] == true) {
      _retire(messageId as String);
      final lanes = [
        for (final e in _byLane.entries)
          if (e.value.messageId == messageId) e.key,
      ];
      for (final lane in lanes) {
        _byLane.remove(lane);
      }
      return lanes.isNotEmpty;
    }
    final card = NgApprovalCard.parse(payload);
    if (card == null || _retired.contains(card.messageId)) return false;
    final existing = _byLane[card.lane];
    if (existing != null &&
        existing.messageId == card.messageId &&
        existing.epoch == card.epoch &&
        card.revision <= existing.revision) {
      return false; // a replayed or out-of-order older revision
    }
    if (existing != null && existing.messageId != card.messageId) {
      // The host rebound the lane: the old message's answers stop working.
      _retire(existing.messageId);
    }
    _byLane[card.lane] = card;
    return true;
  }

  /// A reconnect: this socket's cards are gone; the host re-shows the live
  /// one (same message id) when the chat attaches again, and it is
  /// acknowledged again only once painted again.
  void clear() {
    _byLane.clear();
    _acked.clear();
    _ackInFlight.clear();
  }

  bool beginAck(NgApprovalCard card) {
    if (!isCurrent(card) || card.isEmpty) return false;
    if (_acked.contains(card.receipt)) return false;
    return _ackInFlight.add(card.receipt);
  }

  void endAck(NgApprovalCard card, {required bool ok}) {
    _ackInFlight.remove(card.receipt);
    if (ok && isCurrent(card)) _acked.add(card.receipt);
  }

  void markAnswered(NgApprovalCard card) => _answered.add(card.receipt);

  /// The single acknowledged card a typed reply may go to, or why not.
  ({NgApprovalCard? card, String? refusal}) typedTarget(String reply) {
    final shown = visible.where((c) => c.items.isNotEmpty).toList();
    if (shown.isEmpty) return (card: null, refusal: 'no_card');
    if (shown.length > 1) return (card: null, refusal: 'ambiguous');
    final card = shown.single;
    if (!confirmed(card) || answered(card)) {
      return (card: null, refusal: 'stale');
    }
    if (!card.numbers.containsAll(ngApprovalReplyNumbers(reply))) {
      return (card: null, refusal: 'stale');
    }
    return (card: card, refusal: null);
  }
}

/// What the person reads for a relay status that did not answer anything.
String? ngApprovalRelayStatusText(String status) => switch (status) {
  'answered' => null,
  'stale' =>
    'That approval card changed before your answer arrived. Nothing ran; '
        'answer the card as it is now.',
  'ambiguous' =>
    'More than one approval card is open here. Use the buttons on the card '
        'you mean. Nothing ran.',
  'no_card' =>
    'No approval card is open in this chat. Nothing was sent to the agent.',
  'refused' => 'The approval answer was refused. Nothing ran.',
  _ => 'The approval answer was not accepted. Nothing ran.',
};
