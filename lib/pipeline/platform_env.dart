// Conditional export so Web builds don't pull in dart:io.
// Resolves to platform_env_web.dart on Web (kIsWeb true), to
// platform_env_native.dart everywhere else (Linux desktop + Android).

export 'platform_env_native.dart'
    if (dart.library.html) 'platform_env_web.dart';
