import 'dart:convert';
import 'dart:io';
import 'dart:math' as math;
import 'dart:typed_data';

import '../pipeline/renderer.dart';
import 'recipe.dart';
import 'workspace_impl.dart';
import 'workspace_repo.dart' show PickedJpeg;
import 'workspace_summary.dart';

/// Linux-side implementation of WorkspaceRepo. All storage lives under
/// `$XDG_DATA_HOME/PetzvalStudio/workspaces/`, defaulting to
/// `~/.local/share/PetzvalStudio/workspaces/` when `XDG_DATA_HOME` is unset.
///
/// Per-workspace folder structure (identical on Android per SPEC §7.1):
///   <id>/source.jpg     copy of the originally-opened image
///   <id>/recipe.json    module stack, v1 schema
///   <id>/thumbnail.jpg  small preview for the browser tile
///   <id>/export.jpg     final B&W output (Phase 3+, absent here)
class LinuxWorkspaceImpl implements WorkspaceImpl {
  static const _thumbnailLongEdge = 256;
  static const _idHashBytes = 3; // 3 bytes -> 6 hex chars (per SPEC §7.1).

  Directory get _root {
    final xdg = Platform.environment['XDG_DATA_HOME'];
    final base = (xdg != null && xdg.isNotEmpty)
        ? xdg
        : '${Platform.environment['HOME']}/.local/share';
    return Directory('$base/PetzvalStudio/workspaces');
  }

  Directory _workspaceDir(String id) => Directory('${_root.path}/$id');

  // ---- list ---------------------------------------------------------------

  Future<List<WorkspaceSummary>> list() async {
    final root = _root;
    if (!await root.exists()) return const [];

    final summaries = <WorkspaceSummary>[];
    await for (final entry in root.list(followLinks: false)) {
      if (entry is! Directory) continue;
      final id = entry.uri.pathSegments
          .where((s) => s.isNotEmpty)
          .last;
      try {
        final summary = await _readSummary(id, entry);
        if (summary != null) summaries.add(summary);
      } catch (_) {
        // Skip workspaces whose recipe.json is missing or malformed — they
        // either belong to a future schema version or were partially written
        // during an interrupted create. Either way, don't crash the browser.
      }
    }
    summaries.sort((a, b) => b.modifiedAt.compareTo(a.modifiedAt));
    return summaries;
  }

  Future<WorkspaceSummary?> _readSummary(String id, Directory dir) async {
    final recipeFile = File('${dir.path}/recipe.json');
    if (!await recipeFile.exists()) return null;
    final raw = await recipeFile.readAsString();
    final map = jsonDecode(raw) as Map<String, dynamic>;
    final sourceFilename =
        map['sourceFilename'] as String? ?? 'source.jpg';
    final modifiedStr = map['modifiedAt'] as String? ?? '';
    final modifiedAt = DateTime.tryParse(modifiedStr) ??
        (await recipeFile.lastModified());

    final thumb = File('${dir.path}/thumbnail.jpg');
    final thumbPath = await thumb.exists() ? thumb.path : null;

    return WorkspaceSummary(
      id: id,
      sourceFilename: sourceFilename,
      modifiedAt: modifiedAt.toLocal(),
      thumbnailPath: thumbPath,
    );
  }

  // ---- create -------------------------------------------------------------

  Future<String> create(Uint8List jpegBytes,
      {required String sourceFilename}) async {
    final now = DateTime.now().toUtc();
    final id = _newId(now);
    final dir = _workspaceDir(id);
    await dir.create(recursive: true);

    final sourcePath = '${dir.path}/source.jpg';
    await File(sourcePath).writeAsBytes(jpegBytes, flush: true);

    // Initial recipe: passthrough until Phases 4+5 land real modules. Module
    // list order follows SPEC §2 (CA → Deblur → Sharpen → B&W); they're
    // all inactive in v1's default until the user toggles them.
    final nowIso = now.toIso8601String();
    final recipe = <String, dynamic>{
      'version': 1,
      'sourceFilename': sourceFilename,
      'createdAt': nowIso,
      'modifiedAt': nowIso,
      // SPEC §6.2.1: every module ships powered OFF; a freshly opened image is
      // shown untouched and the user powers on what they want. The `active`
      // flag is the single enable axis from here on.
      'modules': <Map<String, dynamic>>[
        {'id': 'ca', 'active': false, 'params': <String, dynamic>{}},
        {'id': 'deblur', 'active': false, 'params': <String, dynamic>{}},
        {'id': 'sharpen', 'active': false, 'params': <String, dynamic>{}},
        {'id': 'bw', 'active': false, 'params': <String, dynamic>{}},
      ],
    };
    await File('${dir.path}/recipe.json')
        .writeAsString(jsonEncode(recipe), flush: true);

    // Initial thumbnail so the browser tile isn't blank. Best-effort: if it
    // fails (e.g. renderer .so missing on this build) the create still
    // succeeds; the tile just renders without a thumbnail.
    try {
      await _writeThumbnail(dir.path, jpegBytes);
    } catch (_) {}

    return id;
  }

