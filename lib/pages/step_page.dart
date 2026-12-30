import 'dart:io';

import 'package:flutter/material.dart';

import '../bridge.dart';
import 'picker.dart';
import 'step_list.dart';

/// Sets a tap, hold or swipe of the step from a screenshot.
Future<bool> pickGesture(BuildContext context, Json step) async {
  final kind = await choose(context, 'Жест', {
    60: 'Нажатие',
    1000: 'Долгое нажатие 1 с',
    500: 'Свайп (проведите по снимку)',
    3000: 'Свайп с удержанием 3 с (джойстик)',
  });
  if (kind == null || !context.mounted) return false;
  final p = await pickOnShot(context, 'Укажите место');
  if (p == null) return false;
  final a = p.point(p.from);
  final swipe = kind == 500 || kind == 3000;
  final b = swipe ? p.point(p.to) : a;
  step['strokes'] = [
    [
      [...a, 0],
      if (kind == 3000) [...b, 200],
      [...b, kind],
    ],
  ];
  step['screen'] = p.screen;
  return true;
}

const targetModes = {
  'point': 'Не ждать, жать в точку',
  'image': 'Ждать картинку кнопки',
  'text': 'Ждать текст (латиница и цифры)',
  'element': 'Ждать элемент Android',
  'color': 'Ждать цвет в точке',
};

/// Edits what must be on screen. [owner] is a step or a branch.
class TargetEditor extends StatelessWidget {
  const TargetEditor(
    this.owner,
    this.changed, {
    super.key,
    this.slot = 'target',
    this.label = 'Ожидание',
    this.shot = '',
  });

  /// The whole screen saved for this step, if any.
  final String shot;

  final String slot;
  final String label;

  final Json owner;
  final VoidCallback changed;

  Future<void> pickImage(BuildContext context, Json target) async {
    final at = target['rect'] as List?;
    final p = await pickOnShot(
      context,
      'Обведите кнопку',
      first: shot,
      mark: at == null
          ? null
          : Rect.fromLTWH(
              (at[0] as num).toDouble(),
              (at[1] as num).toDouble(),
              (at[2] as num).toDouble(),
              (at[3] as num).toDouble(),
            ),
    );
    if (p == null) return;
    final r = p.rect;
    final cut = await Bridge.map('crop', {
      'path': p.path,
      'rect': [r.left, r.top, r.width, r.height].map((v) => v.round()).toList(),
      'screen': p.screen,
    });
    target.addAll(cut);
    changed();
  }

  Future<void> pickColor(BuildContext context, Json target) async {
    final p = await pickOnShot(context, 'Нажмите на точку, цвет которой ждать');
    if (p == null) return;
    target.addAll(
      await Bridge.map('pixel', {
        'path': p.path,
        'at': [p.from.dx.round(), p.from.dy.round()],
        'screen': p.screen,
      }),
    );
    target['threshold'] = 0.88;
    changed();
  }

