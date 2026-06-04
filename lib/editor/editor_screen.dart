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
  // Phase 11.J: the slug was `ca` in v1/v2 (classical CA correction stub).
  // After the FilterModule repurpose it's `filter` (spectral channel
  // selector / virtual green filter). Recipe migration handles the rename.
  static const _filterModuleId = 'filter';
  // §8.5 — wet-plate colour→mono look module (replaces B&W by convention).
  static const _collodionModuleId = 'collodion';

  final Renderer _renderer = Renderer.create();
  final WorkspaceRepo _repo = WorkspaceRepo();

  Recipe? _recipe;
  Uint8List? _previewBytes;
  String? _error;
  bool _rendering = false;
  bool _exporting = false;
  /// Live render completion fraction [0,1] from the renderEvents subscription
  /// (Phase 11.N); null when not rendering or before the first progress event.
  double? _renderProgress;
  int _completedRenders = 0;
  int _renderSeq = 0;
  Timer? _autosaveTimer;
  // Per-instance snapshot of a Sharpen instance's DeepInv params at its last
  // Apply press, keyed by the module's `instanceId` (Phase 11.M — there can be
  // several Sharpen instances, each Apply-gated independently). The Apply
  // button for an instance is enabled iff its current deepinv sub-state differs
  // from this snapshot; absence (no entry) means "never applied" → enabled.
  final Map<String, Map<String, dynamic>> _deepInvApplied = {};
  // Same, for each instance's Upscayl sub-state.
  final Map<String, Map<String, dynamic>> _upscaylApplied = {};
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
      // SPEC §6.2.1: the per-module power switch (`active`) is now the single
      // enable axis, so the recipe's saved `active` flags are honoured as-is —
      // the old open-time "force every module active" fix-up is gone (it would
      // make the switch unable to turn anything off).
      final recipe = Recipe.decode(recipeJson);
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
    // Shared expansion (sharpen algorithm picker → per-algorithm backend rows,
    // deblur enable-gate forcing) so preview / full-res / export all agree.
    return {
      'targetLongEdge': _previewLongEdge,
      'fullRes': fullRes,
      'modules': expandModulesForBackend(recipe.modules),
    };
  }

  Future<void> _render() async {
    final recipe = _recipe;
    if (recipe == null) return;
    final mySeq = ++_renderSeq;
    setState(() {
      _rendering = true;
      _renderProgress = null;
    });
    try {
      final result = await _renderer.render(
        _renderRequest(recipe, fullRes: false),
        onProgress: (f) {
          if (mounted && mySeq == _renderSeq) {
            setState(() => _renderProgress = f);
          }
        },
      );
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
        setState(() {
          _rendering = false;
          _renderProgress = null;
        });
      }
    }
  }

  // ---- Module-list mutations (Phase 11.M — keyed by instanceId) ----

  ModuleConfig? _instance(String instanceId) {
    final recipe = _recipe;
    if (recipe == null) return null;
    for (final m in recipe.modules) {
      if (m.instanceId == instanceId) return m;
    }
    return null;
  }

  void _setModuleParam(String instanceId, String key, Object value) {
    final recipe = _recipe;
    if (recipe == null) return;
    final newModules = recipe.modules
        .map((m) => m.instanceId == instanceId
            ? m.copyWith(params: {...m.params, key: value})
            : m)
        .toList(growable: false);
    setState(() => _recipe = recipe.withModules(newModules));
    _render();
    _scheduleAutosave();
  }

  /// §6.2.1: flips an instance's power switch. Re-renders so the preview
  /// reflects the change — except when powering *on* a heavy-tier Sharpen
  /// algorithm (DeepInv/Upscayl), which stays Apply-gated. Powering such a
  /// module *off* still re-renders (cheap: the renderer just skips it).
  void _setModuleActive(String instanceId, bool active) {
    final recipe = _recipe;
    if (recipe == null) return;
    final newModules = recipe.modules
        .map((m) => m.instanceId == instanceId ? m.copyWith(active: active) : m)
        .toList(growable: false);
    setState(() => _recipe = recipe.withModules(newModules));
    _scheduleAutosave();

    final m = newModules.firstWhere((x) => x.instanceId == instanceId);
    var skipRender = false;
    if (active && m.id == _sharpenModuleId) {
      final algo = _sharpenAlgorithm(m);
      skipRender = algo == 'deepinv' || algo == 'upscayl';
    }
    if (!skipRender) _render();
  }

  /// §6.2.2: appends a new module of [typeId] to the bottom of the stack,
  /// powered off with default params. No render — an off module is a no-op.
  void _addModule(String typeId) {
    final recipe = _recipe;
    if (recipe == null) return;
    final added = ModuleConfig(
      id: typeId,
      instanceId: newInstanceId(typeId),
      active: false,
      params: const {},
    );
    setState(() =>
        _recipe = recipe.withModules([...recipe.modules, added]));
    _scheduleAutosave();
  }

  void _removeModule(String instanceId) {
    final recipe = _recipe;
    if (recipe == null) return;
    final newModules = recipe.modules
        .where((m) => m.instanceId != instanceId)
        .toList(growable: false);
    setState(() {
      _recipe = recipe.withModules(newModules);
      _deepInvApplied.remove(instanceId);
      _upscaylApplied.remove(instanceId);
    });
    _render();
    _scheduleAutosave();
  }

  /// Moves an instance up (delta −1) or down (delta +1) in the pipeline.
  void _moveModule(String instanceId, int delta) {
    final recipe = _recipe;
    if (recipe == null) return;
    final list = List<ModuleConfig>.from(recipe.modules);
    final i = list.indexWhere((m) => m.instanceId == instanceId);
    final j = i + delta;
    if (i < 0 || j < 0 || j >= list.length) return;
    final tmp = list[i];
    list[i] = list[j];
    list[j] = tmp;
    setState(() => _recipe = recipe.withModules(list));
    _render();
    _scheduleAutosave();
  }

  // ---- Sharpen v2 helpers (algorithm picker + per-algorithm sub-state) ----

  /// Whether DeepInv is offered as an algorithm option. Linux + Web only —
  /// per SPEC §9.2 / §8.2.B the Python sidecar + PyTorch CPU stack is
  /// excluded from Android. Upscayl has the same availability matrix
  /// (Linux + Web only) because the ncnn-Vulkan native lib is
  /// Linux-x86_64-only in v1.
  bool get _deepInvAvailable {
    if (kIsWeb) return true;
    return Platform.isLinux;
  }

  bool get _upscaylAvailable => _deepInvAvailable;

  /// Returns the empty-state defaults for a given algorithm sub-state.
  /// Used when the recipe's algorithms map is missing an entry.
  Map<String, dynamic> _defaultsFor(String algo) {
    if (algo == 'usm') return Map.from(kUsmDefaults);
    if (algo == 'deepinv') return Map.from(kDeepInvDefaults);
    if (algo == 'upscayl') return Map.from(kUpscaylDefaults);
    return const {};
  }

  String _sharpenAlgorithm(ModuleConfig sharpen) {
    final stored = sharpen.params['algorithm'] as String?;
    if (stored == 'usm' || stored == 'lapsrn'
        || stored == 'deepinv' || stored == 'upscayl') {
      return stored!;
    }
    // §8.2.D: Unsharp Mask is the new-workspace default (light tier — always
    // available, including Android).
    return 'usm';
  }

  Map<String, dynamic> _sharpenAlgoParams(ModuleConfig sharpen, String algo) {
    final algorithms =
        sharpen.params['algorithms'] as Map<String, dynamic>? ?? const {};
    return Map<String, dynamic>.from(
        algorithms[algo] as Map? ?? _defaultsFor(algo));
  }

  void _setSharpenAlgorithm(String instanceId, String algo) {
    final recipe = _recipe;
    final sharpen = _instance(instanceId);
    if (sharpen == null || recipe == null) return;
    final params = Map<String, dynamic>.from(sharpen.params);
    params['algorithm'] = algo;
    final newModules = recipe.modules.map((m) =>
        m.instanceId == instanceId ? m.copyWith(params: params) : m)
        .toList(growable: false);
    setState(() {
      _recipe = recipe.withModules(newModules);
      // Switching to a gated algorithm clears this instance's last-applied
      // snapshot so the first press of Apply triggers the un-cached first
      // render (Phase 11.G's cache then populates from there).
      if (algo == 'deepinv') _deepInvApplied.remove(instanceId);
      if (algo == 'upscayl') _upscaylApplied.remove(instanceId);
    });
    _scheduleAutosave();
    if (algo == 'usm' || algo == 'lapsrn') {
      // USM + LapSRN are light-tier and render immediately; DeepInv/Upscayl
      // wait for Apply.
      _render();
    }
  }

  void _setSharpenAlgorithmParam(
      String instanceId, String algo, String key, Object value) {
    final recipe = _recipe;
    final sharpen = _instance(instanceId);
    if (sharpen == null || recipe == null) return;
    final params = Map<String, dynamic>.from(sharpen.params);
    final algorithms = Map<String, dynamic>.from(
        params['algorithms'] as Map? ?? const {});
    final inner = Map<String, dynamic>.from(
        algorithms[algo] as Map? ?? _defaultsFor(algo));
    inner[key] = value;
    algorithms[algo] = inner;
    params['algorithms'] = algorithms;
    final newModules = recipe.modules.map((m) =>
        m.instanceId == instanceId ? m.copyWith(params: params) : m)
        .toList(growable: false);
    setState(() => _recipe = recipe.withModules(newModules));
    _scheduleAutosave();
    if (algo == 'usm' || algo == 'lapsrn') {
      _render();
    }
    // For DeepInv and Upscayl we deliberately don't re-render — the Apply
    // button is the user's explicit "I want to run this expensive op"
    // gesture.
  }

  bool _mapsEqual(Map<String, dynamic> a, Map<String, dynamic> b) {
    if (a.length != b.length) return false;
    for (final k in a.keys) {
      if (!b.containsKey(k)) return false;
      if (a[k] != b[k]) return false;
    }
    return true;
  }

  bool _deepInvHasUnapplied(String instanceId, Map<String, dynamic> current) {
    final last = _deepInvApplied[instanceId];
    if (last == null) return true;
    return !_mapsEqual(current, last);
  }

  bool _upscaylHasUnapplied(String instanceId, Map<String, dynamic> current) {
    final last = _upscaylApplied[instanceId];
    if (last == null) return true;
    return !_mapsEqual(current, last);
  }

  Future<void> _applyDeepInv(String instanceId) async {
    final sharpen = _instance(instanceId);
    if (sharpen == null) return;
    final current = _sharpenAlgoParams(sharpen, 'deepinv');
    setState(() =>
        _deepInvApplied[instanceId] = Map<String, dynamic>.from(current));
    await _render();
  }

  Future<void> _applyUpscayl(String instanceId) async {
    final sharpen = _instance(instanceId);
    if (sharpen == null) return;
    final current = _sharpenAlgoParams(sharpen, 'upscayl');
    setState(() =>
        _upscaylApplied[instanceId] = Map<String, dynamic>.from(current));
    await _render();
  }

  void _cancelRender() {
    _renderer.cancel();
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
              Padding(
                padding: const EdgeInsets.symmetric(horizontal: 12),
                child: Center(
                  child: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      SizedBox(
                        width: 16,
                        height: 16,
                        child: CircularProgressIndicator(
                          strokeWidth: 2,
                          // Determinate (with %) once we have a fraction from
                          // the renderEvents subscription; indeterminate for
                          // light renders / export.
                          value: _rendering ? _renderProgress : null,
                        ),
                      ),
                      if (_rendering && _renderProgress != null)
                        Padding(
                          padding: const EdgeInsets.only(left: 6),
                          child: Text('${(_renderProgress! * 100).round()}%',
                              style: const TextStyle(fontSize: 12)),
                        ),
                    ],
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
    final modules = _recipe?.modules ?? const <ModuleConfig>[];
    return Container(
      constraints: const BoxConstraints(maxHeight: 320),
      decoration: BoxDecoration(
        color: theme.colorScheme.surfaceContainer,
        border: Border(top: BorderSide(color: theme.dividerColor)),
      ),
      child: SingleChildScrollView(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            for (var i = 0; i < modules.length; i++) ...[
              _buildModuleRow(theme, modules[i], i, modules.length),
              const Divider(height: 20),
            ],
            if (modules.isEmpty)
              Padding(
                padding: const EdgeInsets.only(bottom: 8),
                child: Text('No modules yet — add one to start.',
                    style: theme.textTheme.bodySmall?.copyWith(
                      color: theme.colorScheme.onSurfaceVariant,
                    )),
              ),
            _buildAddModuleButton(theme),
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

  /// §6.2.2 — the "Add module" catalog. Any type, any number of times.
  Widget _buildAddModuleButton(ThemeData theme) {
    return Align(
      alignment: Alignment.centerLeft,
      child: PopupMenuButton<String>(
        tooltip: 'Add module',
        onSelected: _addModule,
        itemBuilder: (_) => [
          for (final t in kModuleCatalog)
            PopupMenuItem<String>(value: t, child: Text(_typeName(t))),
        ],
        child: Container(
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
          decoration: BoxDecoration(
            border: Border.all(color: theme.colorScheme.outline),
            borderRadius: BorderRadius.circular(20),
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              const Icon(Icons.add, size: 18),
              const SizedBox(width: 6),
              Text('Add module', style: theme.textTheme.labelLarge),
            ],
          ),
        ),
      ),
    );
  }

  /// Short, header-friendly type name.
  String _typeName(String typeId) {
    switch (typeId) {
      case _filterModuleId:
        return 'Filter';
      case _deblurModuleId:
        return 'Deblur';
      case _sharpenModuleId:
        return 'Sharpen';
      case _bwModuleId:
        return 'B&W';
      case _collodionModuleId:
        return 'Wet Plate';
      default:
        return typeId;
    }
  }

  /// §6.2.2: a numbered suffix only when more than one instance of the type is
  /// present ("Sharpen 1", "Sharpen 2"); a lone instance shows just the name.
  String _moduleLabel(ModuleConfig m, List<ModuleConfig> all) {
    final base = _typeName(m.id);
    final sameType = all.where((x) => x.id == m.id).toList(growable: false);
    if (sameType.length <= 1) return base;
    final ordinal =
        sameType.indexWhere((x) => x.instanceId == m.instanceId) + 1;
    return '$base $ordinal';
  }

  /// One module row: §6.2.1 power dot · label · up/down · remove, then the
  /// module's controls (always shown while present — §6.2.1).
  Widget _buildModuleRow(
      ThemeData theme, ModuleConfig m, int index, int total) {
    final modules = _recipe?.modules ?? const <ModuleConfig>[];
    final label = _moduleLabel(m, modules);
    final active = m.active;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            IconButton(
              tooltip: active ? 'Disable $label' : 'Enable $label',
              iconSize: 14,
              visualDensity: VisualDensity.compact,
              padding: const EdgeInsets.only(right: 8),
              constraints: const BoxConstraints(),
              icon: Icon(Icons.circle,
                  size: 14,
                  color:
                      active ? theme.colorScheme.primary : theme.disabledColor),
              onPressed: () => _setModuleActive(m.instanceId, !active),
            ),
            Expanded(
              child: Text(label,
                  style: theme.textTheme.labelLarge?.copyWith(
                    color: active ? null : theme.colorScheme.onSurfaceVariant,
                  )),
            ),
            IconButton(
              tooltip: 'Move up',
              iconSize: 18,
              visualDensity: VisualDensity.compact,
              icon: const Icon(Icons.keyboard_arrow_up),
              onPressed: index == 0 ? null : () => _moveModule(m.instanceId, -1),
            ),
            IconButton(
              tooltip: 'Move down',
              iconSize: 18,
              visualDensity: VisualDensity.compact,
              icon: const Icon(Icons.keyboard_arrow_down),
              onPressed:
                  index == total - 1 ? null : () => _moveModule(m.instanceId, 1),
            ),
            IconButton(
              tooltip: 'Remove $label',
              iconSize: 18,
              visualDensity: VisualDensity.compact,
              icon: const Icon(Icons.close),
              onPressed: () => _removeModule(m.instanceId),
            ),
          ],
        ),
        _buildModuleControls(theme, m),
      ],
    );
  }

  Widget _buildModuleControls(ThemeData theme, ModuleConfig m) {
    switch (m.id) {
      case _filterModuleId:
        return _buildFilterControls(theme, m);
      case _deblurModuleId:
        return _buildDeblurControls(theme, m);
      case _sharpenModuleId:
        return _buildSharpenControls(theme, m);
      case _bwModuleId:
        return _buildBwControls(theme, m);
      case _collodionModuleId:
        return _buildCollodionControls(theme, m);
      default:
        return const SizedBox.shrink();
    }
  }

  Widget _buildFilterControls(ThemeData theme, ModuleConfig filter) {
    final mode = (filter.params['mode'] as String?) ?? 'fullRgb';
    return Row(
      children: [
        Text('Mode', style: theme.textTheme.bodyMedium),
        const SizedBox(width: 16),
        DropdownButton<String>(
          value: mode,
          onChanged: (v) {
            if (v == null) return;
            _setModuleParam(filter.instanceId, 'mode', v);
          },
          items: const [
            DropdownMenuItem(value: 'fullRgb', child: Text('Full RGB')),
            DropdownMenuItem(value: 'red', child: Text('Red')),
            DropdownMenuItem(value: 'green', child: Text('Green')),
            DropdownMenuItem(value: 'blue', child: Text('Blue')),
            DropdownMenuItem(value: 'luminance', child: Text('Luminance')),
          ],
        ),
      ],
    );
  }

  /// §6.2.1: the power switch is the enable axis now — the old "Enable radial
  /// Gaussian deconvolution" checkbox is gone. The σ sliders still self-bypass
  /// at 0, and `_renderRequest` forces the backend `enabled` flag on whenever
  /// the module is powered on.
  Widget _buildDeblurControls(ThemeData theme, ModuleConfig deblur) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        _paramSlider(
          theme,
          label: 'σ centre',
          value: (deblur.params['sigmaCenter'] as num?)?.toDouble() ?? 0,
          min: 0,
          max: 5,
          decimals: 1,
          onChanged: (v) =>
              _setModuleParam(deblur.instanceId, 'sigmaCenter', v),
        ),
        _paramSlider(
          theme,
          label: 'σ corner',
          value: (deblur.params['sigmaCorner'] as num?)?.toDouble() ?? 0,
          min: 0,
          max: 10,
          decimals: 1,
          onChanged: (v) =>
              _setModuleParam(deblur.instanceId, 'sigmaCorner', v),
        ),
        _paramSlider(
          theme,
          label: 'Falloff',
          value: (deblur.params['falloff'] as num?)?.toDouble() ?? 2.0,
          min: 0.5,
          max: 4,
          decimals: 1,
          onChanged: (v) => _setModuleParam(deblur.instanceId, 'falloff', v),
        ),
      ],
    );
  }

  Widget _buildSharpenControls(ThemeData theme, ModuleConfig sharpen) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        _buildAlgorithmPicker(theme, sharpen),
        const SizedBox(height: 8),
        if (_sharpenAlgorithm(sharpen) == 'usm')
          _buildUsmControls(theme, sharpen)
        else if (_sharpenAlgorithm(sharpen) == 'lapsrn')
          _buildLapsrnControls(theme, sharpen)
        else if (_sharpenAlgorithm(sharpen) == 'deepinv')
          _buildDeepInvControls(theme, sharpen)
        else
          _buildUpscaylControls(theme, sharpen),
      ],
    );
  }

  Widget _buildAlgorithmPicker(ThemeData theme, ModuleConfig sharpen) {
    final algo = _sharpenAlgorithm(sharpen);
    // USM + LapSRN are light tier (always offered, incl. Android); DeepInv +
    // Upscayl are heavy tier (Linux + Web only).
    return SegmentedButton<String>(
      segments: [
        const ButtonSegment(value: 'usm', label: Text('USM')),
        const ButtonSegment(value: 'lapsrn', label: Text('LapSRN')),
        if (_deepInvAvailable)
          const ButtonSegment(value: 'deepinv', label: Text('DeepInv')),
        if (_upscaylAvailable)
          const ButtonSegment(value: 'upscayl', label: Text('Upscayl')),
      ],
      selected: {algo},
      showSelectedIcon: false,
      onSelectionChanged: (s) {
        if (s.isEmpty) return;
        _setSharpenAlgorithm(sharpen.instanceId, s.first);
      },
    );
  }

  /// §8.2.D — darktable-`sharpen` clone. Three sliders, auto-rendering; no
  /// Margin section (USM is a uniform global pass).
  Widget _buildUsmControls(ThemeData theme, ModuleConfig sharpen) {
    final params = _sharpenAlgoParams(sharpen, 'usm');
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        _paramSlider(
          theme,
          label: 'Radius',
          value: (params['radius'] as num?)?.toDouble() ?? 2.0,
          min: 0,
          max: 8,
          decimals: 1,
          onChanged: (v) => _setSharpenAlgorithmParam(sharpen.instanceId, 'usm', 'radius', v),
        ),
        _paramSlider(
          theme,
          label: 'Amount',
          value: (params['amount'] as num?)?.toDouble() ?? 0.5,
          min: 0,
          max: 2,
          decimals: 2,
          onChanged: (v) => _setSharpenAlgorithmParam(sharpen.instanceId, 'usm', 'amount', v),
        ),
        _paramSlider(
          theme,
          label: 'Threshold',
          value: (params['threshold'] as num?)?.toDouble() ?? 0.5,
          min: 0,
          max: 100,
          decimals: 1,
          onChanged: (v) => _setSharpenAlgorithmParam(sharpen.instanceId, 'usm', 'threshold', v),
        ),
      ],
    );
  }

  Widget _buildLapsrnControls(ThemeData theme, ModuleConfig sharpen) {
    final params = _sharpenAlgoParams(sharpen, 'lapsrn');
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        _paramSlider(
          theme,
          label: 'Strength',
          value: (params['strength'] as num?)?.toDouble() ?? 0,
          min: 0,
          max: 200,
          onChanged: (v) =>
              _setSharpenAlgorithmParam(sharpen.instanceId, 'lapsrn', 'strength', v),
        ),
        _buildLapsrnMarginControls(theme, sharpen, params),
      ],
    );
  }

  Widget _buildLapsrnMarginControls(
      ThemeData theme, ModuleConfig sharpen, Map<String, dynamic> lapsrn) {
    final marginEnabled = (lapsrn['marginEnabled'] as bool?) ?? false;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            Checkbox(
              value: marginEnabled,
              onChanged: (v) => _setSharpenAlgorithmParam(
                  sharpen.instanceId, 'lapsrn', 'marginEnabled', v ?? false),
            ),
            Text('Margin (extra strength toward corners)',
                style: theme.textTheme.bodyMedium),
          ],
        ),
        if (marginEnabled) ...[
          _paramSlider(
            theme,
            label: 'Margin peak',
            value: (lapsrn['marginPeak'] as num?)?.toDouble() ?? 0,
            min: 0,
            max: 200,
            onChanged: (v) =>
                _setSharpenAlgorithmParam(sharpen.instanceId, 'lapsrn', 'marginPeak', v),
          ),
          _paramSlider(
            theme,
            label: 'Falloff',
            value: (lapsrn['marginFalloff'] as num?)?.toDouble() ?? 2.0,
            min: 0.5,
            max: 4,
            onChanged: (v) =>
                _setSharpenAlgorithmParam(sharpen.instanceId, 'lapsrn', 'marginFalloff', v),
          ),
        ],
      ],
    );
  }

  Widget _buildDeepInvControls(ThemeData theme, ModuleConfig sharpen) {
    final params = _sharpenAlgoParams(sharpen, 'deepinv');
    final kernelSize = (params['kernelSize'] as num?)?.toInt() ?? 33;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        _paramSlider(
          theme,
          label: 'Iterations',
          value: (params['iterations'] as num?)?.toDouble() ?? 8,
          min: 4,
          max: 30,
          onChanged: (v) => _setSharpenAlgorithmParam(
              sharpen.instanceId, 'deepinv', 'iterations', v.toInt()),
        ),
        _paramSlider(
          theme,
          label: 'Denoising σ',
          value: (params['sigma'] as num?)?.toDouble() ?? 0.03,
          min: 0.005,
          max: 0.10,
          onChanged: (v) => _setSharpenAlgorithmParam(sharpen.instanceId, 'deepinv', 'sigma', v),
        ),
        const SizedBox(height: 4),
        Row(
          children: [
            Text('Kernel size', style: theme.textTheme.bodyMedium),
            const SizedBox(width: 16),
            SegmentedButton<int>(
              segments: const [
                ButtonSegment(value: 33, label: Text('33')),
                ButtonSegment(value: 65, label: Text('65')),
              ],
              selected: {kernelSize},
              showSelectedIcon: false,
              onSelectionChanged: (s) {
                if (s.isEmpty) return;
                _setSharpenAlgorithmParam(sharpen.instanceId, 'deepinv', 'kernelSize', s.first);
              },
            ),
          ],
        ),
        _paramSlider(
          theme,
          label: 'Blend with original',
          value: (params['blend'] as num?)?.toDouble() ?? 0.8,
          min: 0.0,
          max: 1.0,
          onChanged: (v) => _setSharpenAlgorithmParam(sharpen.instanceId, 'deepinv', 'blend', v),
        ),
        const SizedBox(height: 8),
        _buildDeepInvApplyButton(theme, sharpen.instanceId, params),
      ],
    );
  }

  /// "Cancel", with the live percentage appended once known (heavy renders).
  String get _cancelLabel {
    final p = _renderProgress;
    return p == null ? 'Cancel' : 'Cancel · ${(p * 100).round()}%';
  }

  Widget _buildDeepInvApplyButton(
      ThemeData theme, String instanceId, Map<String, dynamic> currentDeepInv) {
    if (_rendering) {
      return ElevatedButton.icon(
        onPressed: _cancelRender,
        icon: const Icon(Icons.cancel_outlined),
        label: Text(_cancelLabel),
      );
    }
    final hasUnapplied = _deepInvHasUnapplied(instanceId, currentDeepInv);
    return ElevatedButton.icon(
      onPressed: hasUnapplied ? () => _applyDeepInv(instanceId) : null,
      icon: const Icon(Icons.play_arrow),
      label: const Text('Apply'),
    );
  }

  Widget _buildUpscaylControls(ThemeData theme, ModuleConfig sharpen) {
    final params = _sharpenAlgoParams(sharpen, 'upscayl');
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        // Phase 11.K v1: model is locked to Remacri (4× ESRGAN). The
        // `model` recipe field exists in the schema for a future picker
        // but isn't surfaced in the editor yet.
        Padding(
          padding: const EdgeInsets.only(bottom: 6),
          child: Text('Model: 4xRemacri (ncnn-Vulkan, GPU when available)',
              style: theme.textTheme.bodySmall?.copyWith(
                color: theme.colorScheme.onSurfaceVariant,
              )),
        ),
        _paramSlider(
          theme,
          label: 'Blend with original',
          value: (params['blend'] as num?)?.toDouble() ?? 1.0,
          min: 0.0,
          max: 1.0,
          onChanged: (v) => _setSharpenAlgorithmParam(sharpen.instanceId, 'upscayl', 'blend', v),
        ),
        const SizedBox(height: 8),
        _buildUpscaylApplyButton(theme, sharpen.instanceId, params),
      ],
    );
  }

  Widget _buildUpscaylApplyButton(
      ThemeData theme, String instanceId, Map<String, dynamic> currentUpscayl) {
    if (_rendering) {
      return ElevatedButton.icon(
        onPressed: _cancelRender,
        icon: const Icon(Icons.cancel_outlined),
        label: Text(_cancelLabel),
      );
    }
    final hasUnapplied = _upscaylHasUnapplied(instanceId, currentUpscayl);
    return ElevatedButton.icon(
      onPressed: hasUnapplied ? () => _applyUpscayl(instanceId) : null,
      icon: const Icon(Icons.play_arrow),
      label: const Text('Apply'),
    );
  }

  Widget _buildBwControls(ThemeData theme, ModuleConfig bw) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        _paramSlider(
          theme,
          label: 'Brightness',
          value: (bw.params['brightness'] as num?)?.toDouble() ?? 0,
          min: -100,
          max: 100,
          onChanged: (v) => _setModuleParam(bw.instanceId, 'brightness', v),
        ),
        _paramSlider(
          theme,
          label: 'Contrast',
          value: (bw.params['contrast'] as num?)?.toDouble() ?? 0,
          min: -100,
          max: 100,
          onChanged: (v) => _setModuleParam(bw.instanceId, 'contrast', v),
        ),
      ],
    );
  }

  /// §8.5 — Wet Plate (Collodion). Two sections: the orthochromatic channel
  /// mixer (the crucial step) and the faded plate tonality. All math runs
  /// sRGB-encoded in the Java module; these are the raw % / gamma controls.
  Widget _buildCollodionControls(ThemeData theme, ModuleConfig c) {
    final p = c.params;
    final normalize = (p['autoNormalize'] as bool?) ?? true;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text('Orthochromatic conversion',
            style: theme.textTheme.labelMedium
                ?.copyWith(color: theme.colorScheme.primary)),
        _paramSlider(
          theme,
          label: 'Red',
          value: (p['orthoR'] as num?)?.toDouble() ?? -100,
          min: -200,
          max: 200,
          onChanged: (v) => _setModuleParam(c.instanceId, 'orthoR', v),
        ),
        _paramSlider(
          theme,
          label: 'Green',
          value: (p['orthoG'] as num?)?.toDouble() ?? 0,
          min: -200,
          max: 200,
          onChanged: (v) => _setModuleParam(c.instanceId, 'orthoG', v),
        ),
        _paramSlider(
          theme,
          label: 'Blue',
          value: (p['orthoB'] as num?)?.toDouble() ?? 200,
          min: -200,
          max: 200,
          onChanged: (v) => _setModuleParam(c.instanceId, 'orthoB', v),
        ),
        Row(
          children: [
            Checkbox(
              value: normalize,
              onChanged: (v) =>
                  _setModuleParam(c.instanceId, 'autoNormalize', v ?? true),
            ),
            Expanded(
              child: Text('Auto-normalize (hold Σ = 100 %, exposure-neutral)',
                  style: theme.textTheme.bodyMedium),
            ),
          ],
        ),
        const SizedBox(height: 8),
        Text('Plate tonality',
            style: theme.textTheme.labelMedium
                ?.copyWith(color: theme.colorScheme.primary)),
        _paramSlider(
          theme,
          label: 'Lift blacks',
          value: (p['liftBlacks'] as num?)?.toDouble() ?? 4,
          min: 0,
          max: 40,
          onChanged: (v) => _setModuleParam(c.instanceId, 'liftBlacks', v),
        ),
        _paramSlider(
          theme,
          label: 'Lower whites',
          value: (p['lowerWhites'] as num?)?.toDouble() ?? 86,
          min: 60,
          max: 100,
          onChanged: (v) => _setModuleParam(c.instanceId, 'lowerWhites', v),
        ),
        _paramSlider(
          theme,
          label: 'Midtone lift',
          value: (p['midLift'] as num?)?.toDouble() ?? 10,
          min: -100,
          max: 100,
          onChanged: (v) => _setModuleParam(c.instanceId, 'midLift', v),
        ),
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
    int decimals = 0,
  }) {
    final shown = value.clamp(min, max);
    return Row(
      children: [
        SizedBox(
          width: 88,
          child: Text(label, style: theme.textTheme.bodyMedium),
        ),
        Expanded(
          child: Slider(
            value: shown,
            min: min,
            max: max,
            label: shown.toStringAsFixed(decimals),
            onChanged: onChanged,
          ),
        ),
        SizedBox(
          width: 40,
          child: Text(
            shown.toStringAsFixed(decimals),
            textAlign: TextAlign.right,
            style: theme.textTheme.bodyMedium,
          ),
        ),
      ],
    );
  }

}
