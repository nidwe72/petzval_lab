import 'dart:convert';

class ModuleConfig {
  final String id;
  final bool active;
  final Map<String, dynamic> params;

  const ModuleConfig({
    required this.id,
    this.active = true,
    this.params = const {},
  });

  ModuleConfig copyWith({bool? active, Map<String, dynamic>? params}) {
    return ModuleConfig(
      id: id,
      active: active ?? this.active,
      params: params ?? this.params,
    );
  }

  Map<String, dynamic> toJson() => {
        'id': id,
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
