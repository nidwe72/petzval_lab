import 'dart:convert';

import '../pipeline/types.dart';

/// Current recipe.json schema version.
/// - v1: flat module params.
/// - v2 (Phase 11.F): Sharpening gained the LapSRN/DeepInv algorithm picker
///   with nested per-algorithm sub-state.
/// - v3 (Phase 11.J): CaModule repurposed as FilterModule; slug `ca`
///   renamed to `filter`. The classical-CA-correction role is permanently
///   parked since the user's workflow uses a physical green filter (§9.2).
///   (A monochrome compute path for DeepInv was prototyped in 11.J and
///   removed when measurement showed PyTorch CPU's 1-channel DRUNet
///   runs ~2.7× slower than 3-channel — see SPEC §9.2 / §11.J notes.)
/// - v4 (Phase 11.K): Sharpen algorithm picker grows to a third option
///   (Upscayl / 4xRemacri via ncnn-Vulkan JNI). `algorithms.upscayl`
///   sub-state added with defaults.
/// - v5 (USM, §8.2.D): Sharpen picker gains a fourth option — Unsharp Mask,
///   a faithful darktable-`sharpen` clone — which becomes the new-workspace
///   default. `algorithms.usm` sub-state added with defaults; existing
///   recipes keep whatever algorithm they already chose.
/// - v6 (Phase 11.M, §6.2.2): dynamic module stack. Each module row gains a
///   stable `instanceId`, the stack starts empty, and a type can appear more
///   than once. The v5→v6 migration **purges** existing workspaces' module
///   lists (they reopen with an empty stack — destructive, acceptable while
///   the project is days old).
/// `Recipe.fromMap` migrates older documents on read so workspaces open
/// unchanged from the user's POV.
const int kRecipeVersion = 6;

/// Module *type* slugs that the editor's "Add module" catalog offers, in
/// canonical pipeline order (§2 / §5.2 — a suggestion now, not enforced).
const List<String> kModuleCatalog = [
  kFilterModuleId,
  kDeblurModuleId,
  kSharpenModuleId,
  kBwModuleId,
  kCollodionModuleId,
];

/// B&W module id.
const String kBwModuleId = 'bw';

/// Wet Plate (Collodion) module id — §8.5. Self-contained colour→mono look
/// (replaces B&W by convention). Flat params, so `expandModulesForBackend`
/// passes it through unchanged; the Java `CollodionModule` defaults every key
/// (the editor adds it with empty params and writes only what the user touches).
const String kCollodionModuleId = 'collodion';

/// Default Collodion parameters (§8.5). Orthochromatic weights are percentages
/// (−100/0/+200 = the canonical blue-sensitive plate); plate-tonality values
/// are percentages of the 0..1 range except `midLift` (−100..+100 → gamma).
/// Reference only — the Java module owns the authoritative defaults; keep in
/// sync with SPEC §8.5 and the editor's inline fallbacks.
const Map<String, dynamic> kCollodionDefaults = {
  'orthoR': -100.0,
  'orthoG': 0.0,
  'orthoB': 200.0,
  'autoNormalize': true,
  'liftBlacks': 4.0,
  'lowerWhites': 86.0,
  'midLift': 10.0,
};

/// Monotonic counter backing [newInstanceId]; combined with a timestamp so a
/// freshly added row never collides with one already loaded from disk.
int _instanceCounter = 0;

/// Generates a recipe-unique `instanceId` for a newly added module of [typeId].
String newInstanceId(String typeId) {
  _instanceCounter++;
  return '$typeId-${DateTime.now().microsecondsSinceEpoch}-$_instanceCounter';
}

/// Default Unsharp Mask parameter values (§8.2.D). Mirrors darktable's
/// `sharpen` defaults; radius is a Gaussian σ in source-native pixels.
/// Mirrors SPEC §6.4 / §8.2.D — keep in sync.
const Map<String, dynamic> kUsmDefaults = {
  'radius': 2.0,
  'amount': 0.5,
  'threshold': 0.5,
};

/// Default DeepInv parameter values, used when migrating a v1 recipe and
/// when a workspace's deepinv sub-state hasn't been touched yet.
/// Mirrors SPEC §6.4 defaults — keep in sync.
const Map<String, dynamic> kDeepInvDefaults = {
  'iterations': 8,
  'sigma': 0.03,
  'kernelSize': 33,
  'blend': 0.8,
};

/// Default Upscayl parameter values. `model` is locked to `remacri` in v1
/// per 🦆 #3; the field is kept in the recipe schema so future model
/// pickers can be added without another schema bump.
/// Mirrors SPEC §6.4 / §8.2.C defaults — keep in sync.
const Map<String, dynamic> kUpscaylDefaults = {
  'blend': 1.0,
  'model': 'remacri',
};