  String _newId(DateTime utc) {
    // <ISO-8601 UTC>_<6-char hex hash>, per SPEC §7.1. ISO-8601 strings
    // contain colons which most desktops don't mind but are awkward in shells;
    // strip the colons and the trailing 'Z'/fractional seconds so the dir
    // name is shell-friendly and still strictly sort-ordered.
    final ts = utc
        .toIso8601String()
        .replaceAll(':', '')
        .split('.')
        .first; // 2026-05-28T231032
    final rng = math.Random.secure();
    final hex = StringBuffer();
    for (var i = 0; i < _idHashBytes; i++) {
      hex.write(rng.nextInt(256).toRadixString(16).padLeft(2, '0'));
    }
    return '${ts}_${hex.toString()}';
  }

  // ---- open + save --------------------------------------------------------

  Future<String> open(String id) async {
    final f = File('${_workspaceDir(id).path}/recipe.json');
    if (!await f.exists()) {
      throw StateError('open: recipe.json not found for $id');
    }
    return f.readAsString();
  }

  Future<Uint8List> readSource(String id) async {
    final f = File('${_workspaceDir(id).path}/source.jpg');
    if (!await f.exists()) {
      throw StateError('readSource: source.jpg missing for $id');
    }
    return f.readAsBytes();
  }

  Future<void> saveRecipe(String id, String recipeJson) async {
    final map = jsonDecode(recipeJson) as Map<String, dynamic>;
    map['modifiedAt'] = DateTime.now().toUtc().toIso8601String();
    final f = File('${_workspaceDir(id).path}/recipe.json');
    // Atomic rename: write to .tmp first then rename, so a crash mid-write
    // leaves the previous recipe intact rather than a truncated file.
    final tmp = File('${f.path}.tmp');
    await tmp.writeAsString(jsonEncode(map), flush: true);
    await tmp.rename(f.path);
  }

  // ---- thumbnail ----------------------------------------------------------

  /// Saves a thumbnail rendered with the [stackJson] recipe applied. In
  /// Phase 2 the stackJson is effectively ignored (pass-through only) but
  /// the API matches the Android-side contract so the editor's exit hook
  /// can call it unchanged once Phase 3 lands.
  Future<void> saveThumbnail(String id, String stackJson) async {
    final dir = _workspaceDir(id);
    final sourceFile = File('${dir.path}/source.jpg');
    if (!await sourceFile.exists()) {
      throw StateError('saveThumbnail: source.jpg missing for $id');
    }
    final sourceBytes = await sourceFile.readAsBytes();
    await _writeThumbnail(dir.path, sourceBytes);
  }

  Future<void> _writeThumbnail(String dirPath, Uint8List sourceBytes) async {
    final r = Renderer.create();
    try {
      final status = await r.loadSource(sourceBytes);
      if (status != PzStatus.ok) {
        throw StateError('thumbnail: loadSource failed: $status');
      }
      final result = await r.render(const {
        'targetLongEdge': _thumbnailLongEdge,
        'fullRes': false,
        'modules': [
          {'id': 'passthrough', 'active': true, 'params': <String, dynamic>{}},
        ],
      });
      if (!result.ok || result.bytes == null) {
        throw StateError('thumbnail: render failed: ${result.status}');
      }
      final tmp = File('$dirPath/thumbnail.jpg.tmp');
      await tmp.writeAsBytes(result.bytes!, flush: true);
      await tmp.rename('$dirPath/thumbnail.jpg');
    } finally {
      r.dispose();
    }
  }

  // ---- delete -------------------------------------------------------------

  Future<void> delete(String id) async {
    final dir = _workspaceDir(id);
    if (await dir.exists()) {
      await dir.delete(recursive: true);
    }
  }

  // ---- picker -------------------------------------------------------------

