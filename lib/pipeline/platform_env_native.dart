import 'dart:io' show Platform;

/// Tiny wrapper around `Platform.environment` so the Web build can stub it
/// out via the conditional export in `platform_env.dart`. On Web the call
/// always returns null (no process environment in a browser).
class PlatformEnv {
  static String? get(String key) => Platform.environment[key];
}
