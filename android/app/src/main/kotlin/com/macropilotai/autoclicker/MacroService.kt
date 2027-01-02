package com.macropilotai.autoclicker

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.macropilotai.autoclicker.engine.Stroke
import com.macropilotai.autoclicker.engine.navKeyName
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

class MacroService : AccessibilityService() {
    companion object {
        @Volatile
        var instance: MacroService? = null
    }

    private val main = Handler(Looper.getMainLooper())
    var overlay: Overlay? = null
        private set

    override fun onServiceConnected() {
        instance = this
        Controller.init(this)
        overlay = Overlay(this)
        if (getSharedPreferences("macro", MODE_PRIVATE).getBoolean("panel", false)) overlay?.showIdle()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        main.postDelayed({ overlay?.keepOnScreen() }, 500)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        overlay?.keepOnScreen()
    }
    override fun onInterrupt() {}

    override fun onDestroy() {
        Controller.stop()
        overlay?.remove()
        overlay = null
        instance = null
        super.onDestroy()
    }

    /** Sends one gesture and waits until it ends. Must not be called on the main thread. */
    private fun send(gesture: GestureDescription, ms: Long): Boolean {
        val done = CountDownLatch(1)
        var ok = false
        main.post {
            val sent = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) {
                    ok = true
                    done.countDown()
                }

                override fun onCancelled(g: GestureDescription?) = done.countDown()
            }, null)
            if (!sent) done.countDown()
        }
        done.await(ms + 8000, TimeUnit.MILLISECONDS)
        return ok
    }

    private fun path(points: List<IntArray>) = Path().apply {
        moveTo(max(0, points[0][0]).toFloat(), max(0, points[0][1]).toFloat())
        if (points.size == 1) lineTo(max(0, points[0][0]).toFloat(), max(0, points[0][1]).toFloat())
        points.drop(1).forEach { lineTo(max(0, it[0]).toFloat(), max(0, it[1]).toFloat()) }
    }

    fun perform(strokes: List<Stroke>): Boolean {
        val valid = strokes.filter { it.points.isNotEmpty() }.take(10)
        if (valid.isEmpty()) return false
        val total = valid.maxOf { it.points.last()[2] }
        if (valid.size == 1 && total > 300 && Build.VERSION.SDK_INT >= 26) return timed(valid[0].points)
        val builder = GestureDescription.Builder()
        for (s in valid) {
            val start = s.points[0][2]
            val length = min(59_000, max(30, s.points.last()[2] - start))
            builder.addStroke(GestureDescription.StrokeDescription(path(s.points), start.toLong(), length.toLong()))
        }
        return send(builder.build(), total.toLong())
    }

    /** Replays one finger with the recorded speed and pauses, which matters for joysticks. */
    private fun timed(points: List<IntArray>): Boolean {
        if (Build.VERSION.SDK_INT < 26) return false
        var previous: GestureDescription.StrokeDescription? = null
        var from = points[0]
        var i = 1
        while (i < points.size) {
            val segment = arrayListOf(from)
            while (i < points.size && (segment.size == 1 || points[i][2] - from[2] <= 120)) segment.add(points[i++])
            val ms = (segment.last()[2] - from[2]).coerceIn(20, 59_000).toLong()
            val more = i < points.size
            val p = path(segment)
            val stroke = previous?.continueStroke(p, 0, ms, more)
                ?: GestureDescription.StrokeDescription(p, 0, ms, more)
            if (!send(GestureDescription.Builder().addStroke(stroke).build(), ms)) {
                // Nothing has moved yet if the first part was refused: it is safe to try again.
                if (previous != null) return false
                Thread.sleep(500)
                if (!send(GestureDescription.Builder().addStroke(stroke).build(), ms)) return false
            }
            previous = stroke
            from = segment.last()
        }
        return true
    }

    fun key(name: String) {
        performGlobalAction(when (name) {
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            else -> GLOBAL_ACTION_BACK
        })
    }

    private fun walk(node: AccessibilityNodeInfo?, depth: Int, visit: (AccessibilityNodeInfo) -> Unit) {
        if (node == null || depth > 30) return
        visit(node)
        for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1, visit)
    }

    /** The button of the system navigation bar under the point, or null. */
    fun navKeyAt(x: Int, y: Int): String? {
        var key: String? = null
        for (window in windows) {
            val root = window.root ?: continue
            if (root.packageName?.toString() != "com.android.systemui") continue
            walk(root, 0) { n ->
                val r = Rect().also { n.getBoundsInScreen(it) }
                if (key == null && n.isVisibleToUser && r.contains(x, y)) {
                    key = navKeyName(n.viewIdResourceName ?: "", n.contentDescription?.toString() ?: "")
                }
            }
        }
        return key
    }

    /** The smallest named element under the point, or null (games draw everything as one surface). */
    fun elementAt(x: Int, y: Int): Triple<String, String, String>? {
        var best: Triple<String, String, String>? = null
        var area = Long.MAX_VALUE
        walk(rootInActiveWindow, 0) { n ->
            val r = Rect().also { n.getBoundsInScreen(it) }
            val id = n.viewIdResourceName ?: ""
            val text = n.text?.toString() ?: ""
            val desc = n.contentDescription?.toString() ?: ""
            val size = r.width().toLong() * r.height()
            if (r.contains(x, y) && size < area && (id + text + desc).isNotEmpty()) {
                area = size
                best = Triple(id, text, desc)
            }
        }
        return best
    }

    fun findElement(id: String, text: String, desc: String): Rect? {
        var found: Rect? = null
        walk(rootInActiveWindow, 0) { n ->
            if (found == null && n.isVisibleToUser &&
                (id.isEmpty() || n.viewIdResourceName == id) &&
                (text.isEmpty() || n.text?.toString() == text) &&
                (desc.isEmpty() || n.contentDescription?.toString() == desc)
            ) found = Rect().also { n.getBoundsInScreen(it) }
        }
        return found
    }

    fun setFocusedText(value: String): Boolean {
        val node = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }
}