  /// On Linux we bypass file_picker and spawn zenity directly, with the
  /// AppImage's GTK-environment bridging stripped. When file_picker spawns
  /// zenity inside the AppImage, zenity inherits GTK_DATA_PREFIX /
  /// GTK_EXE_PREFIX / LD_LIBRARY_PATH that point into the AppImage's
  /// bundled GTK — incompatible with the system zenity binary — and zenity
  /// dies on startup with a non-zero exit. file_picker then just returns
  /// null with no exception, which looks like nothing happens.
  /// Spawns the system zenity to pick a JPEG.
  ///
  /// We don't use the file_picker package on Linux because, when running
  /// inside an AppImage, it inherits linuxdeploy-plugin-gtk's environment
  /// overrides — most critically {@code GDK_PIXBUF_MODULE_FILE} pointing
  /// at a bundled pixbuf-loader cache that doesn't include the SVG loader
  /// system zenity needs to render Mint/GNOME icon themes. Result: zenity
  /// aborted on startup and file_picker returned null silently. Spawning
  /// zenity ourselves with the linuxdeploy variables stripped routes it to
  /// the user's system GTK installation.
  Future<PickedJpeg?> pickJpeg() async {
    final env = Map<String, String>.from(Platform.environment);
    for (final k in const [
      'GTK_DATA_PREFIX',
      'GTK_EXE_PREFIX',
      'GTK_PATH',
      'GTK_IM_MODULE_FILE',
      'GDK_PIXBUF_MODULE_FILE',
      'GDK_PIXBUF_MODULEDIR',
      'GIO_MODULE_DIR',
      'GIO_EXTRA_MODULES',
      'GSETTINGS_SCHEMA_DIR',
      'LD_LIBRARY_PATH',
      'LD_PRELOAD',
      'LIBVA_DRIVERS_PATH',
      'FONTCONFIG_PATH',
    ]) {
      env.remove(k);
    }
    env['XDG_DATA_DIRS'] = '/usr/local/share/:/usr/share/';

    final result = await Process.run(
      '/usr/bin/zenity',
      const [
        '--file-selection',
        '--title=Open JPEG',
        '--file-filter=JPEG | *.[jJ][pP][gG] *.[jJ][pP][eE][gG]',
        '--file-filter=All | *',
      ],
      environment: env,
      includeParentEnvironment: false,
    );
    if (result.exitCode != 0) return null;
    final path = (result.stdout as String).trim();
    if (path.isEmpty) return null;
    final bytes = await File(path).readAsBytes();
    return PickedJpeg(
      bytes: bytes,
      sourceFilename: path.split('/').last,
    );
  }

  // ---- export -------------------------------------------------------------

  Directory _picturesDir() {
    final xdg = Platform.environment['XDG_PICTURES_DIR'];
    final base = (xdg != null && xdg.isNotEmpty)
        ? xdg
        : '${Platform.environment['HOME']}/Pictures';
    return Directory('$base/PetzvalStudio');
  }

  /// Renders the workspace at full resolution with the given recipe stack,
  /// writes `export.jpg` into the workspace folder, AND copies it to
  /// $XDG_PICTURES_DIR/PetzvalStudio/<sourceFilename>. Returns the path of
  /// the in-workspace copy. (The editor's publishToPictures call on Linux
  /// is a no-op — the Pictures copy is done here, atomically with the
  /// workspace copy, so a successful export always lands both files.)
  Future<String> exportWorkspace(String id, String stackJson) async {
    final dir = _workspaceDir(id);
    final sourceFile = File('${dir.path}/source.jpg');
    if (!await sourceFile.exists()) {
      throw StateError('exportWorkspace: source.jpg missing for $id');
    }
    final sourceBytes = await sourceFile.readAsBytes();
    // Expand the algorithm-picker recipe the same way the editor preview does,
    // so the exported JPEG reflects the picked Sharpen algorithm (USM etc.)
    // rather than rendering the nested `sharpen` module as a no-op.
    final modules = expandModulesForBackend(Recipe.decode(stackJson).modules);

    final r = Renderer.create();
    Uint8List jpegBytes;
    try {
      final status = await r.loadSource(sourceBytes);
      if (status != PzStatus.ok) {
        throw StateError('exportWorkspace: loadSource failed: $status');
      }
      final result = await r.render({
        'targetLongEdge': 0, // ignored when fullRes is true
        'fullRes': true,
        'modules': modules,
      });
      if (!result.ok || result.bytes == null) {
        throw StateError(
            'exportWorkspace: render failed: ${result.status} ${result.error ?? ""}');
      }
      jpegBytes = result.bytes!;
    } finally {
      r.dispose();
    }

    // Atomic .tmp + rename for the workspace copy.
    final workspacePath = '${dir.path}/export.jpg';
    final tmpW = File('$workspacePath.tmp');
    await tmpW.writeAsBytes(jpegBytes, flush: true);
    await tmpW.rename(workspacePath);

    // Pictures copy. Mirror the source filename for human-friendliness.
    final pictures = _picturesDir();
    await pictures.create(recursive: true);
    final destName = await _resolveSourceFilename(id) ?? 'export.jpg';
    final picturesPath = '${pictures.path}/$destName';
    final tmpP = File('$picturesPath.tmp');
    await tmpP.writeAsBytes(jpegBytes, flush: true);
    await tmpP.rename(picturesPath);

    return workspacePath;
  }

  Future<String?> _resolveSourceFilename(String id) async {
    try {
      final recipe = await File('${_workspaceDir(id).path}/recipe.json')
          .readAsString();
      final map = jsonDecode(recipe) as Map<String, dynamic>;
      return map['sourceFilename'] as String?;
    } catch (_) {
      return null;
    }
  }

  /// Path of the Pictures-copy that [exportWorkspace] writes for the given
  /// display name. Doesn't touch disk.
  String picturesCopyPath(String displayName) =>
      '${_picturesDir().path}/$displayName';

  /// Opens the Pictures folder in the user's file manager (xdg-open). Doesn't
  /// fail loudly if the desktop environment doesn't support it.
  Future<void> revealExportInFileManager() async {
    try {
      await Process.start('xdg-open', [_picturesDir().path],
          mode: ProcessStartMode.detached);
    } catch (_) {
      // No xdg-open available; swallow. UI can show a snackbar.
    }
  }
}
