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

/// [first] is the screen saved for the step; [mark] a frame on it, in screen pixels.
Future<Picked?> pickOnShot(
  BuildContext context,
  String title, {
  String first = '',
  Rect? mark,
}) async {
  var path = first;
  if (path.isEmpty) {
    final shots =
        await Bridge.channel.invokeListMethod<String>('shots') ?? <String>[];
    if (!context.mounted) return null;
    if (shots.isEmpty) {
      toast(context, 'Сначала сделайте «Снимок» на панели в игре');
      return null;
    }
    path =
        await Navigator.push<String>(
          context,
          MaterialPageRoute(builder: (_) => _Shots(shots)),
        ) ??
        '';
  }
  if (path.isEmpty || !context.mounted) return null;
  final image = await decodeImageFromList(await File(path).readAsBytes());
  final size = Size(image.width.toDouble(), image.height.toDouble());
  image.dispose();
  if (!context.mounted) return null;
  final picked = await Navigator.push<Object>(
    context,
    MaterialPageRoute(
      builder: (_) => _Pick(path, size, title, mark, first.isNotEmpty),
    ),
  );
  if (picked == _other && context.mounted) {
    return pickOnShot(context, title);
  }
  return picked is Picked ? picked : null;
}

const _other = 'other';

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
  const _Pick(this.path, this.size, this.title, this.mark, this.canChange);

  final String path;
  final Size size;
  final String title;
  final Rect? mark;
  final bool canChange;

  @override
  State<_Pick> createState() => _PickState();
}

class _PickState extends State<_Pick> {
  Offset? from;
  Offset? to;
  bool move = false;

  late final List<int> screen = () {
    final match = RegExp(r'_(\d+)x(\d+)_').firstMatch(widget.path);
    return match == null
        ? [widget.size.width.round(), widget.size.height.round()]
        : [int.parse(match[1]!), int.parse(match[2]!)];
  }();

  @override
  void initState() {
    super.initState();
    final mark = widget.mark;
    if (mark != null) {
      final k = widget.size.width / screen[0];
      from = mark.topLeft * k;
      to = mark.bottomRight * k;
    }
  }

  void done() => Navigator.pop(
    context,
    Picked(widget.path, from!, to!, screen, screen[0] / widget.size.width),
  );

  /// Moves one side of the frame by [step] picture pixels.
  void nudge(Offset a, Offset b) => setState(() {
    final r = Rect.fromPoints(from!, to!);
    from = r.topLeft + a;
    to = r.bottomRight + b;
  });

  Widget button(IconData icon, String tip, Offset a, Offset b) => IconButton(
    tooltip: tip,
    visualDensity: VisualDensity.compact,
    onPressed: from == null ? null : () => nudge(a, b),
    icon: Icon(icon),
  );

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(
      title: Text(widget.title),
      actions: [
        if (widget.canChange)
          IconButton(
            tooltip: 'Другой снимок',
            onPressed: () => Navigator.pop(context, _other),
            icon: const Icon(Icons.photo_library),
          ),
        IconButton(
          tooltip: 'Готово',
          onPressed: from == null ? null : done,
          icon: const Icon(Icons.check),
        ),
      ],
    ),
    body: SafeArea(
      child: Column(
        children: [
          SegmentedButton<bool>(
            segments: const [
              ButtonSegment(value: false, label: Text('Выделять')),
              ButtonSegment(value: true, label: Text('Приближать')),
            ],
            selected: {move},
            onSelectionChanged: (v) => setState(() => move = v.first),
          ),
          Expanded(
            child: InteractiveViewer(
              maxScale: 8,
              panEnabled: move,
              scaleEnabled: move,
              child: Center(
                child: AspectRatio(
                  aspectRatio: widget.size.width / widget.size.height,
                  child: LayoutBuilder(
                    builder: (context, box) {
                      final k = widget.size.width / box.maxWidth;
                      return GestureDetector(
                        onPanDown: move
                            ? null
                            : (d) => setState(
                                () => from = to = d.localPosition * k,
                              ),
                        onPanUpdate: move
                            ? null
                            : (d) => setState(() => to = d.localPosition * k),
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
          ),
          Wrap(
            alignment: WrapAlignment.center,
            children: [
              button(
                Icons.arrow_back,
                'Левее',
                const Offset(-3, 0),
                const Offset(-3, 0),
              ),
              button(
                Icons.arrow_forward,
                'Правее',
                const Offset(3, 0),
                const Offset(3, 0),
              ),
              button(
                Icons.arrow_upward,
                'Выше',
                const Offset(0, -3),
                const Offset(0, -3),
              ),
              button(
                Icons.arrow_downward,
                'Ниже',
                const Offset(0, 3),
                const Offset(0, 3),
              ),
              button(
                Icons.zoom_out_map,
                'Рамка больше',
                const Offset(-3, -3),
                const Offset(3, 3),
              ),
              button(
                Icons.zoom_in_map,
                'Рамка меньше',
                const Offset(3, 3),
                const Offset(-3, -3),
              ),
            ],
          ),
        ],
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
