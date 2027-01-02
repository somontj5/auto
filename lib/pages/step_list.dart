import 'dart:convert';

import 'package:flutter/material.dart';

import '../bridge.dart';
import 'picker.dart';
import 'step_page.dart';

const stepTypes = {
  'gesture': 'Нажатие или свайп',
  'text': 'Ввод текста',
  'wait': 'Пауза',
  'waitFor': 'Ждать появления (без нажатия)',
  'waitGone': 'Ждать конец загрузки',
  'if': 'Развилка: если … иначе',
  'coinsBefore': 'Прочитать монеты до',
  'coinsAfter': 'Проверить монеты после',
  'back': 'Кнопка «Назад»',
  'home': 'Кнопка «Домой»',
  'recents': 'Кнопка «Недавние»',
  'launch': 'Запустить игру',
};

String stepTitle(Json s) {
  final name = '${s['name'] ?? ''}';
  return name.isEmpty ? stepTypes[s['type']] ?? '${s['type']}' : name;
}

/// Asks for the data a new step cannot work without. Null when cancelled.
Future<Json?> createStep(BuildContext context) async {
  final type = await choose(context, 'Новый шаг', stepTypes);
  if (type == null || !context.mounted) return null;
  final step = <String, dynamic>{'id': newId(), 'type': type};
  if (type == 'wait') step['delayMs'] = 3000;
  if (type == 'waitFor' || type == 'waitGone') step['afterMs'] = 3000;
  if (type == 'gesture' && !await pickGesture(context, step)) return null;
  if (!context.mounted) return null;
  if (type == 'coinsBefore' || type == 'coinsAfter') {
    final p = await pickOnShot(context, 'Обведите число монет');
    if (p == null) return null;
    step['region'] = [
      ...p.point(p.rect.topLeft),
      ...p.point(Offset(p.rect.width, p.rect.height)),
    ];
    step['screen'] = p.screen;
  }
  if (type == 'launch') {
    final apps = await Bridge.channel.invokeListMethod<Object?>('apps') ?? [];
    if (!context.mounted) return null;
    final app = await choose(context, 'Какую игру?', {
      for (final a in apps.cast<Map>()) '${a['package']}': '${a['label']}',
    });
    if (app == null) return null;
    step['value'] = app;
  }
  return step;
}

/// Editable list of steps. [record] starts recording at the given position.
class StepList extends StatelessWidget {
  const StepList(
    this.steps,
    this.changed, {
    super.key,
    this.record,
    this.recordFork,
  });

  final List<Json> steps;
  final VoidCallback changed;
  final void Function(int index, {bool replace})? record;

  /// Records into a path of a fork, the section is `if:ID:yes|no`.
  final void Function(String section, int index, bool replace)? recordFork;

  Future<void> menu(BuildContext context, String action, int i) async {
    switch (action) {
      case 'insert':
        final step = await createStep(context);
        if (step == null) return;
        steps.insert(i, step);
      case 'after':
        record!(i + 1);
        return;
      case 'redo':
        record!(i, replace: true);
        return;
      case 'copy':
        final copy = jsonDecode(jsonEncode(steps[i])) as Json;
        steps.insert(i + 1, copy..['id'] = newId());
      case 'delete':
        steps.removeAt(i);
    }
    changed();
  }

