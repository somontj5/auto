import 'dart:convert';
import 'dart:math';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

typedef Json = Map<String, dynamic>;

/// Calls into the Android side.
class Bridge {
  static const channel = MethodChannel('macro');

  static Future<T?> call<T>(String method, [Object? args]) =>
      channel.invokeMethod<T>(method, args);

  static Future<Json> map(String method, [Object? args]) async =>
      Map<String, dynamic>.from(await channel.invokeMethod(method, args) ?? {});

  static Future<List<Json>> jsonList(String method) async => [
    for (final s
        in await channel.invokeListMethod<String>(method) ?? <String>[])
      jsonDecode(s) as Json,
  ];

  static Future<List<Json>> scenarios() => jsonList('list');
  static Future<void> save(Json scenario) => call('save', jsonEncode(scenario));
  static Future<Json> prefs() => map('getPrefs');
  static Future<void> setPrefs(Json values) => call('setPrefs', values);
}

String newId() =>
    List.generate(10, (_) => Random().nextInt(16).toRadixString(16)).join();

Json newScenario(String name) => {
  'id': newId(),
  'name': name,
  'steps': [],
  'resetSteps': [],
  'popups': [],
  'onError': 'next',
  'useAi': true,
  'timeoutSec': 60,
  'autoClose': true,
  'goal': '',
  'aiAfterSec': 15,
  'aiActions': 6,
};

/// The list stored under [key], converted in place so that edits are kept.
List<Json> listOf(Json owner, String key) {
  final value = owner[key];
  if (value is List<Json>) return value;
  final list = <Json>[for (final item in (value as List?) ?? []) item as Json];
  owner[key] = list;
  return list;
}

void toast(BuildContext context, String text) =>
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(text)));

Future<String?> askText(
  BuildContext context,
  String title, [
  String initial = '',
]) {
  var value = initial;
  return showDialog<String>(
    context: context,
    builder: (context) => AlertDialog(
      title: Text(title),
      content: TextFormField(
        initialValue: initial,
        autofocus: true,
        onChanged: (v) => value = v,
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(context),
          child: const Text('Отмена'),
        ),
        FilledButton(
          onPressed: () => Navigator.pop(context, value.trim()),
          child: const Text('OK'),
        ),
      ],
    ),
  );
}

Future<T?> choose<T>(
  BuildContext context,
  String title,
  Map<T, String> options,
) => showDialog<T>(
  context: context,
  builder: (context) => SimpleDialog(
    title: Text(title),
    children: [
      for (final e in options.entries)
        SimpleDialogOption(
          onPressed: () => Navigator.pop(context, e.key),
          child: Text(e.value),
        ),
    ],
  ),
);

/// A text or number field bound to a key of a JSON map.
class Field extends StatelessWidget {
  const Field(
    this.data,
    this.name,
    this.label, {
    super.key,
    this.number = false,
    this.fallback = '',
    this.hint,
    this.onChanged,
  });

  final Json data;
  final String name;
  final String label;
  final bool number;
  final Object fallback;
  final String? hint;
  final VoidCallback? onChanged;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.symmetric(vertical: 6),
    child: TextFormField(
      initialValue: '${data[name] ?? fallback}',
      keyboardType: number ? TextInputType.number : null,
      decoration: InputDecoration(
        labelText: label,
        helperText: hint,
        helperMaxLines: 3,
        border: const OutlineInputBorder(),
      ),
      onChanged: (v) {
        data[name] = number ? int.tryParse(v) ?? fallback : v;
        onChanged?.call();
      },
    ),
  );
}

class Choice extends StatelessWidget {
  const Choice(
    this.label,
    this.value,
    this.options,
    this.onChanged, {
    super.key,
  });

  final String label;
  final String value;
  final Map<String, String> options;
  final ValueChanged<String> onChanged;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.symmetric(vertical: 6),
    child: DropdownButtonFormField<String>(
      initialValue: options.containsKey(value) ? value : options.keys.first,
      isExpanded: true,
      decoration: InputDecoration(
        labelText: label,
        border: const OutlineInputBorder(),
      ),
      items: [
        for (final e in options.entries)
          DropdownMenuItem(value: e.key, child: Text(e.value)),
      ],
      onChanged: (v) => onChanged(v!),
    ),
  );
}
