import 'dart:io';

import 'package:flutter/foundation.dart' show kIsWeb;
import 'package:flutter/material.dart';
import 'package:flutter/services.dart' show PlatformException;

import '../editor/editor_screen.dart';
import '../pipeline/renderer.dart';
import 'workspace_repo.dart';
import 'workspace_summary.dart';

class WorkspaceBrowser extends StatefulWidget {
  const WorkspaceBrowser({super.key});

  @override
  State<WorkspaceBrowser> createState() => _WorkspaceBrowserState();
}

class _WorkspaceBrowserState extends State<WorkspaceBrowser> {
  final WorkspaceRepo _repo = WorkspaceRepo();
  List<WorkspaceSummary>? _workspaces;
  String? _error;
  bool _picking = false;
  // ID of the workspace whose thumbnail is currently being regenerated in the
  // background after the user left its editor. Used to overlay a spinner on
  // the corresponding tile until the new thumbnail is on disk and the list
  // has been refreshed.
  String? _pendingThumbnailFor;

  @override
  void initState() {
    super.initState();
    _refresh();
  }

  Future<void> _refresh() async {
    try {
      final list = await _repo.list();
      // Evict Flutter's image cache for each thumbnail. On native builds the
      // path is a filesystem path → FileImage. On Web it's an HTTP URL the
      // browser already cache-controls; nothing to do here.
      if (!kIsWeb) {
        for (final ws in list) {
          final p = ws.thumbnailPath;
          if (p != null) {
            await FileImage(File(p)).evict();
          }
        }
      }
      if (!mounted) return;
      setState(() {
        _workspaces = list;
        _error = null;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() => _error = 'list failed: $e');
    }
  }

  Future<void> _pickAndCreate() async {
    if (_picking) return;
    setState(() => _picking = true);
    try {
      final picked = await _repo.pickJpeg();
      if (picked == null) {
        // User cancelled.
        return;
      }
      final id = await _repo.create(picked.bytes, sourceFilename: picked.sourceFilename);
      if (!mounted) return;

      // Insert a placeholder tile for the new workspace into the list NOW,
      // before pushing the editor. When the user backs out, the tile is
      // already visible — no perceptible gap between back-press and "the
      // new workspace appears". The placeholder gets replaced with the
      // canonical summary by _refresh() below.
      final placeholder = WorkspaceSummary(
        id: id,
        sourceFilename: picked.sourceFilename,
        modifiedAt: DateTime.now(),
        thumbnailPath: null,
      );
      setState(() {
        _workspaces = [placeholder, ...?_workspaces];
      });

      final result = await Navigator.of(context).push(MaterialPageRoute(
        builder: (_) => EditorScreen(workspaceId: id),
      ));

      if (!mounted) return;
      // Spinner overlay on the just-edited tile, then refresh (replaces
      // placeholder with the canonical summary; the spinner state persists).
      setState(() => _pendingThumbnailFor = id);
      await _refresh();
      if (result is Future) {
        final minDelay = Future<void>.delayed(_minPendingSpinnerDuration);
        try { await Future.wait([result.catchError((_) {}), minDelay]); } catch (_) {}
      }
      if (!mounted) return;
      setState(() => _pendingThumbnailFor = null);
      await _refresh();
    } on PlatformException catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('pick failed: ${e.code} — ${e.message ?? ""}')),
        );
      }
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('create failed: $e')),
        );
      }
    } finally {
      if (mounted) setState(() => _picking = false);
    }
  }

  Future<void> _open(WorkspaceSummary w) async {
    final result = await Navigator.of(context).push(MaterialPageRoute(
      builder: (_) => EditorScreen(workspaceId: w.id),
    ));
    if (result is Future) {
      await _showPendingSpinnerUntil(w.id, result);
    }
    if (!mounted) return;
    await _refresh();
  }

  /// Show the pending-thumbnail spinner on the given workspace's tile for at
  /// least [_minPendingSpinnerDuration], so it's always visible even when the
  /// underlying save returns near-instantly (small modules, no changes).
  Future<void> _showPendingSpinnerUntil(String id, Future<void> save) async {
    if (!mounted) return;
    setState(() => _pendingThumbnailFor = id);
    final minDelay = Future<void>.delayed(_minPendingSpinnerDuration);
    try {
      await Future.wait([save.catchError((_) {}), minDelay]);
    } catch (_) {}
    if (!mounted) return;
    setState(() => _pendingThumbnailFor = null);
  }

  static const _minPendingSpinnerDuration = Duration(milliseconds: 1200);

  Future<void> _confirmDelete(WorkspaceSummary w) async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('Delete workspace?'),
        content: Text(w.sourceFilename),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(false),
            child: const Text('Cancel'),
          ),
          FilledButton(
            onPressed: () => Navigator.of(ctx).pop(true),
            child: const Text('Delete'),
          ),
        ],
      ),
    );
    if (ok != true) return;
    try {
      await _repo.delete(w.id);
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text('delete failed: $e')),
      );
    }
    await _refresh();
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('Petzval Studio')),
      body: SafeArea(
        child: Column(
          children: [
            Expanded(child: _buildBody()),
            const _RendererFooter(),
          ],
        ),
      ),
      floatingActionButton: FloatingActionButton.extended(
        onPressed: _picking ? null : _pickAndCreate,
        icon: const Icon(Icons.add_photo_alternate),
        label: const Text('Open image'),
      ),
    );
  }

  Widget _buildBody() {
    if (_error != null) {
      return Center(
        child: Padding(
          padding: const EdgeInsets.all(24),
          child: Text(_error!),
        ),
      );
    }
    final workspaces = _workspaces;
    if (workspaces == null) {
      return const Center(child: CircularProgressIndicator());
    }
    if (workspaces.isEmpty) {
      return Center(
        child: Padding(
          padding: const EdgeInsets.all(32),
          child: Column(
            mainAxisAlignment: MainAxisAlignment.center,
            children: [
              Text('No workspaces yet.',
                  style: Theme.of(context).textTheme.titleMedium),
              const SizedBox(height: 8),
              Text(
                'Tap "Open image" to pick a JPEG from device storage.',
                style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                      color: Theme.of(context).colorScheme.onSurfaceVariant,
                    ),
                textAlign: TextAlign.center,
              ),
            ],
          ),
        ),
      );
    }
    return RefreshIndicator(
      onRefresh: _refresh,
      child: ListView.separated(
        itemCount: workspaces.length,
        separatorBuilder: (_, __) => const Divider(height: 1),
        itemBuilder: (_, i) => _row(workspaces[i]),
      ),
    );
  }

  Widget _row(WorkspaceSummary w) {
    final thumb = w.thumbnailPath;
    final isPending = w.id == _pendingThumbnailFor;
    Widget thumbnailWidget;
    if (thumb == null) {
      thumbnailWidget = _placeholderThumb();
    } else if (kIsWeb) {
      // On Web the path is an HTTP URL. Bust the cache with the modified
      // timestamp so a re-saved thumbnail actually re-fetches.
      final url = '$thumb?t=${w.modifiedAt.millisecondsSinceEpoch}';
      thumbnailWidget = Image.network(
        url,
        fit: BoxFit.cover,
        gaplessPlayback: true,
        errorBuilder: (ctx, err, _) {
          // Surfaces the underlying error in a tooltip on hover so a
          // misconstructed URL or fetch failure is debuggable.
          return Tooltip(
            message: '$url\n\n$err',
            child: _placeholderThumb(),
          );
        },
      );
    } else if (File(thumb).existsSync()) {
      thumbnailWidget = Image.file(
        File(thumb), fit: BoxFit.cover, gaplessPlayback: true);
    } else {
      thumbnailWidget = _placeholderThumb();
    }
    return ListTile(
      leading: SizedBox(
        width: 56,
        height: 56,
        child: Stack(
          children: [
            Positioned.fill(child: thumbnailWidget),
            if (isPending)
              Positioned.fill(
                child: Container(
                  color: Colors.black.withValues(alpha: 0.7),
                  padding: const EdgeInsets.all(8),
                  child: const CircularProgressIndicator(
                    strokeWidth: 3,
                    valueColor: AlwaysStoppedAnimation<Color>(Colors.white),
                  ),
                ),
              ),
          ],
        ),
      ),
      title: Text(w.sourceFilename),
      subtitle: Text(_formatTimestamp(w.modifiedAt)),
      trailing: IconButton(
        tooltip: 'Delete workspace',
        icon: const Icon(Icons.delete_outline),
        onPressed: () => _confirmDelete(w),
      ),
      onTap: () => _open(w),
      // Long-press shortcut for touch users; the trailing button covers mouse.
      onLongPress: () => _confirmDelete(w),
    );
  }

  Widget _placeholderThumb() => Container(
        color: Theme.of(context).colorScheme.surfaceContainerHighest,
        child: const Icon(Icons.image_outlined),
      );

  static String _formatTimestamp(DateTime t) {
    final local = t.toLocal();
    final y = local.year.toString().padLeft(4, '0');
    final mo = local.month.toString().padLeft(2, '0');
    final d = local.day.toString().padLeft(2, '0');
    final h = local.hour.toString().padLeft(2, '0');
    final mi = local.minute.toString().padLeft(2, '0');
    return '$y-$mo-$d $h:$mi';
  }
}

/// Phase 0 sanity stripe: probes the backend for its version and shows it
/// (or the load error if the backend isn't reachable). Comes out when
/// there's something real to render.
class _RendererFooter extends StatefulWidget {
  const _RendererFooter();

  @override
  State<_RendererFooter> createState() => _RendererFooterState();
}

class _RendererFooterState extends State<_RendererFooter> {
  String? _version;
  Object? _error;

  @override
  void initState() {
    super.initState();
    _probe();
  }

  Future<void> _probe() async {
    final v = await Renderer.fetchVersion();
    if (!mounted) return;
    setState(() {
      _version = v;
      _error = Renderer.loadError;
    });
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final text = _version ??
        (_error != null
            ? 'renderer unreachable: $_error'
            : 'connecting to renderer…');
    final color = _version != null
        ? theme.colorScheme.onSurfaceVariant
        : (_error != null
            ? theme.colorScheme.error
            : theme.colorScheme.onSurfaceVariant);
    return Container(
      width: double.infinity,
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 6),
      color: theme.colorScheme.surfaceContainerHighest,
      child: Text(
        text,
        style: theme.textTheme.bodySmall?.copyWith(color: color),
        textAlign: TextAlign.center,
      ),
    );
  }
}