  @override
  Widget build(BuildContext context) => ReorderableListView(
    shrinkWrap: true,
    physics: const NeverScrollableScrollPhysics(),
    onReorder: (from, to) {
      final step = steps.removeAt(from);
      steps.insert(to > from ? to - 1 : to, step);
      changed();
    },
    footer: Padding(
      padding: const EdgeInsets.all(8),
      child: Wrap(
        spacing: 8,
        children: [
          FilledButton.tonalIcon(
            onPressed: () async {
              final step = await createStep(context);
              if (step != null) {
                steps.add(step);
                changed();
              }
            },
            icon: const Icon(Icons.add),
            label: const Text('Шаг'),
          ),
          if (record != null)
            FilledButton.tonalIcon(
              onPressed: () => record!(steps.length),
              icon: const Icon(Icons.fiber_manual_record),
              label: const Text('Записать'),
            ),
        ],
      ),
    ),
    children: [
      for (final (i, s) in steps.indexed)
        ListTile(
          key: ValueKey(s['id']),
          leading: CircleAvatar(radius: 14, child: Text('${i + 1}')),
          title: Text(stepTitle(s)),
          subtitle: Text(
            [
              stepTypes[s['type']] ?? '',
              if (s['target'] != null) 'ждёт кнопку',
              if ((s['branches'] as List?)?.isNotEmpty ?? false)
                'обходов: ${(s['branches'] as List).length}',
            ].join(' · '),
          ),
          trailing: PopupMenuButton<String>(
            onSelected: (a) => menu(context, a, i),
            itemBuilder: (_) => [
              const PopupMenuItem(
                value: 'insert',
                child: Text('Вставить перед'),
              ),
              if (record != null) ...const [
                PopupMenuItem(value: 'after', child: Text('Записать после')),
                PopupMenuItem(
                  value: 'redo',
                  child: Text('Перезаписать с этого шага'),
                ),
              ],
              const PopupMenuItem(value: 'copy', child: Text('Дублировать')),
              const PopupMenuItem(value: 'delete', child: Text('Удалить')),
            ],
          ),
          onTap: () async {
            await Navigator.push(
              context,
              MaterialPageRoute<void>(
                builder: (_) => StepPage(s, recordFork: recordFork),
              ),
            );
            changed();
          },
        ),
    ],
  );
}

const branchThen = {
  'continue': 'Продолжить сценарий',
  'skip': 'Пропустить текущий шаг',
  'fail': 'Ошибка аккаунта',
  'ask': 'Позвать человека',
};

/// "If this is on screen, do that": ads, error windows, other ways.
class BranchList extends StatelessWidget {
  const BranchList(this.branches, this.changed, {super.key});

  final List<Json> branches;
  final VoidCallback changed;

  Future<void> open(BuildContext context, Json b) async {
    await Navigator.push(
      context,
      MaterialPageRoute<void>(builder: (_) => BranchPage(b)),
    );
    changed();
  }

  @override
  Widget build(BuildContext context) => Column(
    children: [
      for (final b in branches)
        ListTile(
          leading: Icon(
            b['source'] == 'ai' ? Icons.smart_toy : Icons.alt_route,
          ),
          title: Text('${b['name'] ?? 'Обход'}'),
          subtitle: Text(branchThen[b['then']] ?? branchThen['continue']!),
          trailing: IconButton(
            tooltip: 'Удалить',
            icon: const Icon(Icons.delete_outline),
            onPressed: () {
              branches.remove(b);
              changed();
            },
          ),
          onTap: () => open(context, b),
        ),
      TextButton.icon(
        onPressed: () {
          final b = <String, dynamic>{
            'id': newId(),
            'name': 'Обход ${branches.length + 1}',
            'steps': [],
            'then': 'continue',
          };
          branches.add(b);
          open(context, b);
        },
        icon: const Icon(Icons.add),
        label: const Text('Добавить обход'),
      ),
    ],
  );
}

class BranchPage extends StatefulWidget {
  const BranchPage(this.branch, {super.key});

  final Json branch;

  @override
  State<BranchPage> createState() => _BranchPageState();
}

class _BranchPageState extends State<BranchPage> {
  void changed() => setState(() {});

  String shot = '';

  @override
  void initState() {
    super.initState();
    // A recorded window keeps the whole screen with its first step.
    final steps = widget.branch['steps'] as List?;
    if (steps == null || steps.isEmpty) return;
    Bridge.call<String>('stepShot', (steps.first as Map)['id']).then((path) {
      if (mounted) setState(() => shot = path ?? '');
    });
  }

  @override
  Widget build(BuildContext context) {
    final b = widget.branch;
    return Scaffold(
      appBar: AppBar(title: const Text('Обход')),
      body: SafeArea(
        child: ListView(
          padding: const EdgeInsets.all(12),
          children: [
            Field(b, 'name', 'Название'),
            const Text('Если на экране:'),
            TargetEditor(b, changed, shot: shot),
            const Text('то выполнить:'),
            StepList(listOf(b, 'steps'), changed),
            Choice('а затем', '${b['then'] ?? 'continue'}', branchThen, (v) {
              b['then'] = v;
              changed();
            }),
            Field(b, 'message', 'Сообщение в отчёт (для ошибки)'),
          ],
        ),
      ),
    );
  }
}
