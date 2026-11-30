// Settings → System Assistant: is this app Android's digital assistant, a
// way to Android's picker (an app can't choose itself), and the assistant
// bar's switches. The overlay itself is native (assist/ in the Android app),
// so the switches live in Android preferences, not here.
import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../../nextgen/theme/nextgen_theme.dart';
import '../../hm_ui.dart';
import 'settings_kit.dart';

/// What Android says about the assistant.
@immutable
class HmAssistantStatus {
  const HmAssistantStatus({
    this.supported = true,
    this.selected,
    this.listensAtOnce = false,
    this.enterSends = true,
  });

  /// False off Android (no system assistant there).
  final bool supported;

  /// Null when this Android version won't say.
  final bool? selected;
  final bool listensAtOnce;
  final bool enterSends;

  factory HmAssistantStatus.fromPlatform(Object? raw) {
    if (raw is! Map) return const HmAssistantStatus(supported: false);
    final selected = raw['selected'];
    return HmAssistantStatus(
      selected: selected is bool ? selected : null,
      listensAtOnce: raw['listensAtOnce'] == true,
      enterSends: raw['enterSends'] != false,
    );
  }

  HmAssistantStatus copyWith({bool? listensAtOnce, bool? enterSends}) =>
      HmAssistantStatus(
        supported: supported,
        selected: selected,
        listensAtOnce: listensAtOnce ?? this.listensAtOnce,
        enterSends: enterSends ?? this.enterSends,
      );
}

/// The Android side of the page; tests pass a fake.
class HmAssistantPlatform {
  const HmAssistantPlatform();

  static const channel = MethodChannel('com.hermesagent.hermes_android/assist');

  Future<HmAssistantStatus> status() async {
    try {
      return HmAssistantStatus.fromPlatform(
        await channel.invokeMethod<Object?>('status'),
      );
    } on MissingPluginException {
      return const HmAssistantStatus(supported: false);
    } on PlatformException {
      return const HmAssistantStatus(supported: false);
    }
  }

  Future<bool> openAssistantSettings() async {
    try {
      return await channel.invokeMethod<bool>('openAssistantSettings') ?? false;
    } on MissingPluginException {
      return false;
    } on PlatformException {
      return false;
    }
  }

  Future<bool> setPreference(String key, bool value) async {
    try {
      return await channel.invokeMethod<bool>('setPreference', {
            'key': key,
            'value': value,
          }) ??
          false;
    } on MissingPluginException {
      return false;
    } on PlatformException {
      return false;
    }
  }
}

class HmAssistantScreen extends StatefulWidget {
  const HmAssistantScreen({
    super.key,
    this.platform = const HmAssistantPlatform(),
  });

  final HmAssistantPlatform platform;

  @override
  State<HmAssistantScreen> createState() => _HmAssistantScreenState();
}

class _HmAssistantScreenState extends State<HmAssistantScreen>
    with WidgetsBindingObserver {
  HmAssistantStatus? _status;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    unawaited(_load());
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  // Back from Android's picker: the choice may have changed.
  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) unawaited(_load());
  }

  Future<void> _load() async {
    final status = await widget.platform.status();
    if (mounted) setState(() => _status = status);
  }

  Future<void> _set(String key, bool value) async {
    final before = _status;
    if (before == null) return;
    setState(
      () => _status = key == 'listensAtOnce'
          ? before.copyWith(listensAtOnce: value)
          : before.copyWith(enterSends: value),
    );
    final saved = await widget.platform.setPreference(key, value);
    if (!saved && mounted) {
      setState(() => _status = before);
      hmSettingsToast(context, 'Couldn’t save the assistant setting.');
    }
  }

  Future<void> _openPicker() async {
    final opened = await widget.platform.openAssistantSettings();
    if (!opened && mounted) {
      hmSettingsToast(context, 'Couldn’t open Android’s assistant settings.');
    }
  }

  @override
  Widget build(BuildContext context) {
    final c = NgColors.of(context);
    final status = _status;
    final supported = status?.supported ?? true;
    final selected = status?.selected;
    final stateLabel = !supported
        ? 'Not available on this device'
        : selected == true
        ? 'This app is your digital assistant'
        : selected == false
        ? 'Another app is your digital assistant'
        : 'Check Android’s digital assistant setting';
    return HmPage(
      title: 'System Assistant',
      children: [
        HmSettingsCard(
          icon: Icons.assistant_outlined,
          title: 'Digital Assistant',
          footnote:
              'Choose this app as the digital assistant app in Android settings. Then hold the power button, or swipe up from a bottom corner, to ask a bot about the screen you’re on. Android asks before an assistant can read the screen; without that, the screen is only sent when you share it with the + in the assistant’s bar.',
          children: [
            Text(
              status == null ? 'Checking…' : stateLabel,
              key: const ValueKey('hm-assistant-state'),
              style: HmType.value.copyWith(color: c.text3),
            ),
            const SizedBox(height: 12),
            SizedBox(
              width: double.infinity,
              child: OutlinedButton(
                key: const ValueKey('hm-assistant-open-settings'),
                onPressed: supported ? _openPicker : null,
                child: Text(
                  selected == true
                      ? 'Android Assistant Settings'
                      : 'Set as Digital Assistant',
                ),
              ),
            ),
          ],
        ),
        HmSettingsCard(
          title: 'Assistant bar',
          footnote:
              'Android’s digital assistant settings have their own switches for the screenshot and the screen text. This app never reads its own screens.',
          children: [
            HmToggleTile(
              key: const ValueKey('hm-assistant-listens'),
              icon: Icons.mic_none,
              title: 'Listen When It Opens',
              description:
                  'The mic starts when the assistant opens. Tap it to stop and type instead.',
              value: status?.listensAtOnce ?? false,
              onChanged: status == null || !supported
                  ? null
                  : (v) => _set('listensAtOnce', v),
            ),
            HmToggleTile(
              key: const ValueKey('hm-assistant-enter-sends'),
              icon: Icons.keyboard_return,
              title: 'Return Key Sends',
              description:
                  'Off: the return key starts a new line in the assistant’s bar.',
              value: status?.enterSends ?? true,
              onChanged: status == null || !supported
                  ? null
                  : (v) => _set('enterSends', v),
            ),
          ],
        ),
      ],
    );
  }
}
