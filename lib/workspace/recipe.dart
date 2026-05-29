import 'dart:convert';

import '../pipeline/types.dart';

/// On-disk recipe.json model. v1 schema.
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
    final modules = modulesRaw.map((e) {
      final m = e as Map<String, dynamic>;
      return ModuleConfig(
        id: m['id'] as String,
        active: m['active'] as bool? ?? true,
        params: Map<String, dynamic>.from(m['params'] as Map? ?? const {}),
      );
    }).toList(growable: false);
    return Recipe(
      version: (map['version'] as num?)?.toInt() ?? 1,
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
