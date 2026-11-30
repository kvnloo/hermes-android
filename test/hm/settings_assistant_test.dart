import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_android/core/services/android_share_intent_service.dart';
import 'package:hermes_android/hm/features/settings/assistant_screen.dart';

import 'settings_support.dart';

class _FakeAssistant extends HmAssistantPlatform {
  _FakeAssistant(this.current, {this.saves = true});

  HmAssistantStatus current;
  final bool saves;
  int openCalls = 0;
  final writes = <(String, bool)>[];

  @override
  Future<HmAssistantStatus> status() async => current;

  @override
  Future<bool> openAssistantSettings() async {
    openCalls++;
    return true;
  }

  @override
  Future<bool> setPreference(String key, bool value) async {
    writes.add((key, value));
    return saves;
  }
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  group('System Assistant page', () {
    testWidgets('not chosen yet: offers Android\'s picker', (tester) async {
      phoneSize(tester);
      final fake = _FakeAssistant(const HmAssistantStatus(selected: false));
      await tester.pumpWidget(hmTestApp(HmAssistantScreen(platform: fake)));
      await tester.pump();

      expect(find.text('System Assistant'), findsOneWidget);
      expect(
        find.text('Another app is your digital assistant'),
        findsOneWidget,
      );
      await tester.tap(find.text('Set as Digital Assistant'));
      await tester.pump();
      expect(fake.openCalls, 1);
    });

    testWidgets('chosen: says so, and Android coming back re-reads it', (
      tester,
    ) async {
      phoneSize(tester);
      final fake = _FakeAssistant(const HmAssistantStatus(selected: false));
      await tester.pumpWidget(hmTestApp(HmAssistantScreen(platform: fake)));
      await tester.pump();
      fake.current = const HmAssistantStatus(selected: true);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pump();
      expect(find.text('This app is your digital assistant'), findsOneWidget);
      expect(find.text('Android Assistant Settings'), findsOneWidget);
    });

    testWidgets('switches write through to Android', (tester) async {
      phoneSize(tester);
      final fake = _FakeAssistant(const HmAssistantStatus(selected: true));
      await tester.pumpWidget(hmTestApp(HmAssistantScreen(platform: fake)));
      await tester.pump();
      await tester.tap(find.byKey(const ValueKey('hm-assistant-listens')));
      await tester.pump();
      expect(fake.writes, [('listensAtOnce', true)]);
      final listens = tester.widget<Switch>(
        find.descendant(
          of: find.byKey(const ValueKey('hm-assistant-listens')),
          matching: find.byType(Switch),
        ),
      );
      expect(listens.value, isTrue);
    });

    testWidgets('a failed save rolls the switch back', (tester) async {
      phoneSize(tester);
      final failing = _FakeAssistant(
        const HmAssistantStatus(selected: true),
        saves: false,
      );
      await tester.pumpWidget(hmTestApp(HmAssistantScreen(platform: failing)));
      await tester.pump();
      await tester.ensureVisible(
        find.byKey(const ValueKey('hm-assistant-enter-sends')),
      );
      await tester.pump();
      await tester.tap(find.byKey(const ValueKey('hm-assistant-enter-sends')));
      await tester.pump();
      expect(failing.writes, [('enterSends', false)]);
      final enter = tester.widget<Switch>(
        find.descendant(
          of: find.byKey(const ValueKey('hm-assistant-enter-sends')),
          matching: find.byType(Switch),
        ),
      );
      expect(enter.value, isTrue);
      expect(find.text('Couldn’t save the assistant setting.'), findsOneWidget);
    });

    testWidgets('unavailable: says so, nothing to tap', (tester) async {
      phoneSize(tester);
      final fake = _FakeAssistant(const HmAssistantStatus(supported: false));
      await tester.pumpWidget(hmTestApp(HmAssistantScreen(platform: fake)));
      await tester.pump();
      expect(find.text('Not available on this device'), findsOneWidget);
      final button = tester.widget<OutlinedButton>(
        find.byKey(const ValueKey('hm-assistant-open-settings')),
      );
      expect(button.onPressed, isNull);
    });
  });

