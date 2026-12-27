import 'package:flutter_test/flutter_test.dart';
import 'package:macropilot/accounts.dart';

void main() {
  test('plain range', () {
    final r = loginRange('qwertybg1', 'qwertybg25');
    expect(r.length, 25);
    expect(r.first, 'qwertybg1');
    expect(r.last, 'qwertybg25');
  });

  test('leading zero is kept literally', () {
    final r = loginRange('qwertybg01', 'qwertybg025');
    expect(r.length, 25);
    expect(r[8], 'qwertybg09');
    expect(r[9], 'qwertybg010');
    expect(r.last, 'qwertybg025');
    expect(loginRange('a001', 'a010').last, 'a010');
  });

  test('bad range', () {
    expect(loginRange('a5', 'b7'), isEmpty);
    expect(loginRange('a7', 'a5'), isEmpty);
  });

  test('lines', () {
    final r = parseAccountLines('one 1\ntwo:2\nthree\n\n', 'x');
    expect(r.map((a) => a['password']), ['1', '2', 'x']);
  });
}
