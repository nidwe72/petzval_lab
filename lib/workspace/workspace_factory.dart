// Conditional export — selects the right concrete WorkspaceImpl per platform.
// Native (Linux / Android) gets LinuxWorkspaceImpl; Web gets WebWorkspaceImpl.

export 'workspace_factory_native.dart'
    if (dart.library.html) 'workspace_factory_web.dart';
