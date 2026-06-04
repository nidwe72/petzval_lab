import 'dart:async';
import 'dart:convert';
import 'dart:io' show Platform;
import 'dart:typed_data';

import 'package:flutter/foundation.dart' show kIsWeb;
import 'package:flutter/services.dart' show MethodChannel;
import 'package:http/http.dart' as http;
import 'package:web_socket_channel/web_socket_channel.dart';

import 'platform_env.dart';

// ---- Result type ------------------------------------------------------------

/// Outcome of [Renderer.render]. [bytes] is null when [status] is non-OK
/// (including [PzStatus.cancelled]).
class RenderResult {
  final PzStatus status;
  final Uint8List? bytes;
  final int width;
  final int height;
  final String? error;

  const RenderResult({
    required this.status,
    required this.bytes,
    required this.width,
    required this.height,
    this.error,
  });

  bool get ok => status == PzStatus.ok;
}

enum PzStatus {
  ok,
  invalidArg,
  decode,
  noSource,
  jsonParse,
  jsonSchema,
  unknownModule,
  encode,
  cancelled,
  internal,
  unknown,
}

// ---- Renderer ---------------------------------------------------------------

/// Dart-side handle to the Petzval Studio renderer backend.
///
/// Same public surface across platforms. The implementation talks to the
/// Java backend (sidecar on Linux, in-process on Android, hosted server on
/// Web) over HTTP/GraphQL.
///
/// Phase 11.N: the `render` mutation returns a `renderId` immediately; we
/// open the `renderEvents` WebSocket subscription to stream a live percentage
/// and learn when the render finishes, then fetch the bytes from `/result`
/// (which returns at once, since the render is already done). `cancel`
/// targets the in-flight render via the `cancel` mutation.
class Renderer {
  static String? _cachedVersion;
  static Object? _cachedLoadError;

  /// Returns the renderer's version string, or null if the backend is not
  /// reachable. Caches the value for the life of the process.
  static Future<String?> fetchVersion() async {
    if (_cachedVersion != null) return _cachedVersion;
    if (_cachedLoadError != null) return null;
    try {
      final result = await _backend()._query('{ petzvalVersion }');
      _cachedVersion = (result['petzvalVersion'] as String?) ?? 'unknown';
      return _cachedVersion;
    } catch (e) {
      _cachedLoadError = e;
      return null;
    }
  }

  /// Synchronous wrapper for callers that already have the version cached
  /// (i.e. fetchVersion() has been called and completed at least once).
  /// Returns null if the version isn't cached yet.
  static String? version() => _cachedVersion;
  static Object? get loadError => _cachedLoadError;

  final _Backend _b;
  bool _disposed = false;

  /// The render currently in flight, so [cancel] knows what to target.
  String? _inFlightRenderId;

  Renderer._(this._b);

  /// Creates a fresh renderer handle. Cheap — no backend calls.
  factory Renderer.create() {
    return Renderer._(_backend());
  }

  static _Backend? _cachedBackend;
  static _Backend _backend() {
    return _cachedBackend ??= _Backend();
  }

  void dispose() {
    _disposed = true;
  }

  /// Uploads [jpegBytes] and asks the backend to decode + sRGB-linearise it
  /// as the working source.
  Future<PzStatus> loadSource(Uint8List jpegBytes) async {
    if (_disposed) throw StateError('Renderer disposed.');
    try {
      final uploadId = await _b._postBytes('/upload', jpegBytes);
      await _b._query(
        r'mutation($id: ID!) { loadSource(jpegUploadId: $id) { width height } }',
        variables: {'id': uploadId},
      );
      return PzStatus.ok;
    } catch (e) {
      return _classify(e);
    }
  }

