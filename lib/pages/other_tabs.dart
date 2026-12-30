import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../accounts.dart';
import '../bridge.dart';
import 'scenario_page.dart';

class ScenariosTab extends StatefulWidget {
  const ScenariosTab({super.key});

  @override
  State<ScenariosTab> createState() => _ScenariosTabState();
}

class _ScenariosTabState extends State<ScenariosTab> {
  List<Json> list = [];
  String selected = '';

  @override
  void initState() {
    super.initState();
    load();
  }

  Future<void> load() async {
    final l = await Bridge.scenarios();
    final p = await Bridge.prefs();
    if (!mounted) return;
    setState(() {
      list = l;
      selected = '${p['selected'] ?? (l.isEmpty ? '' : l.first['id'])}';
    });
  }

  Future<void> select(String id) async {
    await Bridge.setPrefs({'selected': id});
    await load();
  }

  Future<void> add() async {
    final name = await askText(context, 'Название сценария', 'Автошахта');
    if (name == null || name.isEmpty) return;
    final s = newScenario(name);
    await Bridge.save(s);
    await select('${s['id']}');
  }

  Future<void> menu(String action, Json s) async {
    if (action == 'copy') {
      await Bridge.save({...s, 'id': newId(), 'name': '${s['name']} (копия)'});
    } else if (action == 'delete') {
      final ok = await choose(context, 'Удалить «${s['name']}»?', {
        true: 'Удалить',
        false: 'Отмена',
      });
      if (ok == true) await Bridge.call('delete', s['id']);
    }
    await load();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
    floatingActionButton: FloatingActionButton.extended(
      onPressed: add,
      icon: const Icon(Icons.add),
      label: const Text('Сценарий'),
    ),
    body: list.isEmpty
        ? const Center(child: Text('Создайте первый сценарий'))
        : ListView(
            children: [
              for (final s in list)
                ListTile(
                  leading: IconButton(
                    tooltip: 'Запускать этот',
                    icon: Icon(
                      s['id'] == selected
                          ? Icons.radio_button_checked
                          : Icons.radio_button_off,
                    ),
                    onPressed: () => select('${s['id']}'),
                  ),
                  title: Text('${s['name']}'),
                  subtitle: Text('Шагов: ${(s['steps'] as List).length}'),
                  trailing: PopupMenuButton<String>(
                    onSelected: (a) => menu(a, s),
                    itemBuilder: (_) => const [
                      PopupMenuItem(value: 'copy', child: Text('Копировать')),
                      PopupMenuItem(value: 'delete', child: Text('Удалить')),
                    ],
                  ),
                  onTap: () async {
                    await Bridge.setPrefs({'selected': s['id']});
                    if (!context.mounted) return;
                    await Navigator.push(
                      context,
                      MaterialPageRoute<void>(
                        builder: (_) => ScenarioPage('${s['id']}'),
                      ),
                    );
                    await load();
                  },
                ),
            ],
          ),
  );
}

class AccountsTab extends StatefulWidget {
  const AccountsTab({super.key});

  @override
  State<AccountsTab> createState() => _AccountsTabState();
}

class _AccountsTabState extends State<AccountsTab> {
  List<Json> accounts = [];
  bool skipDone = false;
  Json collected = {};
  String scenario = '';
  bool visible = false;

  @override
  void initState() {
    super.initState();
    load();
  }

  Future<void> load() async {
    final p = await Bridge.prefs();
    var id = '${p['selected'] ?? ''}';
    if (id.isEmpty) {
      final all = await Bridge.scenarios();
      if (all.isNotEmpty) id = '${all.first['id']}';
    }
    if (!mounted) return;
    setState(() {
      scenario = id;
      collected = jsonDecode('${p['collected'] ?? '{}'}') as Json;
      accounts = [
        for (final a in jsonDecode('${p['accounts'] ?? '[]'}') as List)
          a as Json,
      ];
      skipDone = p['skipDone'] == true;
    });
  }

  Future<void> store() async {
    setState(() {});
    await Bridge.setPrefs({'accounts': jsonEncode(accounts)});
  }