  @override
  Widget build(BuildContext context) {
    final t = owner[slot] as Json?;
    final mode = '${t?['mode'] ?? 'point'}';
    final image = '${t?['image'] ?? ''}';
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Choice(label, mode, targetModes, (v) {
          owner[slot] = v == 'point' ? null : {...?t, 'mode': v};
          changed();
        }),
        if (t != null && mode == 'image') ...[
          if (image.isNotEmpty)
            InkWell(
              onTap: () => pickImage(context, t),
              child: Image.file(
                File(image),
                height: 80,
                errorBuilder: (_, _, _) => const Text('Картинка удалена'),
              ),
            ),
          OutlinedButton(
            onPressed: () => pickImage(context, t),
            child: const Text('Выбрать кнопку на снимке'),
          ),
          SwitchListTile(
            title: const Text('Искать по всему экрану'),
            value: t['anywhere'] != false,
            onChanged: (v) {
              t['anywhere'] = v;
              changed();
            },
          ),
          Text(
            'Точность: ${((t['threshold'] ?? 0.85) as num).toStringAsFixed(2)}',
          ),
          Slider(
            min: 0.6,
            max: 0.98,
            value: ((t['threshold'] ?? 0.85) as num).toDouble().clamp(
              0.6,
              0.98,
            ),
            onChanged: (v) {
              t['threshold'] = v;
              changed();
            },
          ),
        ],
        if (t != null && mode == 'color') ...[
          if (t['rect'] != null)
            ListTile(
              leading: ColoredBox(
                color: Color(0xFF000000 | (t['color'] as int? ?? 0)),
                child: const SizedBox.square(dimension: 40),
              ),
              title: Text(
                'Точка ${(t['rect'] as List)[0]}, ${(t['rect'] as List)[1]}',
              ),
            ),
          OutlinedButton(
            onPressed: () => pickColor(context, t),
            child: const Text('Выбрать точку и цвет на снимке'),
          ),
          Slider(
            min: 0.7,
            max: 0.98,
            value: ((t['threshold'] ?? 0.88) as num).toDouble().clamp(
              0.7,
              0.98,
            ),
            onChanged: (v) {
              t['threshold'] = v;
              changed();
            },
          ),
          const Text('Чем правее, тем точнее должен совпадать цвет.'),
        ],
        if (t != null && mode == 'text') Field(t, 'text', 'Текст на кнопке'),
        if (t != null && mode == 'element') ...[
          Field(t, 'nodeText', 'Текст элемента'),
          Field(t, 'nodeId', 'ID элемента'),
        ],
      ],
    );
  }
}

class StepPage extends StatefulWidget {
  const StepPage(this.step, {super.key, this.recordFork});

  final void Function(String section, int index, bool replace)? recordFork;

  final Json step;

  @override
  State<StepPage> createState() => _StepPageState();
}

class _StepPageState extends State<StepPage> {
  void changed() => setState(() {});

  String shot = '';

  @override
  void initState() {
    super.initState();
    Bridge.call<String>('stepShot', widget.step['id']).then((path) {
      if (mounted) setState(() => shot = path ?? '');
    });
  }

  List<Widget> path(String key, String title) {
    final record = widget.recordFork;
    return [
      const Divider(),
      Text(title, style: const TextStyle(fontWeight: FontWeight.bold)),
      StepList(
        listOf(widget.step, key),
        changed,
        recordFork: record,
        record: record == null
            ? null
            : (i, {replace = false}) =>
                  record('if:${widget.step['id']}:$key', i, replace),
      ),
    ];
  }

  Widget toggle(String key, String title) => SwitchListTile(
    title: Text(title),
    value: widget.step[key] == true,
    onChanged: (v) {
      widget.step[key] = v;
      changed();
    },
  );

