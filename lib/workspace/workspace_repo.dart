import 'dart:io' show Platform;
import 'dart:typed_data';

import 'package:flutter/foundation.dart' show kIsWeb;
import 'package:flutter/services.dart';

import 'workspace_factory.dart';
import 'workspace_impl.dart';
import 'workspace_summary.dart';

/// Public WorkspaceRepo surface — same shape across all platforms.
///
/// All storage / renderer operations are delegated to the platform's
/// [WorkspaceImpl] (picked at app start via [createPlatformWorkspaceImpl]).
/// Linux: filesystem-backed [LinuxWorkspaceImpl].
/// Web: HTTP-backed [WebWorkspaceImpl] against the page's origin.
/// Android: hybrid [AndroidWorkspaceImpl] — HTTP to the in-process Javalin
/// server, plus MethodChannel for SAF picking.
///
/// Android-only platform glue (share intent, MediaStore publish) is
/// invoked directly via the MethodChannel from this class.
class WorkspaceRepo {
  static const _channel = MethodChannel('at.sciens.petzval_studio/native');

  static final WorkspaceImpl _impl = createPlatformWorkspaceImpl();

  Future<PickedJpeg?> pickJpeg() => _impl.pickJpeg();

  Future<String> create(Uint8List jpegBytes,
          {required String sourceFilename}) =>
      _impl.create(jpegBytes, sourceFilename: sourceFilename);

  Future<List<WorkspaceSummary>> list() => _impl.list();

  /// Opens a workspace: returns the recipe JSON string. The caller is
  /// responsible for feeding source.jpg into the renderer via [readSource]
  /// + Renderer.loadSource.
  Future<String> open(String id) => _impl.open(id);

  Future<Uint8List> readSource(String id) => _impl.readSource(id);

  Future<void> saveRecipe(String id, String recipeJson) =>
      _impl.saveRecipe(id, recipeJson);

  Future<void> saveThumbnail(String id, String stackJson) =>
      _impl.saveThumbnail(id, stackJson);

  Future<void> delete(String id) => _impl.delete(id);

  /// Renders full-resolution and writes export.jpg. Linux: path of the
  /// in-workspace copy. Web: download URL the browser auto-fetches.
  /// Android: filesystem path to the in-workspace copy.
  Future<String> exportWorkspace(String id, String stackJson) =>
      _impl.exportWorkspace(id, stackJson);

  /// Fires Android's share sheet. Linux/Web don't have an equivalent; the
  /// editor uses [revealExportInFileManager] (Linux) or just leaves the
  /// browser download (Web).
  Future<void> shareExport(String path) async {
    if (_useAndroidPlatformGlue) {
      await _channel.invokeMethod('shareExport', {'path': path});
      return;
    }
    throw UnsupportedError('shareExport: no equivalent on this platform.');
  }

  /// Where the user can see the export from outside the app:
  /// - **Android:** MediaStore Pictures/PetzvalStudio/ content:// URI.
  /// - **Linux:** Pictures-folder path (the copy was made by exportWorkspace).
  /// - **Web:** the browser download URL.
  Future<String?> publishToPictures(
      {required String path, required String displayName}) async {
    if (_useAndroidPlatformGlue) {
      return _channel.invokeMethod<String>('publishToPictures', {
        'path': path,
        'displayName': displayName,
      });
    }
    return _impl.picturesCopyPath(displayName);
  }

  /// Linux only: opens the Pictures folder in the user's file manager.
  /// No-op on Web and Android.
  Future<void> revealExportInFileManager() async {
    if (_useAndroidPlatformGlue) return;
    await _impl.revealExportInFileManager();
  }

  /// True on Android only — the FlutterActivity-side MethodChannel handlers
  /// (shareExport, publishToPictures) are platform-specific glue not
  /// reproducible through the in-process Javalin server.
  bool get _useAndroidPlatformGlue {
    if (kIsWeb) return false;
    return Platform.isAndroid;
  }
}

class PickedJpeg {
  final Uint8List bytes;
  final String sourceFilename;
  const PickedJpeg({required this.bytes, required this.sourceFilename});
}