  /// When the account was collected, if less than 12 hours ago.
  DateTime? collectedAt(Object? login) {
    final at = collected['$scenario/$login'];
    if (at is! int) return null;
    final time = DateTime.fromMillisecondsSinceEpoch(at);
    return DateTime.now().difference(time) < const Duration(hours: 12)
        ? time
        : null;
  }

  Future<void> forget(Object? login) async {
    setState(() => collected.remove('$scenario/$login'));
    await Bridge.setPrefs({'collected': jsonEncode(collected)});
  }

  String clock(DateTime t) => t.toString().substring(11, 16);

  void addAll(List<Map<String, String>> added) {
    for (final a in added) {
      final i = accounts.indexWhere((x) => x['login'] == a['login']);
      if (i < 0) {
        accounts.add({...a});
      } else {
        accounts[i] = {...a};
      }
    }
    store();
  }

  Future<bool> form(String title, List<Widget> fields) async =>
      await showDialog<bool>(
        context: context,
        builder: (context) => AlertDialog(
          title: Text(title),
          content: SingleChildScrollView(
            child: Column(mainAxisSize: MainAxisSize.min, children: fields),
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(context, false),
              child: const Text('Отмена'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(context, true),
              child: const Text('Добавить'),
            ),
          ],
        ),
      ) ??
      false;

  Future<void> range() async {
    final d = <String, dynamic>{};
    final ok = await form('Диапазон логинов', [
      Field(d, 'first', 'Первый (qwertybg1)'),
      Field(d, 'last', 'Последний (qwertybg25)'),
      Field(d, 'password', 'Общий пароль'),
    ]);
    if (!ok || !mounted) return;
    final logins = loginRange('${d['first'] ?? ''}', '${d['last'] ?? ''}');
    if (logins.isEmpty) {
      toast(context, 'Проверьте логины: общее начало и число в конце');
      return;
    }
    addAll([
      for (final l in logins)
        {'login': l, 'password': '${d['password'] ?? ''}'},
    ]);
    toast(context, 'Добавлено: ${logins.length}');
  }

  Future<void> lines() async {
    final d = <String, dynamic>{};
    final ok = await form('Списком', [
      TextField(
        maxLines: 6,
        decoration: const InputDecoration(
          hintText: 'логин пароль\nлогин:пароль',
        ),
        onChanged: (v) => d['text'] = v,
      ),
      Field(d, 'password', 'Пароль, если в строке его нет'),
    ]);
    if (ok) {
      addAll(parseAccountLines('${d['text'] ?? ''}', '${d['password'] ?? ''}'));
    }
  }

  @override
  Widget build(BuildContext context) => ListView(
    padding: const EdgeInsets.all(8),
    children: [
      Wrap(
        spacing: 8,
        children: [
          FilledButton(onPressed: range, child: const Text('Диапазон')),
          FilledButton.tonal(onPressed: lines, child: const Text('Списком')),
          OutlinedButton(
            onPressed: () {
              accounts.clear();
              store();
            },
            child: const Text('Очистить'),
          ),
          IconButton(
            tooltip: 'Показать пароли',
            onPressed: () => setState(() => visible = !visible),
            icon: Icon(visible ? Icons.visibility_off : Icons.visibility),
          ),
        ],
      ),
      SwitchListTile(
        title: const Text('Пропускать собранные'),
        subtitle: const Text('Отметка «собрано» снимается через 12 часов'),
        value: skipDone,
        onChanged: (v) async {
          setState(() => skipDone = v);
          await Bridge.setPrefs({'skipDone': v});
        },
      ),
      Text('Аккаунтов: ${accounts.length}'),
      for (final a in accounts)
        ListTile(
          dense: true,
          leading: collectedAt(a['login']) == null
              ? const Icon(Icons.radio_button_unchecked)
              : IconButton(
                  tooltip: 'Снять отметку «собрано»',
                  icon: const Icon(Icons.check_circle, color: Colors.green),
                  onPressed: () => forget(a['login']),
                ),
          title: Text('${a['login']}'),
          subtitle: Text(
            [
              visible ? '${a['password']}' : '••••••',
              if (collectedAt(a['login']) case final t?)
                'собрано в ${clock(t)}, до ${clock(t.add(const Duration(hours: 12)))}',
            ].join(' · '),
          ),
          trailing: IconButton(
            tooltip: 'Удалить',
            icon: const Icon(Icons.close),
            onPressed: () {
              accounts.remove(a);
              store();
            },
          ),
        ),
    ],
  );
}

