import 'dart:async';
import 'dart:io';
import 'dart:typed_data';

import 'package:flutter/foundation.dart' show kIsWeb;
import 'package:flutter/material.dart';
import 'package:flutter/services.dart' show PlatformException;

import '../pipeline/renderer.dart';
import '../pipeline/types.dart';
import '../workspace/recipe.dart';
import '../workspace/workspace_repo.dart';
import 'full_res_viewer.dart';

class EditorScreen extends StatefulWidget {
  final String workspaceId;
  const EditorScreen({super.key, required this.workspaceId});

  @override
  State<EditorScreen> createState() => _EditorScreenState();
}

class _EditorScreenState extends State<EditorScreen> with WidgetsBindingObserver {
  static const _autosaveDelay = Duration(milliseconds: 500);
  static const _previewLongEdge = 2048;
  static const _bwModuleId = 'bw';
  static const _sharpenModuleId = 'sharpen';
  static const _deblurModuleId = 'deblur';
  static const _caModuleId = 'ca';

  final Renderer _renderer = Renderer.create();
  final WorkspaceRepo _repo = WorkspaceRepo();

  Recipe? _recipe;
  Uint8List? _previewBytes;
  String? _error;
  bool _rendering = false;
  bool _exporting = false;
  int _completedRenders = 0;
  int _renderSeq = 0;
  Timer? _autosaveTimer;
  // In-flight thumbnail save started by _onWillPop; popped back to the browser
  // so it can await completion before refreshing the workspace tile.
  Future<void>? _pendingThumbnailSave;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _open();
  }

  @override
  void dispose() {
    _autosaveTimer?.cancel();
    _renderer.dispose();
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.paused || state == AppLifecycleState.inactive) {
      _persistImmediately(includeThumbnail: true);
    }
  }

  Future<void> _open() async {
    try {
      final recipeJson = await _repo.open(widget.workspaceId);
      var recipe = Recipe.decode(recipeJson);
      // Migrate the active-flag semantics for workspaces created under the
      // old defaults: SPEC §5.2 keeps modules in the pipeline and lets
      // their internal params control behaviour, so all four v1 modules
      // should be recipe-active. Old recipes had CA/Deblur/Sharpen as
      // active=false which caused Sharpen's Strength slider to do nothing.
      recipe = recipe.withModules(recipe.modules.map((m) {
        if (!m.active && (m.id == 'ca' || m.id == 'deblur' || m.id == 'sharpen')) {
          return m.copyWith(active: true);
        }
        return m;
      }).toList(growable: false));
      // All platforms (Linux, Web, Android Phase 9) explicitly push the
      // source into the renderer here. The Android `openWorkspace`
      // MethodChannel handler from the pre-Phase-9 design no longer exists.
      final bytes = await _repo.readSource(widget.workspaceId);
      final status = await _renderer.loadSource(bytes);
      if (status != PzStatus.ok) {
        throw StateError('loadSource failed: $status');
      }
      if (!mounted) return;
      setState(() => _recipe = recipe);
      await _render();
    } catch (e) {
      if (!mounted) return;
      setState(() => _error = 'open failed: $e');
    }
  }

  Map<String, dynamic> _renderRequest(Recipe recipe, {required bool fullRes}) {
    return {
      'targetLongEdge': _previewLongEdge,
      'fullRes': fullRes,
      'modules': recipe.modules.map((m) => m.toJson()).toList(),
    };
  }

  Future<void> _render() async {
    final recipe = _recipe;
    if (recipe == null) return;
    final mySeq = ++_renderSeq;
    setState(() => _rendering = true);
    try {
      final result = await _renderer.render(_renderRequest(recipe, fullRes: false));
      if (!mounted) return;
      // Drop stale results — a newer render fired while this one was in flight.
      if (mySeq != _renderSeq) return;
      if (result.ok && result.bytes != null) {
        setState(() {
          _previewBytes = result.bytes;
          _completedRenders++;
        });
      } else if (result.status != PzStatus.cancelled) {
        setState(() => _error = 'render failed: ${result.status}'
            '${result.error != null ? " — ${result.error}" : ""}');
      }
    } catch (e) {
      if (!mounted) return;
      setState(() => _error = 'render failed: $e');
    } finally {
      if (mounted && mySeq == _renderSeq) {
        setState(() => _rendering = false);
      }
    }
  }

  ModuleConfig? _module(String id) {
    final recipe = _recipe;
    if (recipe == null) return null;
    for (final m in recipe.modules) {
      if (m.id == id) return m;
    }
    return null;
  }

  void _setModuleParam(String moduleId, String key, Object value) {
    final recipe = _recipe;
    if (recipe == null) return;
    final newModules = recipe.modules.map((m) {
      if (m.id != moduleId) return m;
      return m.copyWith(params: {...m.params, key: value});
    }).toList(growable: false);
    setState(() => _recipe = recipe.withModules(newModules));
    _render();
    _scheduleAutosave();
  }

  void _scheduleAutosave() {
    _autosaveTimer?.cancel();
    _autosaveTimer = Timer(_autosaveDelay, _persistImmediately);
  }

  Future<void> _persistImmediately({bool includeThumbnail = false}) async {
    _autosaveTimer?.cancel();
    final recipe = _recipe;
    if (recipe == null) return;
    final encoded = recipe.encode();
    try {
      await _repo.saveRecipe(widget.workspaceId, encoded);
      if (includeThumbnail) {
        await _repo.saveThumbnail(widget.workspaceId, encoded);
      }
    } on PlatformException catch (e) {
      // Cancellation by a subsequent render isn't a user-facing failure —
      // it just means a newer task superseded this one.
      if (e.code == 'THUMB_CANCELLED' || e.code == 'RENDER_CANCELLED') return;
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('autosave failed: ${e.code}')),
        );
      }
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('autosave failed: $e')),
        );
      }
    }
  }

  /// Persist on the back-press path. Recipe is awaited (small, fast, mustn't
  /// be lost); thumbnail is started here but not awaited, and its Future is
  /// stashed in [_pendingThumbnailSave] for the workspace browser to await
  /// before it refreshes the tile.
  Future<void> _onWillPop() async {
    _autosaveTimer?.cancel();
    final recipe = _recipe;
    if (recipe == null) return;
    final encoded = recipe.encode();

    try {
      await _repo.saveRecipe(widget.workspaceId, encoded);
    } on PlatformException catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('save failed: ${e.code}')),
        );
      }
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('save failed: $e')),
        );
      }
    }

    // Thumbnail render runs on RenderExecutor (couple of seconds with the
    // full module stack). Swallow cancellation errors so the future never
    // throws — the browser uses it only as a "save complete" signal.
    _pendingThumbnailSave =
        _repo.saveThumbnail(widget.workspaceId, encoded).catchError((_) {});
  }

  Future<String?> _renderToExportJpeg() async {
    final recipe = _recipe;
    if (recipe == null) return null;
    await _persistImmediately();
    return _repo.exportWorkspace(widget.workspaceId, recipe.encode());
  }

  Future<void> _saveToPictures() async {
    final recipe = _recipe;
    if (recipe == null || _exporting) return;
    setState(() => _exporting = true);
    try {
      final path = await _renderToExportJpeg();
      if (path == null) return;
      final publishedUri = await _repo.publishToPictures(
        path: path,
        displayName: recipe.sourceFilename,
      );
      if (!mounted) return;
      if (kIsWeb) {
        // Browser-download was already triggered by WebWorkspaceImpl.
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(content: Text('Downloading export.jpg…')),
        );
      } else if (Platform.isLinux) {
        // exportWorkspace already wrote the Pictures copy and
        // publishToPictures returned its path. Offer a "Reveal" action that
        // opens the Pictures folder in the file manager (per SPEC §7.2).
        ScaffoldMessenger.of(context).showSnackBar(SnackBar(
          content: Text(publishedUri != null
              ? 'Saved to $publishedUri'
              : 'Saved to Pictures/PetzvalStudio'),
          action: SnackBarAction(
            label: 'Reveal',
            onPressed: _repo.revealExportInFileManager,
          ),
        ));
      } else {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text(publishedUri != null
              ? 'Saved to Pictures/PetzvalStudio'
              : 'Saved (Pictures publish unsupported on this Android)')),
        );
      }
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text('save failed: $e')),
      );
    } finally {
      if (mounted) setState(() => _exporting = false);
    }
  }

  Future<void> _share() async {
    if (_recipe == null || _exporting) return;
    setState(() => _exporting = true);
    try {
      final path = await _renderToExportJpeg();
      if (path == null) return;
      await _repo.shareExport(path);
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text('share failed: $e')),
      );
    } finally {
      if (mounted) setState(() => _exporting = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return PopScope(
      canPop: false,
      onPopInvokedWithResult: (didPop, _) async {
        if (didPop) return;
        await _onWillPop();
        if (mounted) Navigator.of(context).pop(_pendingThumbnailSave);
      },
      child: Scaffold(
        appBar: AppBar(
          title: const Text('Editor'),
          actions: [
            IconButton(
              tooltip: kIsWeb ? 'Download' : 'Save to Pictures',
              icon: Icon(kIsWeb ? Icons.download : Icons.add_to_photos),
              onPressed: _recipe == null || _exporting ? null : _saveToPictures,
            ),
            // Share button only on Android — Linux + Web don't have an
            // equivalent UX.
            if (!kIsWeb && Platform.isAndroid)
              IconButton(
                tooltip: 'Share',
                icon: const Icon(Icons.ios_share),
                onPressed: _recipe == null || _exporting ? null : _share,
              ),
            if (_exporting || _rendering)
              const Padding(
                padding: EdgeInsets.symmetric(horizontal: 16),
                child: Center(
                  child: SizedBox(
                    width: 16,
                    height: 16,
                    child: CircularProgressIndicator(strokeWidth: 2),
                  ),
                ),
              ),
          ],
        ),
        body: Column(
          children: [
            Expanded(child: _buildPreview(theme)),
            _buildControls(theme),
          ],
        ),
      ),
    );
  }

  Widget _buildPreview(ThemeData theme) {
    if (_error != null) {
      return Center(
        child: Padding(
          padding: const EdgeInsets.all(24),
          child: Text(
            _error!,
            style: theme.textTheme.bodyMedium?.copyWith(color: theme.colorScheme.error),
            textAlign: TextAlign.center,
          ),
        ),
      );
    }
    if (_previewBytes == null) {
      return const Center(child: CircularProgressIndicator());
    }
    final image = Image.memory(
      _previewBytes!,
      fit: BoxFit.contain,
      gaplessPlayback: true,
    );
    return Container(
      color: Colors.black,
      child: GestureDetector(
        onDoubleTap: _openFullResViewer,
        child: InteractiveViewer(
          minScale: 1.0,
          maxScale: 4.0,
          boundaryMargin: const EdgeInsets.all(double.infinity),
          child: Center(child: image),
        ),
      ),
    );
  }

  void _openFullResViewer() {
    final recipe = _recipe;
    if (recipe == null) return;
    Navigator.of(context).push(MaterialPageRoute(
      builder: (_) => FullResViewer(state: recipe.toPipelineState()),
    ));
  }

  Widget _buildControls(ThemeData theme) {
    return Container(
      constraints: const BoxConstraints(maxHeight: 280),
      decoration: BoxDecoration(
        color: theme.colorScheme.surfaceContainer,
        border: Border(top: BorderSide(color: theme.dividerColor)),
      ),
      child: SingleChildScrollView(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            _buildCaSection(theme),
            const SizedBox(height: 12),
            _buildDeblurSection(theme),
            const SizedBox(height: 12),
            _buildSharpenSection(theme),
            const SizedBox(height: 12),
            _buildBwSection(theme),
            const SizedBox(height: 4),
            Align(
              alignment: Alignment.centerRight,
              child: Text('renders: $_completedRenders',
                  style: theme.textTheme.labelSmall?.copyWith(
                    color: theme.colorScheme.onSurfaceVariant,
                  )),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildCaSection(ThemeData theme) {
    final ca = _module(_caModuleId);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text('Chromatic aberration', style: theme.textTheme.labelLarge),
        if (ca == null)
          Padding(
            padding: const EdgeInsets.symmetric(vertical: 8),
            child: Text(
              'No CA module in this recipe.',
              style: theme.textTheme.bodySmall?.copyWith(
                color: theme.colorScheme.onSurfaceVariant,
              ),
            ),
          )
        else
          _buildCaControls(theme, ca),
      ],
    );
  }

  Widget _buildCaControls(ThemeData theme, ModuleConfig ca) {
    final enabled = (ca.params['enabled'] as bool?) ?? false;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            Checkbox(
              value: enabled,
              onChanged: (v) => _setModuleParam(
                _caModuleId, 'enabled', v ?? false),
            ),
            Text('Enable radial R/B rescale',
                style: theme.textTheme.bodyMedium),
          ],
        ),
        if (enabled) ...[
          _paramSlider(
            theme,
            label: 'Red scale',
            value: (ca.params['redScale'] as num?)?.toDouble() ?? 0,
            min: -50,
            max: 50,
            onChanged: (v) => _setModuleParam(_caModuleId, 'redScale', v),
          ),
          _paramSlider(
            theme,
            label: 'Blue scale',
            value: (ca.params['blueScale'] as num?)?.toDouble() ?? 0,
            min: -50,
            max: 50,
            onChanged: (v) => _setModuleParam(_caModuleId, 'blueScale', v),
          ),
        ],
      ],
    );
  }

  Widget _buildDeblurSection(ThemeData theme) {
    final deblur = _module(_deblurModuleId);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text('Deblur (Richardson-Lucy)', style: theme.textTheme.labelLarge),
        if (deblur == null)
          Padding(
            padding: const EdgeInsets.symmetric(vertical: 8),
            child: Text(
              'No deblur module in this recipe.',
              style: theme.textTheme.bodySmall?.copyWith(
                color: theme.colorScheme.onSurfaceVariant,
              ),
            ),
          )
        else
          _buildDeblurControls(theme, deblur),
      ],
    );
  }

  Widget _buildDeblurControls(ThemeData theme, ModuleConfig deblur) {
    final enabled = (deblur.params['enabled'] as bool?) ?? false;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            Checkbox(
              value: enabled,
              onChanged: (v) => _setModuleParam(
                _deblurModuleId, 'enabled', v ?? false),
            ),
            Text('Enable radial Gaussian deconvolution',
                style: theme.textTheme.bodyMedium),
          ],
        ),
        if (enabled) ...[
          _paramSlider(
            theme,
            label: 'σ centre',
            value: (deblur.params['sigmaCenter'] as num?)?.toDouble() ?? 0,
            min: 0,
            max: 5,
            onChanged: (v) => _setModuleParam(_deblurModuleId, 'sigmaCenter', v),
          ),
          _paramSlider(
            theme,
            label: 'σ corner',
            value: (deblur.params['sigmaCorner'] as num?)?.toDouble() ?? 0,
            min: 0,
            max: 10,
            onChanged: (v) => _setModuleParam(_deblurModuleId, 'sigmaCorner', v),
          ),
          _paramSlider(
            theme,
            label: 'Falloff',
            value: (deblur.params['falloff'] as num?)?.toDouble() ?? 2.0,
            min: 0.5,
            max: 4,
            onChanged: (v) => _setModuleParam(_deblurModuleId, 'falloff', v),
          ),
        ],
      ],
    );
  }

  Widget _buildSharpenSection(ThemeData theme) {
    final sharpen = _module(_sharpenModuleId);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text('Sharpen (LapSRN ×2)', style: theme.textTheme.labelLarge),
        if (sharpen == null)
          Padding(
            padding: const EdgeInsets.symmetric(vertical: 8),
            child: Text(
              'No sharpen module in this recipe.',
              style: theme.textTheme.bodySmall?.copyWith(
                color: theme.colorScheme.onSurfaceVariant,
              ),
            ),
          )
        else ...[
          _paramSlider(
            theme,
            label: 'Strength',
            value: (sharpen.params['strength'] as num?)?.toDouble() ?? 0,
            min: 0,
            max: 200,
            onChanged: (v) => _setModuleParam(_sharpenModuleId, 'strength', v),
          ),
          _buildMarginControls(theme, sharpen),
        ],
      ],
    );
  }

  Widget _buildMarginControls(ThemeData theme, ModuleConfig sharpen) {
    final marginEnabled = (sharpen.params['marginEnabled'] as bool?) ?? false;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            Checkbox(
              value: marginEnabled,
              onChanged: (v) => _setModuleParam(
                _sharpenModuleId, 'marginEnabled', v ?? false),
            ),
            Text('Margin (extra strength toward corners)',
                style: theme.textTheme.bodyMedium),
          ],
        ),
        if (marginEnabled) ...[
          _paramSlider(
            theme,
            label: 'Margin peak',
            value: (sharpen.params['marginPeak'] as num?)?.toDouble() ?? 0,
            min: 0,
            max: 200,
            onChanged: (v) => _setModuleParam(_sharpenModuleId, 'marginPeak', v),
          ),
          _paramSlider(
            theme,
            label: 'Falloff',
            value: (sharpen.params['marginFalloff'] as num?)?.toDouble() ?? 2.0,
            min: 0.5,
            max: 4,
            onChanged: (v) => _setModuleParam(_sharpenModuleId, 'marginFalloff', v),
          ),
        ],
      ],
    );
  }

  Widget _buildBwSection(ThemeData theme) {
    final bw = _module(_bwModuleId);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text('B&W', style: theme.textTheme.labelLarge),
        if (bw == null)
          Padding(
            padding: const EdgeInsets.symmetric(vertical: 8),
            child: Text(
              'No B&W module in this recipe.',
              style: theme.textTheme.bodySmall?.copyWith(
                color: theme.colorScheme.onSurfaceVariant,
              ),
            ),
          )
        else ...[
          _paramSlider(
            theme,
            label: 'Brightness',
            value: (bw.params['brightness'] as num?)?.toDouble() ?? 0,
            min: -100,
            max: 100,
            onChanged: (v) => _setModuleParam(_bwModuleId, 'brightness', v),
          ),
          _paramSlider(
            theme,
            label: 'Contrast',
            value: (bw.params['contrast'] as num?)?.toDouble() ?? 0,
            min: -100,
            max: 100,
            onChanged: (v) => _setModuleParam(_bwModuleId, 'contrast', v),
          ),
        ],
      ],
    );
  }

  Widget _paramSlider(
    ThemeData theme, {
    required String label,
    required double value,
    required double min,
    required double max,
    required ValueChanged<double> onChanged,
  }) {
    return Row(
      children: [
        SizedBox(
          width: 88,
          child: Text(label, style: theme.textTheme.bodyMedium),
        ),
        Expanded(
          child: Slider(
            value: value,
            min: min,
            max: max,
            label: value.toStringAsFixed(0),
            onChanged: onChanged,
          ),
        ),
        SizedBox(
          width: 40,
          child: Text(
            value.toStringAsFixed(0),
            textAlign: TextAlign.right,
            style: theme.textTheme.bodyMedium,
          ),
        ),
      ],
    );
  }

}
