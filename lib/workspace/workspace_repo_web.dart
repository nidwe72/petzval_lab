import 'dart:async';
import 'dart:convert';
import 'dart:html' as html;
import 'dart:typed_data';

import 'package:file_picker/file_picker.dart';
import 'package:http/http.dart' as http;

import 'workspace_impl.dart';
import 'workspace_repo.dart' show PickedJpeg;
import 'workspace_summary.dart';

/// Web-side workspace impl — calls the backend's GraphQL workspace surface.
/// Storage lives on the server, keyed by a browser-session id that we
/// generate once per browser/tab and stash in localStorage.
class WebWorkspaceImpl implements WorkspaceImpl {
  static const _sessionStorageKey = 'petzval-session-id';

  late final String _sessionId;
  late final Uri _baseUrl;
  final http.Client _http = http.Client();

  WebWorkspaceImpl() {
    _sessionId = _resolveSessionId();
    // window.location.origin is the canonical "scheme://host:port" without
    // a trailing slash — safer than Uri.base.replace, which can include
    // the document path that confuses string concatenation.
    final origin = html.window.location.origin;
    _baseUrl = Uri.parse('$origin/');
  }

  static String _resolveSessionId() {
    final existing = html.window.localStorage[_sessionStorageKey];
    if (existing != null && existing.isNotEmpty) return existing;
    // 6 random bytes → 12 hex chars + 'session-' prefix for readability.
    final rng = (DateTime.now().microsecondsSinceEpoch).toRadixString(16);
    final fresh = 'session-$rng';
    html.window.localStorage[_sessionStorageKey] = fresh;
    return fresh;
  }

  String get sessionId => _sessionId;

  // ---- list ---------------------------------------------------------------

  Future<List<WorkspaceSummary>> list() async {
    final data = await _query(
      r'query($s: ID!) { workspaces(sessionId: $s) '
      '{ id sourceFilename modifiedAt hasThumbnail } }',
      {'s': _sessionId},
    );
    final raw = (data['workspaces'] as List).cast<Map<String, dynamic>>();
    return raw.map(_summaryFrom).toList(growable: false);
  }

  WorkspaceSummary _summaryFrom(Map<String, dynamic> m) {
    final id = m['id'] as String;
    final hasThumb = (m['hasThumbnail'] as bool?) ?? false;
    final modifiedStr = m['modifiedAt'] as String? ?? '';
    final modifiedAt = DateTime.tryParse(modifiedStr) ?? DateTime.now();
    return WorkspaceSummary(
      id: id,
      sourceFilename: m['sourceFilename'] as String? ?? 'source.jpg',
      modifiedAt: modifiedAt.toLocal(),
      thumbnailPath: hasThumb
          ? '${_baseUrl}workspace/$_sessionId/$id/thumbnail.jpg'
          : null,
    );
  }

  // ---- create -------------------------------------------------------------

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

  Future<String> open(String id) async {
    final data = await _query(
      r'query($s: ID!, $id: ID!) { workspaceRecipe(sessionId: $s, id: $id) }',
      {'s': _sessionId, 'id': id},
    );
    return data['workspaceRecipe'] as String;
  }

  Future<Uint8List> readSource(String id) async {
    final resp = await _http.get(
        _baseUrl.replace(path: '/workspace/$_sessionId/$id/source.jpg'));
    if (resp.statusCode != 200) {
      throw StateError('readSource: HTTP ${resp.statusCode}');
    }
    return resp.bodyBytes;
  }

  Future<void> saveRecipe(String id, String recipeJson) async {
    await _query(
      r'mutation($s: ID!, $id: ID!, $r: String!) '
      r'{ saveRecipe(sessionId: $s, id: $id, recipeJson: $r) }',
      {'s': _sessionId, 'id': id, 'r': recipeJson},
    );
  }

  Future<void> saveThumbnail(String id, String stackJson) async {
    await _query(
      r'mutation($s: ID!, $id: ID!, $st: String!) '
      r'{ saveThumbnail(sessionId: $s, id: $id, stackJson: $st) }',
      {'s': _sessionId, 'id': id, 'st': stackJson},
    );
  }

  // ---- delete -------------------------------------------------------------

  Future<void> delete(String id) async {
    await _query(
      r'mutation($s: ID!, $id: ID!) '
      r'{ deleteWorkspace(sessionId: $s, id: $id) }',
      {'s': _sessionId, 'id': id},
    );
  }

  // ---- picker (browser file input via file_picker) ------------------------

  Future<PickedJpeg?> pickJpeg() async {
    final result = await FilePicker.platform.pickFiles(
      type: FileType.custom,
      allowedExtensions: const ['jpg', 'jpeg'],
      withData: true,
      dialogTitle: 'Open JPEG',
    );
    if (result == null || result.files.isEmpty) return null;
    final f = result.files.single;
    final bytes = f.bytes;
    if (bytes == null) return null;
    return PickedJpeg(bytes: bytes, sourceFilename: f.name);
  }

  /// On Web, picturesCopyPath returns the download URL the browser triggered
  /// in [exportWorkspace]. There's no separate Pictures folder concept.
  @override
  String picturesCopyPath(String displayName) =>
      '${_baseUrl}workspace/$_sessionId/export.jpg';

  @override
  Future<void> revealExportInFileManager() async {
    // No-op on Web — exportWorkspace already triggered the browser download.
  }

  // ---- export (server-side render + browser download) --------------------

  @override
  Future<String> exportWorkspace(String id, String stackJson) async {
    await _query(
      r'mutation($s: ID!, $id: ID!, $st: String!) '
      r'{ exportWorkspace(sessionId: $s, id: $id, stackJson: $st) }',
      {'s': _sessionId, 'id': id, 'st': stackJson},
    );
    final downloadUrl = '${_baseUrl}workspace/$_sessionId/$id/export.jpg';
    // Trigger the browser download via an invisible anchor click.
    final anchor = html.AnchorElement(href: downloadUrl)
      ..download = 'export.jpg'
      ..style.display = 'none';
    html.document.body!.append(anchor);
    anchor.click();
    anchor.remove();
    return downloadUrl;
  }

  // ---- transport helpers --------------------------------------------------

  Future<dynamic> _query(String query, Map<String, dynamic> variables) async {
    final body = jsonEncode({'query': query, 'variables': variables});
    final resp = await _http.post(
      _baseUrl.replace(path: '/graphql'),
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
    final resp = await _http.post(
      _baseUrl.replace(path: path),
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
