import 'package:flutter/material.dart';

import '../bridge.dart';
import 'step_list.dart';

class ScenarioPage extends StatefulWidget {
  const ScenarioPage(this.id, {super.key});

  final String id;

  @override
  State<ScenarioPage> createState() => _ScenarioPageState();
}

class _ScenarioPageState extends State<ScenarioPage>
    with WidgetsBindingObserver {
  Json? scenario;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    load();
  }

  @override
  void dispose() {
    save();
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  /// Recording and the AI change the file while the app is in the background.
  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed &&
        (ModalRoute.of(context)?.isCurrent ?? false)) {
      load();
    } else if (state == AppLifecycleState.paused) {
      save();
    }
  }

  String saved = '';

  Future<void> load() async {
    final all = await Bridge.scenarios();
    if (!mounted) return;
    setState(() {
      scenario = all.firstWhere((s) => s['id'] == widget.id);
      saved = '$scenario';
    });
  }

  /// Writes only real edits, so a newer file from recording is not overwritten.
  Future<void> save() async {
    final s = scenario;
    if (s == null || '$s' == saved) return;
    saved = '$s';
    await Bridge.save(s);
  }

  void changed() {
    setState(() {});
    save();
  }

  Future<void> record(String section, int index, bool replace) async {
    // Close step pages first: they would keep the steps as they were before recording.
    final page = ModalRoute.of(context);
    Navigator.popUntil(context, (route) => route == page);
    await save();
    await Bridge.setPrefs({
      'selected': widget.id,
      'recordSection': section,
      'recordAt': index,
      'recordReplace': replace,
    });
    final shown = await Bridge.call<bool>('showPanel') ?? false;
    if (!mounted) return;
    if (!shown) {
      toast(context, 'Включите службу нажатий на вкладке «Старт»');
      return;
    }
    toast(context, 'Откройте игру и нажмите «● Запись»');
    await Bridge.call('minimize');
  }

  Widget page(List<Widget> children) =>
      ListView(padding: const EdgeInsets.all(8), children: children);

  @override
  Widget build(BuildContext context) {
    final s = scenario;
    if (s == null) {
      return const Scaffold(body: Center(child: CircularProgressIndicator()));
    }
    return DefaultTabController(
      length: 4,
      child: Scaffold(
        appBar: AppBar(
          title: Text('${s['name']}'),
          bottom: const TabBar(
            isScrollable: true,
            tabs: [
              Tab(text: 'Шаги'),
              Tab(text: 'Выход'),
              Tab(text: 'Реклама и ошибки'),
              Tab(text: 'Настройки'),
            ],
          ),
        ),
        body: SafeArea(
          child: TabBarView(
            children: [
              page([
                StepList(
                  listOf(s, 'steps'),
                  changed,
                  record: (i, {replace = false}) => record('steps', i, replace),
                  recordFork: record,
                ),
              ]),
              page([
                const Text(
                  'Выполняется после каждого аккаунта: выход к экрану входа.',
                ),
                StepList(
                  listOf(s, 'resetSteps'),
                  changed,
                  record: (i, {replace = false}) => record('reset', i, replace),
                  recordFork: record,
                ),
              ]),
              page([
                const Text('Проверяется во время всего сценария.'),
                BranchList(listOf(s, 'popups'), changed),
              ]),
              page([
                Field(s, 'name', 'Название', onChanged: save),
                Field(
                  s,
                  'timeoutSec',
                  'Сколько ждать кнопку, сек',
                  number: true,
                  fallback: 60,
                  onChanged: save,
                ),
                Choice(
                  'Если ничего не помогло',
                  '${s['onError']}',
                  const {
                    'next': 'Записать ошибку, следующий аккаунт',
                    'ask': 'Позвать человека',
                  },
                  (v) {
                    s['onError'] = v;
                    changed();
                  },
                ),
                SwitchListTile(
                  title: const Text('Самому закрывать окна'),
                  subtitle: const Text(
                    'Если кнопки долго нет: ищет «Close», «Skip», «Закрыть»',
                  ),
                  value: s['autoClose'] != false,
                  onChanged: (v) {
                    s['autoClose'] = v;
                    changed();
                  },
                ),
                SwitchListTile(
                  title: const Text('Использовать ИИ Gemini'),
                  value: s['useAi'] != false,
                  onChanged: (v) {
                    s['useAi'] = v;
                    changed();
                  },
                ),
                Field(
                  s,
                  'goal',
                  'Цель сценария для ИИ',
                  hint:
                      'Например: войти в аккаунт, добыть в шахте, дойти до сундука и забрать монеты. Названия шагов ИИ тоже читает.',
                  onChanged: save,
                ),
                Field(
                  s,
                  'aiAfterSec',
                  'Звать ИИ, если кнопки нет столько секунд',
                  number: true,
                  fallback: 15,
                  onChanged: save,
                ),
                Field(
                  s,
                  'aiActions',
                  'Сколько действий ИИ может сделать на одном шаге',
                  number: true,
                  fallback: 6,
                  onChanged: save,
                ),
              ]),
            ],
          ),
        ),
      ),
    );
  }
}
