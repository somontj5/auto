package com.macropilotai.autoclicker.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Grayscale picture, one int (0..255) per pixel. */
class Gray(val w: Int, val h: Int, val px: IntArray) {
    fun get(x: Int, y: Int) = px[y * w + x]

    /** Kept, because every whole-screen search of one frame needs the same small copy. */
    val smaller: Gray by lazy { half() }

    fun half(): Gray {
        val nw = w / 2
        val nh = h / 2
        return Gray(nw, nh, IntArray(nw * nh) {
            val x = (it % nw) * 2
            val y = (it / nw) * 2
            (get(x, y) + get(x + 1, y) + get(x, y + 1) + get(x + 1, y + 1)) / 4
        })
    }

    fun crop(l: Int, t: Int, cw: Int, ch: Int): Gray {
        val x0 = l.coerceIn(0, max(0, w - 1))
        val y0 = t.coerceIn(0, max(0, h - 1))
        val nw = min(cw, w - x0).coerceAtLeast(1)
        val nh = min(ch, h - y0).coerceAtLeast(1)
        return Gray(nw, nh, IntArray(nw * nh) { get(x0 + it % nw, y0 + it / nw) })
    }

    /** Standard deviation of brightness: near zero for a flat area. */
    fun contrast(): Double {
        val mean = px.average()
        return sqrt(px.sumOf { (it - mean) * (it - mean) } / px.size)
    }
}

/** x, y: top-left corner of the found area. */
class Match(val x: Int, val y: Int, val score: Double)

object Matcher {
    /** Best similarity seen by the last search, for the log. */
    @Volatile
    var lastScore = 0.0
        private set

    private class Template(val g: Gray) {
        val mean = g.px.average()
        val dev = DoubleArray(g.px.size) { g.px[it] - mean }
        val norm = sqrt(dev.sumOf { it * it })
    }

    /** Normalized correlation minus a penalty for a brightness change (rejects dimmed buttons). */
    private fun score(img: Gray, t: Template, x: Int, y: Int): Double {
        var sum = 0.0
        var sq = 0.0
        var cross = 0.0
        var i = 0
        for (ty in 0 until t.g.h) {
            var p = (y + ty) * img.w + x
            for (tx in 0 until t.g.w) {
                val v = img.px[p++]
                sum += v
                sq += (v * v).toDouble()
                cross += v * t.dev[i++]
            }
        }
        val n = t.g.px.size
        val variance = sq - sum * sum / n
        if (variance <= 1e-6 || t.norm <= 1e-6) return 0.0
        return cross / (sqrt(variance) * t.norm) - abs(sum / n - t.mean) / 255.0 * 0.6
    }

    private fun window(img: Gray, t: Template, cx: Int, cy: Int, r: Int): Match {
        var best = Match(0, 0, -1.0)
        for (y in max(0, cy - r)..min(img.h - t.g.h, cy + r)) {
            for (x in max(0, cx - r)..min(img.w - t.g.w, cx + r)) {
                val s = score(img, t, x, y)
                if (s > best.score) best = Match(x, y, s)
            }
        }
        return best
    }

    fun find(img: Gray, tpl: Gray, nearX: Int, nearY: Int, threshold: Double, anywhere: Boolean): Match? {
        if (tpl.w > img.w || tpl.h > img.h || tpl.w < 4 || tpl.h < 4) return null
        val t = Template(tpl)
        val near = window(img, t, nearX, nearY, 6)
        lastScore = near.score
        if (near.score >= threshold) return near
        if (!anywhere) return null
        // Button pictures are searched at quarter size first: about 16 times less work on a weak phone.
        val quarter = tpl.w >= 56 && tpl.h >= 56
        val factor = if (quarter) 4 else 2
        val small = if (quarter) img.smaller.smaller else img.smaller
        val st = Template(if (quarter) tpl.half().half() else tpl.half())
        val keep = if (quarter) 16 else 8
        val top = ArrayList<Match>()
        for (y in 0..small.h - st.g.h) {
            for (x in 0..small.w - st.g.w) {
                val s = score(small, st, x, y)
                if (top.size < keep || s > top.last().score) {
                    var i = top.indexOfFirst { s > it.score }
                    if (i < 0) i = top.size
                    top.add(i, Match(x, y, s))
                    if (top.size > keep) top.removeAt(keep)
                }
            }
        }
        val best = top.map { window(img, t, it.x * factor, it.y * factor, factor) }.maxByOrNull { it.score }
        lastScore = maxOf(near.score, best?.score ?: 0.0)
        return best?.takeIf { it.score >= threshold }
    }
}
