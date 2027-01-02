package com.macropilotai.autoclicker

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.macropilotai.autoclicker.engine.Review
import com.macropilotai.autoclicker.engine.Stroke
import kotlin.math.abs
import kotlin.math.min

/** Floating panel, status line and recording layer. All calls except status() are on the main thread. */
class Overlay(private val service: MacroService) {
    private val manager = service.getSystemService(android.content.Context.WINDOW_SERVICE) as WindowManager
    private val main = Handler(Looper.getMainLooper())
    private var panel: View? = null
    private var recorder: RecordView? = null
    private var statusView: TextView? = null
    private var panelY = 200

    private fun params(w: Int, h: Int, flags: Int = 0) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or flags,
        PixelFormat.TRANSLUCENT
    )

    private fun drop(view: View?) {
        if (view != null) runCatching { manager.removeView(view) }
    }

    fun remove() {
        drop(panel)
        drop(recorder)
        drop(statusView)
        panel = null
        recorder = null
        statusView = null
    }

    private fun button(text: String, action: () -> Unit) = Button(service).apply {
        this.text = text
        textSize = 11f
        isAllCaps = false
        minHeight = 0
        minimumHeight = 0
        setPadding(12, 10, 12, 10)
        setOnClickListener { action() }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun show(vararg children: View) {
        drop(panel)
        val box = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xCC202124.toInt())
        }
        val p = params(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT)
        p.gravity = Gravity.TOP or Gravity.END
        p.y = panelY
        // The handle moves the panel away from game buttons.
        val handle = TextView(service).apply {
            text = if (recorder != null) "● запись · тащить" else "≡ тащить"
            textSize = 10f
            setTextColor(if (recorder != null) Color.RED else Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(8, 8, 8, 8)
        }
        var startY = 0f
        var from = 0
        handle.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_DOWN) {
                startY = e.rawY
                from = p.y
            } else if (e.action == MotionEvent.ACTION_MOVE) {
                p.y = (from + e.rawY - startY).toInt()
                panelY = p.y
                runCatching { manager.updateViewLayout(box, p) }
            }
            true
        }
        box.addView(handle)
        // Two columns when there are many buttons: a landscape screen is low.
        if (children.size > 5) {
            children.toList().chunked(2).forEach { pair ->
                box.addView(LinearLayout(service).apply { pair.forEach { addView(it) } })
            }
        } else {
            children.forEach { box.addView(it) }
        }
        manager.addView(box, p)
        panel = box
        // A place dragged to in portrait can be below the screen of a landscape game.
        box.post { keepOnScreen() }
    }

    /** Also called after the screen turns and when another window opens. */
    fun keepOnScreen() {
        recorder?.let { view ->
            val old = view.layoutParams as? WindowManager.LayoutParams ?: return@let
            val screen = CaptureService.screenSize(service)
            if (old.width != screen.x || old.height != screen.y) {
                old.width = screen.x
                old.height = screen.y
                runCatching { manager.updateViewLayout(view, old) }
            }
        }
        val view = panel ?: return
        val p = view.layoutParams as? WindowManager.LayoutParams ?: return
        val most = (CaptureService.screenSize(service).y - view.height).coerceAtLeast(0)
        val y = p.y.coerceIn(0, most)
        if (view.parent == null) {
            drop(view)
            runCatching { manager.addView(view, p) }
        } else if (y != p.y) {
            p.y = y
            panelY = y
            runCatching { manager.updateViewLayout(view, p) }
        }
    }

    private fun prefs() = service.getSharedPreferences("macro", android.content.Context.MODE_PRIVATE)

    fun showIdle() {
        closeRecorder()
        status("")
        // Remembered, so that the panel returns when the phone restarts the service.
        prefs().edit().putBoolean("panel", true).apply()
        show(
            button("▶ Пуск") { Controller.start().takeIf { it.isNotEmpty() }?.let { status(it) } },
            button("● Запись") { Controller.startRecording(false) },
            button("Снимок") { snapshot() },
            button("✕") {
                prefs().edit().putBoolean("panel", false).apply()
                remove()
            },
        )
    }

    private fun snapshot() {
        panel?.visibility = View.INVISIBLE
        status("")
        main.postDelayed({
            Controller.snapshot()
            panel?.visibility = View.VISIBLE
        }, 500)
    }

    fun showRunning() {
        closeRecorder()
        show(
            button("+ Обход") { Controller.startBypass() },
            button("■ Стоп") { Controller.stop() },
        )
    }

    /** The run is paused: taps on the screen are recorded as a way around the window. */
    fun showBypass(step: String) {
        closeRecorder()
        addRecordView()
        status("Пауза на шаге $step. Нажмите на крестик, затем выберите, откуда продолжить")
        show(
            button("✓ Продолжить") { Controller.finishRecording() },
            button("↺ Шаг назад") { Controller.finishRecording(rewind = "previous") },
            button("⏮ Сначала") { Controller.finishRecording(rewind = "start") },
            button("Отмена") { Controller.finishRecording(true) },
        )
    }

    private fun addRecordView(): RecordView {
        val view = RecordView()
        manager.addView(view, fullScreen())
        recorder = view
        return view
    }

    /** The whole display, including the navigation bar, which MATCH_PARENT leaves out. */
    private fun fullScreen(): WindowManager.LayoutParams {
        val screen = CaptureService.screenSize(service)
        return params(screen.x, screen.y).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 30) fitInsetsTypes = 0
        }
    }

    fun showReview(problem: String) {
        closeRecorder()
        val title = TextView(service).apply {
            text = problem
            setTextColor(Color.WHITE)
            maxWidth = 500
            setPadding(16, 8, 16, 8)
        }
        show(
            title,
            button("Повторить") { Controller.answer(Review.Retry) },
            button("Пропустить шаг") { Controller.answer(Review.Skip) },
            button("Спросить ИИ") { Controller.answer(Review.AskAi) },
            button("Показать самому") { Controller.startRecording(true) },
            button("Ошибка аккаунта") { Controller.answer(Review.Fail("")) },
            button("■ Стоп") { Controller.stop() },
        )
    }

    fun showRecorder() {
        closeRecorder()
        val view = addRecordView()
        lateinit var smart: Button
        smart = button(smartLabel()) {
            Controller.smart = !Controller.smart
            smart.text = smartLabel()
        }
        lateinit var pause: Button
        pause = button("Пауза записи") {
            val off = view.visibility == View.VISIBLE
            view.visibility = if (off) View.GONE else View.VISIBLE
            pause.text = if (off) "Продолжить" else "Пауза записи"
        }
        // The panel is added after the recording layer so that it stays on top.
        val on = prefs()
        show(*listOfNotNull(
            button("✓ Готово") { Controller.finishRecording() },
            button("Логин") { Controller.recordVariable("{login}") },
            button("Пароль") { Controller.recordVariable("{password}") },
            button("Конец загр.") { view.selectArea("gone") },
            button("Развилка") { view.selectArea("fork") },
            button("Необяз. клик") {
                Controller.optionalNext = true
                status("Нажмите на крестик окна, которое бывает не всегда")
            },
            button("По цвету") {
                Controller.colorNext = true
                status("Нажмите на точку: при запуске программа дождётся этого цвета и нажмёт")
            },
            button("Монеты") { view.selectArea("coins") },
            button("◁ Назад") { Controller.recordKey("back") },
            button("○ Домой") { Controller.recordKey("home") },
            button("□ Недавние") { Controller.recordKey("recents") },
            // Rarely needed buttons are switched on in the settings.
            if (on.getBoolean("btnAppear", false)) button("Ждать появл.") { view.selectArea("appear") } else null,
            if (on.getBoolean("btnPause", false)) button("Ждать 3с") { Controller.recordPause() } else null,
            if (on.getBoolean("btnSmart", false)) smart else null,
            pause,
        ).toTypedArray())
    }

    private fun smartLabel() = if (Controller.smart) "Умно: да" else "Умно: нет"

    private fun closeRecorder() {
        drop(recorder)
        recorder = null
    }

    /** True when the gesture would hit our own panel instead of the game. */
    fun covers(strokes: List<Stroke>): Boolean {
        val view = panel ?: return false
        val at = IntArray(2).also { view.getLocationOnScreen(it) }
        return strokes.any { s ->
            s.points.any { it[0] in at[0]..at[0] + view.width && it[1] in at[1]..at[1] + view.height }
        }
    }

    /** Lets gestures go through our own windows to the game. */
    fun passThrough(on: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { passThrough(on) }
            // The window manager needs a moment to apply the flag.
            Thread.sleep(120)
            return
        }
        for (view in listOfNotNull(recorder, panel)) {
            val p = view.layoutParams as? WindowManager.LayoutParams ?: continue
            p.flags = if (on) p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            else p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            runCatching { manager.updateViewLayout(view, p) }
        }
    }

    fun status(text: String) {
        main.post {
            if (text.isEmpty()) {
                drop(statusView)
                statusView = null
                return@post
            }
            val view = statusView ?: TextView(service).apply {
                textSize = 10f
                maxWidth = 520
                setTextColor(Color.WHITE)
                setBackgroundColor(0x99000000.toInt())
                val p = params(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
                p.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                manager.addView(this, p)
                statusView = this
            }
            view.text = text
        }
    }

    private inner class RecordView : View(service) {
        private val tracks = LinkedHashMap<Int, ArrayList<IntArray>>()
        private var startedAt = 0L
        private var area: String? = null
        private var from = IntArray(2)
        private var to = IntArray(2)
        private val paint = Paint().apply {
            color = Color.YELLOW
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }

        fun selectArea(kind: String) {
            area = kind
            status(when (kind) {
                "coins" -> "Обведите число монет"
                "gone" -> "Во время загрузки обведите то, что видно только пока она идёт (надпись, значок)"
                "fork" -> "Обведите признак: если он виден, идти по пути «да»"
                else -> "Обведите то, появления чего надо дождаться"
            })
        }

        override fun onDraw(canvas: Canvas) {
            val origin = IntArray(2).also { getLocationOnScreen(it) }
            if (area != null && from != to) {
                canvas.drawRect((min(from[0], to[0]) - origin[0]).toFloat(), (min(from[1], to[1]) - origin[1]).toFloat(),
                    (maxOf(from[0], to[0]) - origin[0]).toFloat(), (maxOf(from[1], to[1]) - origin[1]).toFloat(), paint)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            // rawX exists only for the first finger; the others use the same window offset.
            val ox = e.rawX - e.getX(0)
            val oy = e.rawY - e.getY(0)
            if (area != null) {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        from = intArrayOf(e.rawX.toInt(), e.rawY.toInt())
                        to = from
                    }
                    MotionEvent.ACTION_MOVE -> to = intArrayOf(e.rawX.toInt(), e.rawY.toInt())
                    MotionEvent.ACTION_UP -> {
                        val kind = area!!
                        area = null
                        val rect = intArrayOf(min(from[0], to[0]), min(from[1], to[1]),
                            abs(to[0] - from[0]), abs(to[1] - from[1]))
                        to = from
                        if (rect[2] > 10 && rect[3] > 10) postDelayed({ Controller.recordArea(rect, kind) }, 350)
                    }
                }
                invalidate()
                return true
            }
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                tracks.clear()
                startedAt = e.eventTime
            }
            val time = (e.eventTime - startedAt).toInt()
            fun add(i: Int, force: Boolean) {
                val list = tracks.getOrPut(e.getPointerId(i)) { ArrayList() }
                val x = (e.getX(i) + ox).toInt()
                val y = (e.getY(i) + oy).toInt()
                val last = list.lastOrNull()
                if (force || last == null || abs(x - last[0]) + abs(y - last[1]) > 8 && time - last[2] >= 16) {
                    list.add(intArrayOf(x, y, time))
                }
            }
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> add(e.actionIndex, true)
                MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) add(i, false)
                MotionEvent.ACTION_POINTER_UP -> add(e.actionIndex, true)
                MotionEvent.ACTION_UP -> {
                    add(e.actionIndex, true)
                    Controller.recordStep(tracks.values.map { Stroke(it.toList()) })
                    tracks.clear()
                }
                MotionEvent.ACTION_CANCEL -> tracks.clear()
            }
            return true
        }
    }
}