  /// Runs the module stack described by [request] against the current source.
  /// [request] follows the GraphQL RenderRequestInput shape — same keys
  /// (`targetLongEdge`, `fullRes`, `modules`) as the schema.
  ///
  /// [onProgress] (optional) receives the pipeline completion fraction in
  /// `[0,1]` as the render advances — driven per-tile by the heavy modules
  /// (DeepInv/Upscayl) via the `renderEvents` subscription.
  Future<RenderResult> render(
    Map<String, dynamic> request, {
    void Function(double fraction)? onProgress,
  }) async {
    if (_disposed) throw StateError('Renderer disposed.');
    try {
      final data = await _b._query(
        r'mutation($r: RenderRequestInput!) { render(request: $r) }',
        variables: {'r': request},
      );
      final renderId = data['render'] as String;
      _inFlightRenderId = renderId;
      try {
        // Stream progress and block (without holding an HTTP request open)
        // until the render reaches a terminal event over the WebSocket.
        await _b._awaitRenderDone(renderId, onProgress);
      } catch (_) {
        // WebSocket unavailable/failed — fall through to the blocking GET,
        // which also waits for completion (localhost transitional path).
      }
      // Render is done; this returns immediately with the bytes.
      return await _b._getResult(renderId);
    } catch (e) {
      return RenderResult(
        status: _classify(e),
        bytes: null,
        width: 0,
        height: 0,
        error: e.toString(),
      );
    } finally {
      _inFlightRenderId = null;
    }
  }

  /// Asks the renderer to drop the in-flight render. Fire-and-forget — the
  /// render bails at its next module/tile boundary and surfaces as a
  /// [PzStatus.cancelled] result to the awaiting [render] call.
  void cancel() {
    final id = _inFlightRenderId;
    if (id == null) return;
    _b
        ._query(r'mutation($id: ID!) { cancel(renderId: $id) }',
            variables: {'id': id})
        .catchError((_) => null);
  }

  PzStatus _classify(Object e) {
    if (e is _BackendError) {
      switch (e.statusCode) {
        case 400:
          return PzStatus.invalidArg;
        case 410:
          return PzStatus.cancelled;
        case 500:
          return PzStatus.internal;
      }
    }
    return PzStatus.unknown;
  }
}

// ---- Backend transport ------------------------------------------------------

class _Backend {
  // Resolved lazily on first use because Android needs an async MethodChannel
  // round-trip to MainActivity to learn its port.
  Future<Uri>? _baseUrlFuture;
  final http.Client _http = http.Client();
  static const _platformChannel =
      MethodChannel('at.sciens.petzval_studio/native');

  _Backend();

  Future<Uri> _baseUrl() {
    return _baseUrlFuture ??= _discoverBaseUrl();
  }

  Future<Uri> _discoverBaseUrl() async {
    if (kIsWeb) {
      // Web build talks to whatever origin served the bundle. The same
      // Javalin process serves index.html and exposes /graphql + /upload +
      // /result/{id} on the same host.
      return Uri.base.replace(path: '/', query: '', fragment: '');
    }
    if (Platform.isAndroid) {
      // Android starts the Javalin backend in-process from MainActivity.
      // The port is exposed via a MethodChannel call which blocks until
      // the backend's bound (up to ~20s for first-ever JVM init).
      try {
        final port =
            await _platformChannel.invokeMethod<int>('getBackendPort');
        if (port == null || port <= 0) {
          throw StateError('Android getBackendPort returned: $port');
        }
        return Uri.parse('http://127.0.0.1:$port');
      } catch (e) {
        throw StateError('Android backend discovery failed: $e');
      }
    }
    // Linux desktop — port read from the launcher-set env.
    final portStr = PlatformEnv.get('PETZVAL_BACKEND_PORT');
    if (portStr == null || portStr.isEmpty) {
      throw StateError(
        'PETZVAL_BACKEND_PORT not set. Use scripts/run-linux-dev.sh or the '
        'AppImage AppRun, which start the Java sidecar and export the port.',
      );
    }
    return Uri.parse('http://127.0.0.1:$portStr');
  }