/// Sharpen module id (carries the algorithm picker + both algorithms'
/// state under v2). Centralized here so editor + recipe migration agree.
const String kSharpenModuleId = 'sharpen';

/// Filter module id (v3 successor of `ca`). Channel-selection module that
/// doubles as a virtual green-filter for vintage uncorrected lenses.
const String kFilterModuleId = 'filter';

/// Legacy id of the same module slot; used by the v1/v2 → v3 migration to
/// detect documents that need renaming.
const String kLegacyCaModuleId = 'ca';

/// Filter modes. Used by FilterModule (Java) and the editor dropdown.
/// `fullRgb` is identity (no channel selection).
const List<String> kFilterModes = [
  'fullRgb',
  'red',
  'green',
  'blue',
  'luminance',
];

/// Default Filter parameters.
const Map<String, dynamic> kFilterDefaults = {
  'mode': 'fullRgb',
};

/// On-disk recipe.json model.
class Recipe {
  final int version;
  final String sourceFilename;
  final String createdAt; // ISO-8601 UTC
  final String modifiedAt; // ISO-8601 UTC; rewritten on every save by native side
  final List<ModuleConfig> modules;

  const Recipe({
    required this.version,
    required this.sourceFilename,
    required this.createdAt,
    required this.modifiedAt,
    required this.modules,
  });

  factory Recipe.decode(String jsonString) {
    final root = jsonDecode(jsonString) as Map<String, dynamic>;
    return Recipe.fromMap(root);
  }

  factory Recipe.fromMap(Map<String, dynamic> map) {
    final modulesRaw = (map['modules'] as List?) ?? const [];
    final loadedVersion = (map['version'] as num?)?.toInt() ?? 1;
    final modules = modulesRaw.asMap().entries.map((entry) {
      final i = entry.key;
      final m = entry.value as Map<String, dynamic>;
      var id = m['id'] as String;
      var params = Map<String, dynamic>.from(m['params'] as Map? ?? const {});

      // v1 → v2 migration: sharpen flattened {strength, marginEnabled, ...}
      // becomes nested {algorithm: lapsrn, algorithms: {lapsrn: <flat>, deepinv: <defaults>}}.
      // Detect via "no algorithm field, but flat shape present".
      if (id == kSharpenModuleId
          && !params.containsKey('algorithm')
          && loadedVersion < 2) {
        final lapsrnFlat = Map<String, dynamic>.from(params);
        // A genuinely-old v1 recipe that already carried flat LapSRN params
        // (strength/margin…) keeps LapSRN as its intent; a freshly-created
        // recipe (empty params) takes USM, the §8.2.D new-workspace default.
        final isFresh = lapsrnFlat.isEmpty;
        params = <String, dynamic>{
          'algorithm': isFresh ? 'usm' : 'lapsrn',
          'algorithms': <String, dynamic>{
            'usm': Map<String, dynamic>.from(kUsmDefaults),
            'lapsrn': lapsrnFlat,
            'deepinv': Map<String, dynamic>.from(kDeepInvDefaults),
          },
        };
      }

      // v2 → v3 migration: rename `ca` → `filter`, default mode = fullRgb.
      // CaModule was originally a stub for classical CA correction;
      // repurposed in Phase 11.J as a spectral-channel selector.
      if (id == kLegacyCaModuleId && loadedVersion < 3) {
        id = kFilterModuleId;
        if (!params.containsKey('mode')) {
          params = <String, dynamic>{
            ...kFilterDefaults,
            ...params,
          };
        }
      }

      // v3 → v4 migration: backfill `algorithms.upscayl` defaults on any
      // sharpen module that already has the nested-algorithm shape but
      // doesn't yet know about Upscayl. Existing workspaces keep their
      // current algorithm choice (LapSRN or DeepInv); they just gain
      // Upscayl as a freshly-default state should the user pick it.
      if (id == kSharpenModuleId
          && params['algorithms'] is Map
          && loadedVersion < 4) {
        final algos = Map<String, dynamic>.from(
            params['algorithms'] as Map);
        if (!algos.containsKey('upscayl')) {
          algos['upscayl'] = Map<String, dynamic>.from(kUpscaylDefaults);
          params = <String, dynamic>{
            ...params,
            'algorithms': algos,
          };
        }
      }

      // v4 → v5 migration: backfill `algorithms.usm` defaults on any sharpen
      // module with the nested-algorithm shape. Existing workspaces keep their
      // current `algorithm` choice (only fresh recipes default to USM, via the
      // v1 → v2 branch above); they just gain USM as a freshly-default state
      // should the user pick it.
      if (id == kSharpenModuleId
          && params['algorithms'] is Map
          && loadedVersion < 5) {
        final algos = Map<String, dynamic>.from(
            params['algorithms'] as Map);
        if (!algos.containsKey('usm')) {
          algos['usm'] = Map<String, dynamic>.from(kUsmDefaults);
          params = <String, dynamic>{
            ...params,
            'algorithms': algos,
          };
        }
      }

      return ModuleConfig(
        id: id,
        // v6 rows carry their own instanceId; older rows are about to be
        // purged, so a positional fallback is purely defensive.
        instanceId: m['instanceId'] as String? ?? '$id-$i',
        active: m['active'] as bool? ?? true,
        params: params,
      );
    }).toList(growable: false);
    // v5 → v6 migration (§6.2.2): purge every existing workspace's module
    // list. They reopen with an empty stack; the user re-adds modules. The
    // per-module migrations above still run but their output is discarded for
    // pre-v6 documents — kept only so a hand-rolled v6+ document still upgrades.
    final migratedModules =
        loadedVersion < 6 ? const <ModuleConfig>[] : modules;
    return Recipe(
      version: loadedVersion < kRecipeVersion ? kRecipeVersion : loadedVersion,
      sourceFilename: map['sourceFilename'] as String? ?? 'source.jpg',
      createdAt: map['createdAt'] as String? ?? '',
      modifiedAt: map['modifiedAt'] as String? ?? '',
      modules: migratedModules,
    );
  }

