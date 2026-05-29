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
/// `Recipe.fromMap` migrates older documents on read so workspaces open
/// unchanged from the user's POV.
const int kRecipeVersion = 4;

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
    final modules = modulesRaw.map((e) {
      final m = e as Map<String, dynamic>;
      var id = m['id'] as String;
      var params = Map<String, dynamic>.from(m['params'] as Map? ?? const {});

      // v1 → v2 migration: sharpen flattened {strength, marginEnabled, ...}
      // becomes nested {algorithm: lapsrn, algorithms: {lapsrn: <flat>, deepinv: <defaults>}}.
      // Detect via "no algorithm field, but flat shape present".
      if (id == kSharpenModuleId
          && !params.containsKey('algorithm')
          && loadedVersion < 2) {
        final lapsrnFlat = Map<String, dynamic>.from(params);
        params = <String, dynamic>{
          'algorithm': 'lapsrn', // preserve prior intent
          'algorithms': <String, dynamic>{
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

      return ModuleConfig(
        id: id,
        active: m['active'] as bool? ?? true,
        params: params,
      );
    }).toList(growable: false);
    return Recipe(
      version: loadedVersion < kRecipeVersion ? kRecipeVersion : loadedVersion,
      sourceFilename: map['sourceFilename'] as String? ?? 'source.jpg',
      createdAt: map['createdAt'] as String? ?? '',
      modifiedAt: map['modifiedAt'] as String? ?? '',
      modules: modules,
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
