import 'dart:io' show Platform;

import 'workspace_impl.dart';
import 'workspace_repo_android.dart';
import 'workspace_repo_linux.dart';

WorkspaceImpl createPlatformWorkspaceImpl() {
  if (Platform.isAndroid) return AndroidWorkspaceImpl();
  return LinuxWorkspaceImpl();
}
