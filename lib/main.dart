import 'package:flutter/material.dart';

import 'pages/home_tab.dart';
import 'pages/other_tabs.dart';

void main() => runApp(const MacroPilotApp());

class MacroPilotApp extends StatelessWidget {
  const MacroPilotApp({super.key});

  @override
  Widget build(BuildContext context) => MaterialApp(
    title: 'MacroPilot AI',
    debugShowCheckedModeBanner: false,
    theme: ThemeData(colorSchemeSeed: const Color(0xFF3949AB)),
    home: const Shell(),
  );
}

class Shell extends StatefulWidget {
  const Shell({super.key});

  @override
  State<Shell> createState() => _ShellState();
}

class _ShellState extends State<Shell> {
  int tab = 0;

  static const titles = [
    'Старт',
    'Сценарии',
    'Аккаунты',
    'Отчёты',
    'Настройки',
  ];

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(title: Text(titles[tab])),
    body: SafeArea(
      child: const [
        HomeTab(),
        ScenariosTab(),
        AccountsTab(),
        ReportsTab(),
        SettingsTab(),
      ][tab],
    ),
    bottomNavigationBar: NavigationBar(
      selectedIndex: tab,
      onDestinationSelected: (i) => setState(() => tab = i),
      destinations: [
        for (final (i, icon) in const [
          Icons.play_circle,
          Icons.account_tree,
          Icons.people,
          Icons.assignment,
          Icons.settings,
        ].indexed)
          NavigationDestination(icon: Icon(icon), label: titles[i]),
      ],
    ),
  );
}
