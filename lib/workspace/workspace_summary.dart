class WorkspaceSummary {
  final String id;
  final String sourceFilename;
  final DateTime modifiedAt;
  final String? thumbnailPath;

  const WorkspaceSummary({
    required this.id,
    required this.sourceFilename,
    required this.modifiedAt,
    required this.thumbnailPath,
  });

  factory WorkspaceSummary.fromMap(Map<dynamic, dynamic> map) {
    final millis = (map['modifiedAtMillis'] as num).toInt();
    return WorkspaceSummary(
      id: map['id'] as String,
      sourceFilename: map['sourceFilename'] as String,
      modifiedAt: DateTime.fromMillisecondsSinceEpoch(millis),
      thumbnailPath: map['thumbnailPath'] as String?,
    );
  }
}
