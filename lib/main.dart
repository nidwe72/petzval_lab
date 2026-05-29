import 'package:flutter/material.dart';

import 'workspace/workspace_browser.dart';

void main() {
  runApp(const PetzvalStudioApp());
}

class PetzvalStudioApp extends StatelessWidget {
  const PetzvalStudioApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'Petzval Studio',
      theme: ThemeData(
        colorScheme: ColorScheme.fromSeed(
          seedColor: const Color(0xFF263238),
          brightness: Brightness.dark,
        ),
        useMaterial3: true,
      ),
      home: const WorkspaceBrowser(),
    );
  }
}