  @override
  Widget build(BuildContext context) {
    final s = widget.step;
    final type = '${s['type']}';
    final waits = type == 'gesture' || type == 'text' || type == 'waitFor';
    return Scaffold(
      appBar: AppBar(title: Text(stepTypes[type] ?? type)),
      body: SafeArea(
        child: ListView(
          padding: const EdgeInsets.all(12),
          children: [
            Field(s, 'name', 'Название'),
            if (shot.isNotEmpty) ...[
              const Text('Экран этого шага (нажмите, чтобы приблизить):'),
              InkWell(
                onTap: () => showDialog<void>(
                  context: context,
                  builder: (_) => Dialog(
                    insetPadding: const EdgeInsets.all(8),
                    child: InteractiveViewer(
                      maxScale: 8,
                      child: Image.file(File(shot)),
                    ),
                  ),
                ),
                child: Image.file(
                  File(shot),
                  height: 150,
                  cacheHeight: 300,
                  errorBuilder: (_, _, _) => const Text('Снимок удалён'),
                ),
              ),
            ],
            Field(
              s,
              'delayMs',
              type == 'wait' ? 'Пауза, мс' : 'Задержка перед шагом, мс',
              number: true,
              fallback: 0,
            ),
            Field(
              s,
              'afterMs',
              'Пауза после шага, мс (3000 = 3 секунды)',
              number: true,
              fallback: 0,
            ),
            if (type == 'waitGone') ...[
              const Text(
                'Шаг ждёт, пока загрузка пройдёт: пропадёт её признак или появится следующая кнопка. '
                'Когда лимит вышел, сценарий идёт дальше.',
              ),
              TargetEditor(s, changed, label: 'Признак загрузки', shot: shot),
              SwitchListTile(
                title: const Text('Узнавать загрузку и по всему экрану'),
                subtitle: const Text(
                  'Сравнивать со снимком этого шага. Выключите, если загрузка — маленький значок поверх игры.',
                ),
                value: s['screenLike'] != false,
                onChanged: (v) {
                  s['screenLike'] = v;
                  changed();
                },
              ),
              Field(
                s,
                'appearSec',
                'Сколько ждать начала загрузки, сек (0 — 8)',
                number: true,
                fallback: 0,
              ),
              Field(
                s,
                'timeoutSec',
                'Лимит загрузки, сек (0 — 120)',
                number: true,
                fallback: 0,
              ),
              Choice(
                'Когда лимит вышел',
                '${s['onTimeout'] ?? 'default'}',
                const {
                  'default': 'Идти к следующему шагу',
                  'ask': 'Позвать человека',
                  'fail': 'Ошибка аккаунта',
                },
                (v) {
                  s['onTimeout'] = v;
                  changed();
                },
              ),
            ],
            if (type == 'if') ...[
              TargetEditor(s, changed, label: 'Если на экране', shot: shot),
              TargetEditor(
                s,
                changed,
                slot: 'other',
                label: 'Признак пути «иначе» (необязательно)',
                shot: shot,
              ),
              Field(
                s,
                'timeoutSec',
                'Сколько смотреть, сек',
                number: true,
                fallback: 0,
                hint: '0 — 5 секунд, а с двумя признаками до первого из них',
              ),
              ...path('yes', 'Тогда (путь «да»)'),
              ...path('no', 'Иначе'),
              const Divider(),
              const Text(
                'После любого из путей сценарий идёт дальше по общим шагам.',
              ),
            ],
            if (type == 'text')
              Field(
                s,
                'value',
                'Текст',
                hint: '{login} и {password} заменяются данными аккаунта',
              ),
            if (type == 'gesture' || type == 'text')
              OutlinedButton(
                onPressed: () async {
                  if (await pickGesture(context, s)) changed();
                },
                child: Text(
                  type == 'text'
                      ? 'Нажать на поле перед вводом (выбрать)'
                      : 'Изменить жест',
                ),
              ),
            if (waits) ...[
              TargetEditor(s, changed, shot: shot),
              if (type == 'gesture' && s['target'] != null)
                toggle('soft', 'Выполнить, даже если картинка не найдена'),
              Field(
                s,
                'timeoutSec',
                'Ждать не дольше, сек (0 — как в сценарии)',
                number: true,
                fallback: 0,
              ),
              Choice(
                'Если не дождались',
                '${s['onTimeout'] ?? 'default'}',
                const {
                  'default': 'ИИ, иначе как в сценарии',
                  'ai': 'Спросить ИИ',
                  'ask': 'Позвать человека',
                  'skip': 'Пропустить шаг',
                  'fail': 'Ошибка аккаунта',
                },
                (v) {
                  s['onTimeout'] = v;
                  changed();
                },
              ),
            ],
            if (waits || type == 'waitGone' || type == 'if')
              Choice(
                'Как часто смотреть на экран',
                '${s['checkMs'] ?? 0}',
                const {
                  '0': 'Автоматически',
                  '150': 'Очень часто (0,15 с), больше нагрузка',
                  '400': 'Часто (0,4 с)',
                  '1000': 'Раз в секунду',
                  '2000': 'Раз в 2 секунды',
                  '5000': 'Раз в 5 секунд, меньше нагрузка',
                },
                (v) {
                  s['checkMs'] = int.parse(v);
                  changed();
                },
              ),
            if (type == 'gesture') ...[
              Field(s, 'repeat', 'Повторить раз', number: true, fallback: 1),
              Field(
                s,
                'intervalMs',
                'Интервал повторов, мс',
                number: true,
                fallback: 400,
              ),
              toggle('untilNext', 'Жать, пока не появится следующая кнопка'),
              toggle('retap', 'Нажать ещё раз, если ничего не изменилось'),
            ],
            if (waits) ...[
              const Divider(),
              const Text('Обходные пути этого шага'),
              BranchList(listOf(s, 'branches'), changed),
            ],
          ],
        ),
      ),
    );
  }
}