  Future<dynamic> _query(String query, {Map<String, dynamic>? variables}) async {
    final base = await _baseUrl();
    final body = jsonEncode({
      'query': query,
      if (variables != null) 'variables': variables,
    });
    final resp = await _http.post(
      base.replace(path: '/graphql'),
      headers: const {'Content-Type': 'application/json'},
      body: body,
    );
    if (resp.statusCode != 200) {
      throw _BackendError(resp.statusCode, resp.body);
    }
    final decoded = jsonDecode(resp.body) as Map<String, dynamic>;
    if (decoded['errors'] != null) {
      throw _BackendError(200, jsonEncode(decoded['errors']));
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
      throw _BackendError(resp.statusCode, resp.body);
    }
    final decoded = jsonDecode(resp.body) as Map<String, dynamic>;
    return decoded['uploadId'] as String;
  }

  /// Opens the `renderEvents` subscription over WebSocket, forwards the
  /// `done` fraction to [onProgress], and completes when the render reaches a
  /// terminal event (or the stream closes / errors). Speaks the same
  /// graphql-transport-ws message shape as the Java [GraphQLWsHandler]; no
  /// subprotocol negotiation since we control both ends (SPEC §4.2 / 11.N).
  Future<void> _awaitRenderDone(
      String renderId, void Function(double)? onProgress) async {
    final base = await _baseUrl();
    final wsUri = base.replace(
      scheme: base.scheme == 'https' ? 'wss' : 'ws',
      path: '/graphql-ws',
    );
    final channel = WebSocketChannel.connect(wsUri);
    final done = Completer<void>();
    const opId = '1';
    void finish() {
      if (!done.isCompleted) done.complete();
    }

    final sub = channel.stream.listen(
      (raw) {
        final m = jsonDecode(raw as String) as Map<String, dynamic>;
        switch (m['type']) {
          case 'connection_ack':
            channel.sink.add(jsonEncode({
              'id': opId,
              'type': 'subscribe',
              'payload': {
                'query':
                    r'subscription($id: ID!){ renderEvents(renderId: $id){ done status } }',
                'variables': {'id': renderId},
              },
            }));
            break;
          case 'next':
            final ev = (m['payload']?['data'])?['renderEvents']
                as Map<String, dynamic>?;
            if (ev != null) {
              final d = ev['done'];
              if (d is num && onProgress != null) onProgress(d.toDouble());
              final status = ev['status'] as String?;
              if (status != null && status != 'PROGRESS') finish();
            }
            break;
          case 'complete':
          case 'error':
            finish();
            break;
        }
      },
      onError: (_) => finish(),
      onDone: finish,
      cancelOnError: true,
    );

    channel.sink.add(jsonEncode({'type': 'connection_init'}));
    try {
      await done.future;
    } finally {
      await sub.cancel();
      await channel.sink.close();
    }
  }

  Future<RenderResult> _getResult(String renderId) async {
    final base = await _baseUrl();
    final resp = await _http.get(base.replace(path: '/result/$renderId'));
    if (resp.statusCode == 200) {
      final w = int.tryParse(resp.headers['x-petzval-width'] ?? '') ?? 0;
      final h = int.tryParse(resp.headers['x-petzval-height'] ?? '') ?? 0;
      return RenderResult(
        status: PzStatus.ok,
        bytes: resp.bodyBytes,
        width: w,
        height: h,
      );
    }
    if (resp.statusCode == 410) {
      return const RenderResult(
        status: PzStatus.cancelled, bytes: null, width: 0, height: 0,
      );
    }
    return RenderResult(
      status: PzStatus.internal,
      bytes: null,
      width: 0,
      height: 0,
      error: resp.body,
    );
  }
}

class _BackendError implements Exception {
  final int statusCode;
  final String body;
  _BackendError(this.statusCode, this.body);

  @override
  String toString() => 'BackendError($statusCode): $body';
}
