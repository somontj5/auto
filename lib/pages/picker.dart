import 'dart:io';

import 'package:flutter/material.dart';

import '../bridge.dart';

/// A point, area or swipe chosen on a screenshot, in picture pixels.
class Picked {
  Picked(this.path, this.from, this.to, this.screen, this.scale);

  final String path;
  final Offset from;
  final Offset to;
  final List<int> screen;

  /// Screen pixels per picture pixel.
  final double scale;

  List<int> point(Offset o) => [(o.dx * scale).round(), (o.dy * scale).round()];

  Rect get rect => Rect.fromPoints(from, to);
}

Future<Picked?> pickOnShot(BuildContext context, String title) async {
  final shots = await Bridge.channel.invokeListMethod<String>('shots') ?? [];
  if (!context.mounted) return null;
  if (shots.isEmpty) {
    toast(context, 'Сначала сделайте «Снимок» на панели в игре');
    return null;
  }
  final path = await Navigator.push<String>(
    context,
    MaterialPageRoute(builder: (_) => _Shots(shots)),
  );
  if (path == null || !context.mounted) return null;
  final image = await decodeImageFromList(await File(path).readAsBytes());
  final size = Size(image.width.toDouble(), image.height.toDouble());
  image.dispose();
  if (!context.mounted) return null;
  return Navigator.push<Picked>(
    context,
    MaterialPageRoute(builder: (_) => _Pick(path, size, title)),
  );
}

class _Shots extends StatelessWidget {
  const _Shots(this.shots);

  final List<String> shots;

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(title: const Text('Выберите снимок')),
    body: GridView.count(
      crossAxisCount: 2,
      children: [
        for (final s in shots)
          InkWell(
            onTap: () => Navigator.pop(context, s),
            child: Padding(
              padding: const EdgeInsets.all(4),
              child: Image.file(File(s), cacheWidth: 300),
            ),
          ),
      ],
    ),
  );
}

class _Pick extends StatefulWidget {
  const _Pick(this.path, this.size, this.title);

  final String path;
  final Size size;
  final String title;

  @override
  State<_Pick> createState() => _PickState();
}

class _PickState extends State<_Pick> {
  Offset? from;
  Offset? to;

  void done() {
    final match = RegExp(r'_(\d+)x(\d+)_').firstMatch(widget.path);
    final screen = match == null
        ? [widget.size.width.round(), widget.size.height.round()]
        : [int.parse(match[1]!), int.parse(match[2]!)];
    Navigator.pop(
      context,
      Picked(widget.path, from!, to!, screen, screen[0] / widget.size.width),
    );
  }

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(
      title: Text(widget.title),
      actions: [
        IconButton(
          tooltip: 'Готово',
          onPressed: from == null ? null : done,
          icon: const Icon(Icons.check),
        ),
      ],
    ),
    body: SafeArea(
      child: Center(
        child: AspectRatio(
          aspectRatio: widget.size.width / widget.size.height,
          child: LayoutBuilder(
            builder: (context, box) {
              final k = widget.size.width / box.maxWidth;
              return GestureDetector(
                onPanDown: (d) =>
                    setState(() => from = to = d.localPosition * k),
                onPanUpdate: (d) => setState(() => to = d.localPosition * k),
                child: Stack(
                  fit: StackFit.expand,
                  children: [
                    Image.file(File(widget.path), fit: BoxFit.fill),
                    if (from != null)
                      CustomPaint(painter: _Mark(from!, to!, 1 / k)),
                  ],
                ),
              );
            },
          ),
        ),
      ),
    ),
  );
}

class _Mark extends CustomPainter {
  _Mark(this.from, this.to, this.k);

  final Offset from;
  final Offset to;
  final double k;

  @override
  void paint(Canvas canvas, Size size) {
    final paint = Paint()
      ..color = Colors.yellow
      ..style = PaintingStyle.stroke
      ..strokeWidth = 2;
    canvas.drawRect(Rect.fromPoints(from * k, to * k), paint);
    canvas.drawCircle(from * k, 6, paint);
    canvas.drawLine(from * k, to * k, paint);
  }

  @override
  bool shouldRepaint(_Mark old) => old.from != from || old.to != to;
}
