import 'dart:convert';

class ModuleConfig {
  /// Module *type* slug (filter / deblur / sharpen / bw). Multiple rows may
  /// share an `id` (Phase 11.M multi-instance).
  final String id;

  /// Stable identity unique within a recipe — distinguishes two rows of the
  /// same type so the editor can address them independently. (Phase 11.M / v6.)
  final String instanceId;
  final bool active;
  final Map<String, dynamic> params;

  const ModuleConfig({
    required this.id,
    required this.instanceId,
    this.active = true,
    this.params = const {},
  });

  ModuleConfig copyWith({bool? active, Map<String, dynamic>? params}) {
    return ModuleConfig(
      id: id,
      instanceId: instanceId,
      active: active ?? this.active,
      params: params ?? this.params,
    );
  }

  Map<String, dynamic> toJson() => {
        'id': id,
        'instanceId': instanceId,
        'active': active,
        'params': params,
      };
}

class PipelineState {
  final List<ModuleConfig> modules;

  const PipelineState({required this.modules});

  static const empty = PipelineState(modules: []);

  PipelineState withModule(int index, ModuleConfig replacement) {
    final next = List<ModuleConfig>.from(modules);
    next[index] = replacement;
    return PipelineState(modules: next);
  }

  Map<String, dynamic> toJson() => {
        'version': 1,
        'modules': modules.map((m) => m.toJson()).toList(),
      };

  String encode() => jsonEncode(toJson());
}