  Map<String, dynamic> toMap() => {
        'version': version,
        'sourceFilename': sourceFilename,
        'createdAt': createdAt,
        'modifiedAt': modifiedAt,
        'modules': modules.map((m) => m.toJson()).toList(),
      };

  String encode() => jsonEncode(toMap());

  PipelineState toPipelineState() => PipelineState(modules: modules);

  Recipe withModules(List<ModuleConfig> next) => Recipe(
        version: version,
        sourceFilename: sourceFilename,
        createdAt: createdAt,
        modifiedAt: modifiedAt,
        modules: next,
      );
}

/// Deblur module id. Centralised so the render-expansion helper and the
/// editor agree.
const String kDeblurModuleId = 'deblur';

/// Expands a recipe's module list into the flat wire form the backend renderer
/// consumes. Used by **every** render path (editor preview, full-resolution
/// view, and export) so the picked Sharpen algorithm applies consistently —
/// not just in the interactive preview.
///
/// Two translations happen here:
/// * The single `sharpen` algorithm-picker module becomes one backend row per
///   algorithm (`usm`, `sharpen`=LapSRN, `deepinv`, `upscayl`); only the
///   selected one is active, and only when the Sharpen module is powered on.
/// * `deblur` gets its internal `enabled` gate forced on whenever the module
///   is powered on (§6.2.1 — the power switch is the single enable axis; the σ
///   sliders still self-bypass at 0).
///
/// All other modules pass through unchanged.
List<Map<String, dynamic>> expandModulesForBackend(List<ModuleConfig> modules) {
  final out = <Map<String, dynamic>>[];
  for (final m in modules) {
    if (m.id == kSharpenModuleId) {
      final algo = (m.params['algorithm'] as String?) ?? 'usm';
      final algorithms =
          m.params['algorithms'] as Map<String, dynamic>? ?? const {};
      Map<String, dynamic> sub(String key, Map<String, dynamic> dflt) =>
          Map<String, dynamic>.from(algorithms[key] as Map? ?? dflt);
      out.add({
        'id': 'usm',
        'active': m.active && algo == 'usm',
        'params': sub('usm', Map.from(kUsmDefaults)),
      });
      out.add({
        'id': 'sharpen',
        'active': m.active && algo == 'lapsrn',
        'params': sub('lapsrn', const {}),
      });
      out.add({
        'id': 'deepinv',
        'active': m.active && algo == 'deepinv',
        'params': sub('deepinv', Map.from(kDeepInvDefaults)),
      });
      out.add({
        'id': 'upscayl',
        'active': m.active && algo == 'upscayl',
        'params': sub('upscayl', Map.from(kUpscaylDefaults)),
      });
    } else if (m.id == kDeblurModuleId) {
      out.add({
        'id': m.id,
        'active': m.active,
        'params': {...m.params, 'enabled': true},
      });
    } else {
      // Only the fields the GraphQL `ModuleInput` declares (id/active/params).
      // NOT `m.toJson()` — that also carries the editor-only `instanceId`,
      // which the strict input type rejects (→ GraphQL validation error).
      out.add({'id': m.id, 'active': m.active, 'params': m.params});
    }
  }
  return out;
}
