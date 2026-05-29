import 'dart:typed_data';

import 'workspace_repo.dart' show PickedJpeg;
import 'workspace_summary.dart';

/// Common surface implemented by [LinuxWorkspaceImpl] (Linux desktop / Android
/// later) and [WebWorkspaceImpl] (Flutter Web). [WorkspaceRepo] keeps a single
/// instance of the platform-appropriate impl, picked at app start via the
/// conditional [workspace_factory_native.dart] / [workspace_factory_web.dart]
/// indirection.
abstract class WorkspaceImpl {
  Future<List<WorkspaceSummary>> list();
  Future<String> create(Uint8List jpegBytes, {required String sourceFilename});
  Future<String> open(String id);
  Future<Uint8List> readSource(String id);
  Future<void> saveRecipe(String id, String recipeJson);
  Future<void> saveThumbnail(String id, String stackJson);
  Future<void> delete(String id);
  Future<PickedJpeg?> pickJpeg();

  /// Returns a platform-meaningful "where the export landed" string:
  /// - Linux: path to the in-workspace `export.jpg`.
  /// - Web: download URL the browser auto-triggers.
  Future<String> exportWorkspace(String id, String stackJson);

  /// "Where the user can see the export from outside the app." Linux returns
  /// a Pictures-folder path; Web returns a download URL.
  String picturesCopyPath(String displayName);

  /// Linux-only side-effect; web impl is a no-op.
  Future<void> revealExportInFileManager();
}
