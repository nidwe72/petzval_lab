import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'package:petzval_studio/main.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  setUp(() {
    // Stub the native channel so the browser's listWorkspaces() resolves
    // to an empty list in widget tests (no real workspace storage exists).
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(
      const MethodChannel('at.sciens.petzval_studio/native'),
      (call) async {
        if (call.method == 'listWorkspaces') return <Map<String, Object?>>[];
        return null;
      },
    );
  });

  testWidgets('Browser renders with title and empty state', (tester) async {
    await tester.pumpWidget(const PetzvalStudioApp());
    await tester.pump(); // let initState's listWorkspaces resolve
    expect(find.text('Petzval Studio'), findsOneWidget);
    expect(find.text('No workspaces yet.'), findsOneWidget);
  });
}
