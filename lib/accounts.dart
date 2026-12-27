/// qwertybg1..qwertybg25 -> every login in between.
/// Equal digit counts keep the padding (01..25). "qwertybg01".."qwertybg025"
/// keeps the leading zero literally: 01..09, 010..025.
List<String> loginRange(String first, String last) {
  final pattern = RegExp(r'^(.*?)(\d{1,9})$');
  final a = pattern.firstMatch(first.trim());
  final b = pattern.firstMatch(last.trim());
  if (a == null || b == null || a[1] != b[1]) return [];
  var prefix = a[1]!;
  var x = a[2]!;
  var y = b[2]!;
  var width = 0;
  if (x.length == y.length) {
    width = x.length;
  } else {
    while (x.length > 1 && x.startsWith('0') && y.startsWith('0')) {
      prefix += '0';
      x = x.substring(1);
      y = y.substring(1);
    }
  }
  final from = int.parse(x);
  final to = int.parse(y);
  if (to < from || to - from >= 500) return [];
  return [
    for (var i = from; i <= to; i++) '$prefix${'$i'.padLeft(width, '0')}',
  ];
}

/// Lines "login password", "login:password" or just "login".
List<Map<String, String>> parseAccountLines(String text, String fallback) {
  final result = <Map<String, String>>[];
  for (final line in text.split('\n')) {
    final match = RegExp(r'^([^\s:;]+)[\s:;]*(.*)$').firstMatch(line.trim());
    if (match == null) continue;
    final password = match[2]!.trim();
    result.add({
      'login': match[1]!,
      'password': password.isEmpty ? fallback : password,
    });
  }
  return result;
}
