import 'dart:convert';
import 'dart:typed_data';

import 'package:flutter/services.dart' show MethodChannel;
import 'package:http/http.dart' as http;

import 'workspace_impl.dart';
import 'workspace_repo.dart' show PickedJpeg;
import 'workspace_summary.dart';

/// Android-side WorkspaceImpl. Hybrid:
///
/// - **Workspace storage** lives on the in-process Javalin backend via
///   HTTP/GraphQL, exactly like Web. Backend's WorkspaceService was passed
///   an Android-app-private storage root by MainActivity, so the workspace
///   files land under {@code /Android/data/at.sciens.petzval_studio/files/
///   PetzvalStudio/workspaces/<sessionId>/<workspaceId>/}.
/// - **Platform glue** (file picker, MediaStore publish, share intent, EXIF
///   copy) routes through the MethodChannel handlers in MainActivity.kt.
///
/// The {@code sessionId} is a fixed "device" — one app per device, no need
/// for browser-style isolation.
class AndroidWorkspaceImpl implements WorkspaceImpl {
  static const _channel = MethodChannel('at.sciens.petzval_studio/native');
  static const _sessionId = 'device';

  final http.Client _http = http.Client();
  Future<Uri>? _baseUrlFuture;

  Future<Uri> _baseUrl() async {
    _baseUrlFuture ??= _resolveBaseUrl();
    return _baseUrlFuture!;
  }

  Future<Uri> _resolveBaseUrl() async {
    final port = await _channel.invokeMethod<int>('getBackendPort');
    if (port == null || port <= 0) {
      throw StateError('Android getBackendPort returned: $port');
    }
    return Uri.parse('http://127.0.0.1:$port');
  }

  // ---- list ---------------------------------------------------------------

  @override
  Future<List<WorkspaceSummary>> list() async {
    final data = await _query(
      r'query($s: ID!) { workspaces(sessionId: $s) '
      '{ id sourceFilename modifiedAt hasThumbnail } }',
      {'s': _sessionId},
    );
    final raw = (data['workspaces'] as List).cast<Map<String, dynamic>>();
    final base = await _baseUrl();
    return raw
        .map((m) => _summaryFrom(m, base))
        .toList(growable: false);
  }

  WorkspaceSummary _summaryFrom(Map<String, dynamic> m, Uri base) {
    final id = m['id'] as String;
    final hasThumb = (m['hasThumbnail'] as bool?) ?? false;
    final modifiedStr = m['modifiedAt'] as String? ?? '';
    final modifiedAt = DateTime.tryParse(modifiedStr) ?? DateTime.now();
    return WorkspaceSummary(
      id: id,
      sourceFilename: m['sourceFilename'] as String? ?? 'source.jpg',
      modifiedAt: modifiedAt.toLocal(),
      thumbnailPath: hasThumb
          ? '${base}workspace/$_sessionId/$id/thumbnail.jpg'
          : null,
    );
  }

  // ---- create -------------------------------------------------------------

  @override
  Future<String> create(Uint8List jpegBytes,
      {required String sourceFilename}) async {
    final uploadId = await _postBytes('/upload', jpegBytes);
    final data = await _query(
      r'mutation($s: ID!, $u: ID!, $f: String!) '
      r'{ createWorkspace(sessionId: $s, jpegUploadId: $u, sourceFilename: $f) '
      '{ id } }',
      {'s': _sessionId, 'u': uploadId, 'f': sourceFilename},
    );
    return (data['createWorkspace'] as Map<String, dynamic>)['id'] as String;
  }

  // ---- open + readSource + save ------------------------------------------

  @override
  Future<String> open(String id) async {
    final data = await _query(
      r'query($s: ID!, $id: ID!) { workspaceRecipe(sessionId: $s, id: $id) }',
      {'s': _sessionId, 'id': id},
    );
    return data['workspaceRecipe'] as String;
  }

  @override
  Future<Uint8List> readSource(String id) async {
    final base = await _baseUrl();
    final resp = await _http.get(
      base.replace(path: '/workspace/$_sessionId/$id/source.jpg'),
    );
    if (resp.statusCode != 200) {
      throw StateError('readSource: HTTP ${resp.statusCode}');
    }
    return resp.bodyBytes;
  }