const statusNames = {
  'success': 'Собрано',
  'failed': 'Ошибка',
  'unchecked': 'Без проверки',
  'pending': 'Не выполнен',
};

String reportTime(Json r) => DateTime.fromMillisecondsSinceEpoch(
  r['time'] as int,
).toString().substring(0, 16);

String reportText(Json r) => [
  '${r['scenario']} — ${reportTime(r)}',
  for (final a in r['results'] as List)
    '${a['login']}: ${statusNames[a['status']]}'
        '${a['coinsBefore'] != null ? ' (${a['coinsBefore']} → ${a['coinsAfter'] ?? '?'})' : ''}'
        '${'${a['reason'] ?? ''}'.isEmpty ? '' : ' — ${a['reason']}'}',
].join('\n');

class ReportsTab extends StatefulWidget {
  const ReportsTab({super.key});

  @override
  State<ReportsTab> createState() => _ReportsTabState();
}

class _ReportsTabState extends State<ReportsTab> {
  List<Json> reports = [];

  @override
  void initState() {
    super.initState();
    load();
  }

  Future<void> load() async {
    final r = await Bridge.jsonList('reports');
    if (mounted) setState(() => reports = r);
  }

  @override
  Widget build(BuildContext context) => RefreshIndicator(
    onRefresh: load,
    child: ListView(
      children: [
        if (reports.isEmpty)
          const ListTile(title: Text('Запусков ещё не было')),
        for (final (i, r) in reports.indexed)
          ExpansionTile(
            initiallyExpanded: i == 0,
            title: Text('${r['scenario']} — ${reportTime(r)}'),
            subtitle: Text(
              'Собрано ${(r['results'] as List).where((a) => a['status'] == 'success').length} '
              'из ${(r['results'] as List).length}',
            ),
            children: [
              TextButton.icon(
                onPressed: () async {
                  await Clipboard.setData(ClipboardData(text: reportText(r)));
                  if (context.mounted) toast(context, 'Отчёт скопирован');
                },
                icon: const Icon(Icons.copy),
                label: const Text('Копировать'),
              ),
              for (final a in r['results'] as List)
                ListTile(
                  leading: Icon(
                    a['status'] == 'success'
                        ? Icons.check_circle
                        : Icons.error_outline,
                    color: a['status'] == 'success' ? Colors.green : Colors.red,
                  ),
                  title: Text('${a['login']} — ${statusNames[a['status']]}'),
                  subtitle: Text(
                    [
                      if (a['coinsBefore'] != null)
                        '${a['coinsBefore']} → ${a['coinsAfter'] ?? '?'}',
                      '${a['reason'] ?? ''}',
                    ].where((s) => s.isNotEmpty).join('\n'),
                  ),
                  trailing: '${a['screenshot'] ?? ''}'.isEmpty
                      ? null
                      : const Icon(Icons.image),
                  onTap: '${a['screenshot'] ?? ''}'.isEmpty
                      ? null
                      : () => showDialog<void>(
                          context: context,
                          builder: (_) => Dialog(
                            child: InteractiveViewer(
                              child: Image.file(
                                File('${a['screenshot']}'),
                                errorBuilder: (_, _, _) =>
                                    const Text('Снимок удалён'),
                              ),
                            ),
                          ),
                        ),
                ),
            ],
          ),
      ],
    ),
  );
}

class SettingsTab extends StatefulWidget {
  const SettingsTab({super.key});

  @override
  State<SettingsTab> createState() => _SettingsTabState();
}

class _SettingsTabState extends State<SettingsTab> {
  Json? prefs;

  @override
  void initState() {
    super.initState();
    Bridge.prefs().then((p) {
      if (mounted) setState(() => prefs = p);
    });
  }

  void store() => Bridge.setPrefs({
    for (final k in [
      'geminiKey',
      'geminiModel',
      'aiHint',
      'askMinutes',
      'log',
      'btnAppear',
      'btnPause',
      'btnSmart',
    ])
      if (prefs![k] != null) k: prefs![k],
  });