  test('no Android bridge reads as unsupported, not a crash', () async {
    final status = await const HmAssistantPlatform().status();
    expect(status.supported, isFalse);
    expect(await const HmAssistantPlatform().openAssistantSettings(), isFalse);
    expect(
      await const HmAssistantPlatform().setPreference('enterSends', true),
      isFalse,
    );
  });

  test('status parses the Android answer; unknown selection stays null', () {
    final s = HmAssistantStatus.fromPlatform({
      'selected': null,
      'listensAtOnce': true,
      'enterSends': false,
    });
    expect(s.supported, isTrue);
    expect(s.selected, isNull);
    expect(s.listensAtOnce, isTrue);
    expect(s.enterSends, isFalse);
    expect(HmAssistantStatus.fromPlatform(null).supported, isFalse);
  });

  test('an assistant question is sent on its own; a share stays a draft', () {
    final ask = AndroidSharePayload.fromPlatform({
      'text': ' What is this? ',
      'files': const [],
      'send': true,
    });
    expect(ask.autoSend, isTrue);
    expect(ask.text, 'What is this?');
    final share = AndroidSharePayload.fromPlatform({'text': 'hello'});
    expect(share.autoSend, isFalse);
    // Nothing to send without words.
    final empty = AndroidSharePayload.fromPlatform({
      'text': '  ',
      'send': true,
    });
    expect(empty.autoSend, isFalse);
  });

  test('manifest declares the assistant, its overlay and screen share', () {
    final manifest = File(
      'android/app/src/main/AndroidManifest.xml',
    ).readAsStringSync();
    final service = File(
      'android/app/src/main/res/xml/hm_assist_service.xml',
    ).readAsStringSync();
    for (final name in [
      '.assist.HmAssistService',
      '.assist.HmAssistSessionService',
      '.assist.HmAssistRecognitionService',
      '.assist.AssistOverlayActivity',
      '.assist.AssistEntry',
      '.assist.AssistScreenShareService',
    ]) {
      expect(manifest, contains('android:name="$name"'));
    }
    expect(manifest, contains('android.service.voice.VoiceInteractionService'));
    expect(manifest, contains('android.permission.BIND_VOICE_INTERACTION'));
    expect(manifest, contains('android:resource="@xml/hm_assist_service"'));
    expect(manifest, contains('android.intent.action.ASSIST'));
    expect(
      manifest,
      contains('android:foregroundServiceType="mediaProjection"'),
    );
    expect(
      manifest,
      contains('android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION'),
    );
    // The overlay and the screen-share service are private to the app.
    final overlay = RegExp(
      r'<activity\s+android:name="\.assist\.AssistOverlayActivity"[^>]*>',
    ).firstMatch(manifest)?.group(0);
    expect(overlay, isNotNull);
    expect(overlay, contains('android:exported="false"'));
    final share = RegExp(
      r'<service\s+android:name="\.assist\.AssistScreenShareService"[^>]*>',
    ).firstMatch(manifest)?.group(0);
    expect(share, contains('android:exported="false"'));
    expect(service, contains('android:supportsAssist="true"'));
    expect(
      service,
      contains(
        'android:sessionService="com.hermesagent.hermes_android.assist.HmAssistSessionService"',
      ),
    );
    expect(
      service,
      contains(
        'android:recognitionService="com.hermesagent.hermes_android.assist.HmAssistRecognitionService"',
      ),
    );
  });

  test('the platform channel name matches the Android side', () {
    final kotlin = File(
      'android/app/src/main/kotlin/com/hermesagent/hermes_android/assist/AssistPlatform.kt',
    ).readAsStringSync();
    expect(kotlin, contains('"${HmAssistantPlatform.channel.name}"'));
  });
}