  @override
  Future<void> saveRecipe(String id, String recipeJson) async {
    await _query(
      r'mutation($s: ID!, $id: ID!, $r: String!) '
      r'{ saveRecipe(sessionId: $s, id: $id, recipeJson: $r) }',
      {'s': _sessionId, 'id': id, 'r': recipeJson},
    );
  }

  @override
  Future<void> saveThumbnail(String id, String stackJson) async {
    await _query(
      r'mutation($s: ID!, $id: ID!, $st: String!) '
      r'{ saveThumbnail(sessionId: $s, id: $id, stackJson: $st) }',
      {'s': _sessionId, 'id': id, 'st': stackJson},
    );
  }

  // ---- delete -------------------------------------------------------------

  @override
  Future<void> delete(String id) async {
    await _query(
      r'mutation($s: ID!, $id: ID!) '
      r'{ deleteWorkspace(sessionId: $s, id: $id) }',
      {'s': _sessionId, 'id': id},
    );
  }

  // ---- picker (SAF via MethodChannel) -----------------------------------

  @override
  Future<PickedJpeg?> pickJpeg() async {
    final raw =
        await _channel.invokeMethod<Map<dynamic, dynamic>>('pickJpeg');
    if (raw == null) return null;
    return PickedJpeg(
      bytes: raw['jpegBytes'] as Uint8List,
      sourceFilename: raw['sourceFilename'] as String,
    );
  }

  // ---- export ------------------------------------------------------------

  @override
  Future<String> exportWorkspace(String id, String stackJson) async {
    await _query(
      r'mutation($s: ID!, $id: ID!, $st: String!) '
      r'{ exportWorkspace(sessionId: $s, id: $id, stackJson: $st) }',
      {'s': _sessionId, 'id': id, 'st': stackJson},
    );
    // Backend wrote /Android/data/.../PetzvalStudio/workspaces/<sid>/<wid>/export.jpg
    // We need its absolute filesystem path for FileProvider URI on the
    // share intent and for the MediaStore publish input. Compute via the
    // app's external files dir.
    final dir = await _externalAppFilesDir();
    return '$dir/PetzvalStudio/workspaces/$_sessionId/$id/export.jpg';
  }

  Future<String> _externalAppFilesDir() async {
    // We don't have getExternalFilesDir from Dart directly, so we walk back
    // from a temp file via path_provider. As a fallback when path_provider
    // isn't pulled in yet, infer from /sdcard/Android/data/<pkg>/files.
    // Phase 10 polish can replace this with path_provider properly.
    return '/sdcard/Android/data/at.sciens.petzval_studio/files';
  }

  @override
  String picturesCopyPath(String displayName) =>
      '/sdcard/Pictures/PetzvalStudio/$displayName';

  @override
  Future<void> revealExportInFileManager() async {
    // No-op on Android; the share intent / Pictures publish are the
    // user-visible affordances.
  }

  // ---- transport helpers --------------------------------------------------

  Future<dynamic> _query(String query, Map<String, dynamic> variables) async {
    final base = await _baseUrl();
    final body = jsonEncode({'query': query, 'variables': variables});
    final resp = await _http.post(
      base.replace(path: '/graphql'),
      headers: const {'Content-Type': 'application/json'},
      body: body,
    );
    if (resp.statusCode != 200) {
      throw StateError('graphql HTTP ${resp.statusCode}: ${resp.body}');
    }
    final decoded = jsonDecode(resp.body) as Map<String, dynamic>;
    if (decoded['errors'] != null) {
      throw StateError('graphql errors: ${jsonEncode(decoded['errors'])}');
    }
    return decoded['data'];
  }

  Future<String> _postBytes(String path, Uint8List bytes) async {
    final base = await _baseUrl();
    final resp = await _http.post(
      base.replace(path: path),
      headers: const {'Content-Type': 'application/octet-stream'},
      body: bytes,
    );
    if (resp.statusCode != 200) {
      throw StateError('upload HTTP ${resp.statusCode}: ${resp.body}');
    }
    final decoded = jsonDecode(resp.body) as Map<String, dynamic>;
    return decoded['uploadId'] as String;
  }

}
