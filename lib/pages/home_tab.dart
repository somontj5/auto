import 'package:flutter/material.dart';

import '../bridge.dart';

class HomeTab extends StatefulWidget {
  const HomeTab({super.key});

  @override
  State<HomeTab> createState() => _HomeTabState();
}

class _HomeTabState extends State<HomeTab> with WidgetsBindingObserver {
  Json status = {};

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    refresh();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) refresh();
  }

  Future<void> refresh() async {
    final s = await Bridge.map('status');
    if (mounted) setState(() => status = s);
  }

  Widget item(String key, String title, String hint, VoidCallback onTap) {
    final done = status[key] == true;
    return Card(
      child: ListTile(
        leading: Icon(
          done ? Icons.check_circle : Icons.radio_button_unchecked,
          color: done ? Colors.green : Colors.orange,
        ),
        title: Text(title),
        subtitle: Text(hint),
        onTap: onTap,
      ),
    );
  }

  Future<void> showPanel() async {
    final shown = await Bridge.call<bool>('showPanel') ?? false;
    if (!mounted) return;
    if (!shown) {
      toast(context, 'Сначала включите службу в спец. возможностях');
      return;
    }
    await Bridge.call('minimize');
  }

  @override
  Widget build(BuildContext context) => ListView(
    padding: const EdgeInsets.all(12),
    children: [
      item(
        'accessibility',
        '1. Служба нажатий',
        'Спец. возможности → MacroPilot AI → включить',
        () => Bridge.call('openAccessibility'),
      ),
      item(
        'capture',
        '2. Захват экрана',
        'Нужен, чтобы находить кнопки. Выдаётся заново после перезапуска',
        () async {
          await Bridge.call('requestCapture');
          await Future<void>.delayed(const Duration(seconds: 1));
          await refresh();
        },
      ),
      item(
        'keyboardEnabled',
        '3. Включить клавиатуру MacroPilot',
        'Для ввода логина и пароля в игре',
        () => Bridge.call('openKeyboards'),
      ),
      item(
        'keyboardSelected',
        '4. Выбрать клавиатуру MacroPilot',
        'Переключите перед запуском',
        () async {
          await Bridge.call('pickKeyboard');
          await Future<void>.delayed(const Duration(seconds: 3));
          await refresh();
        },
      ),
      const SizedBox(height: 12),
      FilledButton.icon(
        onPressed: showPanel,
        icon: const Icon(Icons.open_in_new),
        label: const Text('Показать панель и перейти в игру'),
      ),
      const Padding(
        padding: EdgeInsets.all(8),
        child: Text(
          'Откройте игру и нажмите на панели «● Запись», выполните действия, '
          'затем «✓ Готово». Кнопка «▶ Пуск» повторит сценарий по всем аккаунтам.\n\n'
          'Если переключатель службы заблокирован: настройки приложения → ⋮ → '
          '«Разрешить ограниченные настройки». На MIUI отключите экономию '
          'батареи для MacroPilot AI.',
        ),
      ),
      TextButton(
        onPressed: () => Bridge.call('openAppSettings'),
        child: const Text('Настройки приложения'),
      ),
    ],
  );
}