  Future<void> file(String method) async {
    final message = await Bridge.call<String>(method);
    final p = await Bridge.prefs();
    if (!mounted) return;
    setState(() => prefs = p);
    toast(context, message ?? 'Отменено');
  }

  @override
  Widget build(BuildContext context) {
    final p = prefs;
    if (p == null) return const Center(child: CircularProgressIndicator());
    return ListView(
      padding: const EdgeInsets.all(12),
      children: [
        Field(p, 'geminiKey', 'API-ключ Gemini', onChanged: store),
        Choice(
          'Модель',
          '${p['geminiModel'] ?? 'gemini-3.5-flash-lite'}',
          const {
            'gemini-3.5-flash-lite': 'Gemini 3.5 Flash-Lite',
            'gemini-3.1-flash-lite': 'Gemini 3.1 Flash-Lite',
          },
          (v) {
            p['geminiModel'] = v;
            store();
          },
        ),
        Field(
          p,
          'aiHint',
          'Подсказка для ИИ',
          hint: 'Например: рекламу закрывать крестиком справа сверху',
          onChanged: store,
        ),
        Field(
          p,
          'askMinutes',
          'Ждать ответа человека, минут',
          number: true,
          fallback: 10,
          onChanged: store,
        ),
        const Text(
          'ИИ вызывается только при сбое. Ему отправляется снимок экрана игры. '
          'Ключ и пароли хранятся только на телефоне, без шифрования.',
        ),
        const Divider(),
        const Text('Дополнительные кнопки на панели записи'),
        for (final (key, title, about) in const [
          (
            'btnAppear',
            'Ждать появл.',
            'Обвести то, чего надо дождаться, ничего не нажимая',
          ),
          ('btnPause', 'Ждать 3с', 'Добавить простую паузу 3 секунды'),
          (
            'btnSmart',
            'Умно: да/нет',
            '«Нет» записывает нажатия без картинок, только по месту и времени',
          ),
        ])
          SwitchListTile(
            title: Text(title),
            subtitle: Text(about),
            value: p[key] == true,
            onChanged: (v) {
              setState(() => p[key] = v);
              store();
            },
          ),
        const Divider(),
        SwitchListTile(
          title: const Text('Журнал действий'),
          subtitle: const Text('Строки внизу экрана и запись в память'),
          value: p['log'] != false,
          onChanged: (v) {
            setState(() => p['log'] = v);
            store();
          },
        ),
        OutlinedButton(
          onPressed: () => Navigator.push(
            context,
            MaterialPageRoute<void>(builder: (_) => const LogPage()),
          ),
          child: const Text('Открыть журнал'),
        ),
        const Divider(),
        const Text(
          'Сценарии, картинки кнопок и аккаунты (с паролями) одним файлом. '
          'Сохраните перед удалением приложения.',
        ),
        OutlinedButton(
          onPressed: () => file('backup'),
          child: const Text('Сохранить в файл'),
        ),
        OutlinedButton(
          onPressed: () => file('restore'),
          child: const Text('Восстановить из файла'),
        ),
      ],
    );
  }
}

class LogPage extends StatefulWidget {
  const LogPage({super.key});

  @override
  State<LogPage> createState() => _LogPageState();
}

class _LogPageState extends State<LogPage> {
  String text = '';

  @override
  void initState() {
    super.initState();
    load();
  }

  Future<void> load() async {
    final log = await Bridge.call<String>('log') ?? '';
    if (mounted) setState(() => text = log);
  }

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(
      title: const Text('Журнал'),
      actions: [
        IconButton(
          tooltip: 'Копировать',
          icon: const Icon(Icons.copy),
          onPressed: () => Clipboard.setData(ClipboardData(text: text)),
        ),
        IconButton(
          tooltip: 'Очистить',
          icon: const Icon(Icons.delete_outline),
          onPressed: () async {
            await Bridge.call('clearLog');
            await load();
          },
        ),
      ],
    ),
    body: SafeArea(
      child: SingleChildScrollView(
        // The newest lines are at the bottom.
        reverse: true,
        padding: const EdgeInsets.all(8),
        child: SelectableText(text.isEmpty ? 'Пока пусто' : text),
      ),
    ),
  );
}
