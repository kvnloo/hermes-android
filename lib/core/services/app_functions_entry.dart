// The headless engine's side of the AppFunctions channel. `appFunctionsMain`
// in main.dart calls [runAppFunctionsHost]; the native service starts that
// entrypoint only on Android 16+, when the system binds the service.
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../../hm/features/settings/settings_prefs.dart';
import 'app_functions_host.dart';
import 'connection_manager.dart';
import 'hermes_sign_in.dart';

/// Reads the saved servers the way the app does, without the start-up
/// migration: the headless engine only reads, so it can never race the
/// app's own engine on a credential write.
Future<AfState> loadAppFunctionsState() async {
  final prefs = await SharedPreferences.getInstance();
  // The app's engine may have changed a setting since this engine started.
  await prefs.reload();
  final locked = prefs.getBool(HmSettingsPrefs.lockEnabledKey) ?? false;
  if (locked) return const AfState(servers: [], appLocked: true);
  await HermesSignInVault.instance.load().catchError((Object _) {});
  final connections = await ConnectionManager(
    prefs,
  ).loadConnectionsWithSecrets();
  return AfState(
    appLocked: false,
    servers: [
      for (final c in connections)
        () {
          final dash = DashboardClient.fromConnection(c);
          return AfServer(
            id: c.id,
            name: c.label,
            request: (method, endpoint, {body, query}) => dash.apiRequest(
              method,
              endpoint,
              body: body,
              queryParameters: query,
            ),
            close: dash.close,
          );
        }(),
    ],
  );
}

void runAppFunctionsHost() {
  WidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel(appFunctionsChannelName);
  final host = AppFunctionsHost(loadAppFunctionsState);
  channel.setMethodCallHandler((call) async {
    final args = call.arguments is Map
        ? Map<String, Object?>.from(call.arguments as Map)
        : <String, Object?>{};
    return host.handle(call.method, args);
  });
  // Tell the native side the handler is in place.
  channel.invokeMethod<void>('ready');
}
