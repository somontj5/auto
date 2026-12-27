import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:macropilot/bridge.dart';
import 'package:macropilot/main.dart';

void main() {
  testWidgets('tabs, scenario editor and step page open', (tester) async {
    final scenario = newScenario('Шахта')
      ..['steps'] = [
        {'id': 'a', 'type': 'gesture', 'name': 'Войти'},
      ];
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
      Bridge.channel,
      (MethodCall call) async => switch (call.method) {
        'list' => [jsonEncode(scenario)],
        'status' || 'getPrefs' => <String, Object>{},
        'reports' => <String>[],
        _ => null,
      },
    );
    await tester.pumpWidget(const MacroPilotApp());
    await tester.pumpAndSettle();
    for (final tab in ['Аккаунты', 'Отчёты', 'Настройки', 'Сценарии']) {
      await tester.tap(find.text(tab).last);
      await tester.pumpAndSettle();
    }
    await tester.tap(find.text('Шахта'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Войти'));
    await tester.pumpAndSettle();
    expect(find.text('Обходные пути этого шага'), findsNothing);
    expect(find.text('Изменить жест'), findsOneWidget);
    expect(tester.takeException(), isNull);
  });
}
