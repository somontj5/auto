package com.macropilotai.autoclicker.engine

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(10)

fun <T> JSONArray?.mapObjects(f: (JSONObject) -> T): List<T> =
    if (this == null) emptyList() else (0 until length()).map { f(getJSONObject(it)) }

private fun JSONArray?.ints(): IntArray? =
    if (this == null || length() == 0) null else IntArray(length()) { getInt(it) }

private fun IntArray?.json(): JSONArray? = this?.let { a -> JSONArray().also { j -> a.forEach { j.put(it) } } }

/** "59,075,840" -> 59075840. Abbreviated values such as "59M" are rejected. */
fun parseCoins(raw: String): Long? {
    val s = raw.replace('O', '0').replace('o', '0').replace(Regex("[\\s.,'’]"), "")
    if (s.any { it.isLetter() }) return null
    val digits = s.filter { it.isDigit() }
    return if (digits.isEmpty() || digits.length > 18) null else digits.toLong()
}

/** Which system button a node of the navigation bar is: "back", "home", "recents" or null. */
fun navKeyName(id: String, desc: String): String? = when (id.substringAfterLast('/')) {
    "back" -> "back"
    "home" -> "home"
    "recent_apps" -> "recents"
    else -> when (desc.trim().lowercase()) {
        "back", "назад" -> "back"
        "home", "домой", "главный экран" -> "home"
        "recents", "recent apps", "overview", "недавние", "обзор", "недавние приложения" -> "recents"
        else -> null
    }
}

data class Target(
    val mode: String = "point", // point | image | element | text | color
    val image: String = "",
    val rect: IntArray? = null,
    val nodeId: String = "",
    val nodeText: String = "",
    val nodeDesc: String = "",
    val text: String = "",
    val threshold: Double = 0.85,
    val anywhere: Boolean = true,
    /** RGB awaited at the point [rect] when [mode] is "color". */
    val color: Int = 0,
) {
    /** Finding it means looking through the whole picture. */
    val slow: Boolean get() = mode == "text" || (mode == "image" && anywhere)

    val visual: Boolean
        get() = when (mode) {
            "image" -> image.isNotEmpty()
            "element" -> nodeId.isNotEmpty() || nodeText.isNotEmpty() || nodeDesc.isNotEmpty()
            "text" -> text.isNotEmpty()
            "color" -> rect != null
            else -> false
        }

    fun toJson(): JSONObject = JSONObject().put("mode", mode).put("image", image).put("rect", rect.json())
        .put("nodeId", nodeId).put("nodeText", nodeText).put("nodeDesc", nodeDesc).put("text", text)
        .put("threshold", threshold).put("anywhere", anywhere).put("color", color)

    companion object {
        fun from(o: JSONObject?): Target? = o?.let {
            Target(it.optString("mode", "point"), it.optString("image"), it.optJSONArray("rect").ints(),
                it.optString("nodeId"), it.optString("nodeText"), it.optString("nodeDesc"), it.optString("text"),
                it.optDouble("threshold", 0.85), it.optBoolean("anywhere", true), it.optInt("color"))
        }
    }
}

/** points: [x, y, milliseconds from the start of the gesture] in screen pixels. */
data class Stroke(val points: List<IntArray>) {
    fun toJson(): JSONArray = JSONArray().also { a -> points.forEach { a.put(it.json()) } }

    companion object {
        fun tap(x: Int, y: Int, ms: Int = 60) = Stroke(listOf(intArrayOf(x, y, 0), intArrayOf(x, y, ms)))
        fun from(a: JSONArray) = Stroke((0 until a.length()).map { a.getJSONArray(it).ints()!! })
    }
}

data class Step(
    val id: String = newId(),
    val type: String = "gesture", // gesture|text|wait|waitFor|back|home|recents|launch|coinsBefore|coinsAfter
    val name: String = "",
    val target: Target? = null,
    val strokes: List<Stroke> = emptyList(),
    val screen: IntArray? = null,
    val value: String = "",
    val delayMs: Int = 0,
    val timeoutSec: Int = 0,
    val repeat: Int = 1,
    val intervalMs: Int = 400,
    val untilNext: Boolean = false,
    val retap: Boolean = false,
    val onTimeout: String = "default", // default|ai|ask|skip|fail
    val branches: List<Branch> = emptyList(),
    val region: IntArray? = null,
    /** The picture only tells that loading is over: the step runs even if it is never found. */
    val soft: Boolean = false,
    /** Extra pause after the step is done. */
    val afterMs: Int = 0,
    /** A fork ("if" step): [yes] runs when [target] is seen, else [no]; then both paths go on together. */
    val yes: List<Step> = emptyList(),
    val no: List<Step> = emptyList(),
    /** Optional sign of the second path of a fork. */
    val other: Target? = null,
    /** How often the screen is looked at while waiting, ms; 0 means automatically. */
    val checkMs: Int = 0,
    /** "waitGone": how long to wait for the loading to begin, seconds; 0 means 8. */
    val appearSec: Int = 0,
    /** "waitGone": a screen looking like the one saved while recording also counts as loading. */
    val screenLike: Boolean = true,
) {
    val title: String get() = name.ifEmpty { type }

    fun toJson(): JSONObject = JSONObject().put("id", id).put("type", type).put("name", name)
        .put("target", target?.toJson()).put("strokes", JSONArray().also { a -> strokes.forEach { a.put(it.toJson()) } })
        .put("screen", screen.json()).put("value", value).put("delayMs", delayMs).put("timeoutSec", timeoutSec)
        .put("repeat", repeat).put("intervalMs", intervalMs).put("untilNext", untilNext).put("retap", retap)
        .put("onTimeout", onTimeout).put("branches", JSONArray().also { a -> branches.forEach { a.put(it.toJson()) } })
        .put("region", region.json()).put("soft", soft)
        .put("afterMs", afterMs).put("yes", JSONArray().also { a -> yes.forEach { a.put(it.toJson()) } })
        .put("no", JSONArray().also { a -> no.forEach { a.put(it.toJson()) } }).put("other", other?.toJson())
        .put("checkMs", checkMs).put("appearSec", appearSec).put("screenLike", screenLike)

    companion object {
        fun from(o: JSONObject): Step {
            val s = o.optJSONArray("strokes")
            return Step(o.optString("id").ifEmpty { newId() }, o.optString("type", "gesture"), o.optString("name"),
                Target.from(o.optJSONObject("target")),
                if (s == null) emptyList() else (0 until s.length()).map { Stroke.from(s.getJSONArray(it)) },
                o.optJSONArray("screen").ints(), o.optString("value"), o.optInt("delayMs"), o.optInt("timeoutSec"),
                o.optInt("repeat", 1), o.optInt("intervalMs", 400), o.optBoolean("untilNext"), o.optBoolean("retap"),
                o.optString("onTimeout", "default"), o.optJSONArray("branches").mapObjects { Branch.from(it) },
                o.optJSONArray("region").ints(), o.optBoolean("soft"), o.optInt("afterMs"),
                o.optJSONArray("yes").mapObjects { from(it) }, o.optJSONArray("no").mapObjects { from(it) },
                Target.from(o.optJSONObject("other")), o.optInt("checkMs"), o.optInt("appearSec"), o.optBoolean("screenLike", true))
        }
    }
}

/** Applies [change] to every step, including the steps inside forks. */
fun List<Step>.deep(change: (Step) -> Step): List<Step> =
    map { change(it.copy(yes = it.yes.deep(change), no = it.no.deep(change))) }

fun List<Step>.anyDeep(test: (Step) -> Boolean): Boolean =
    any { test(it) || it.yes.anyDeep(test) || it.no.anyDeep(test) }

data class Branch(
    val id: String = newId(),
    val name: String = "",
    val target: Target? = null,
    val steps: List<Step> = emptyList(),
    val then: String = "continue", // continue|skip|fail|ask
    val message: String = "",
    val source: String = "manual", // manual|ai|taught
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("target", target?.toJson())
        .put("steps", JSONArray().also { a -> steps.forEach { a.put(it.toJson()) } })
        .put("then", then).put("message", message).put("source", source)

    companion object {
        fun from(o: JSONObject): Branch = Branch(o.optString("id").ifEmpty { newId() }, o.optString("name"),
            Target.from(o.optJSONObject("target")), o.optJSONArray("steps").mapObjects { Step.from(it) },
            o.optString("then", "continue"), o.optString("message"), o.optString("source", "manual"))
    }
}

data class Scenario(
    val id: String = newId(),
    val name: String = "Сценарий",
    val steps: List<Step> = emptyList(),
    val resetSteps: List<Step> = emptyList(),
    val popups: List<Branch> = emptyList(),
    val onError: String = "next", // ask|next
    val useAi: Boolean = true,
    val timeoutSec: Int = 60,
    val autoClose: Boolean = true,
    /** What the scenario is for, in the person's words; told to the AI. */
    val goal: String = "",
    val aiAfterSec: Int = 15,
    /** How many actions the AI may take while one button is awaited. */
    val aiActions: Int = 6,
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name)
        .put("steps", JSONArray().also { a -> steps.forEach { a.put(it.toJson()) } })
        .put("resetSteps", JSONArray().also { a -> resetSteps.forEach { a.put(it.toJson()) } })
        .put("popups", JSONArray().also { a -> popups.forEach { a.put(it.toJson()) } })
        .put("onError", onError).put("useAi", useAi).put("timeoutSec", timeoutSec)
        .put("autoClose", autoClose).put("goal", goal).put("aiAfterSec", aiAfterSec).put("aiActions", aiActions)

    companion object {
        fun from(o: JSONObject): Scenario = Scenario(o.getString("id"), o.optString("name"),
            o.optJSONArray("steps").mapObjects { Step.from(it) },
            o.optJSONArray("resetSteps").mapObjects { Step.from(it) },
            o.optJSONArray("popups").mapObjects { Branch.from(it) },
            o.optString("onError", "next"), o.optBoolean("useAi", true), o.optInt("timeoutSec", 60), o.optBoolean("autoClose", true),
            o.optString("goal"), o.optInt("aiAfterSec", 15), o.optInt("aiActions", 6))
    }
}

/** Each channel may differ by (1 - accuracy) of the full range: 0.88 allows about 30 of 255. */
fun colorClose(a: Int, b: Int, accuracy: Double): Boolean {
    val allowed = ((1 - accuracy) * 255).toInt()
    return intArrayOf(16, 8, 0).all { kotlin.math.abs(((a shr it) and 255) - ((b shr it) and 255)) <= allowed }
}

/**
 * Optional windows are searched only where they were recorded: the cross of one window looks
 * like the cross of any other (for example the map), which must not be closed.
 */
fun Scenario.windowsInPlace(): Scenario = copy(popups = popups.map {
    val t = it.target
    if (t != null && t.mode == "image" && t.anywhere && it.name.startsWith("Необязательное окно")) {
        it.copy(target = t.copy(anywhere = false), steps = it.steps.map { s ->
            s.copy(target = s.target?.copy(anywhere = false))
        })
    } else it
})

data class Account(val login: String, val password: String)

/** A collected account is skipped for this long. */
const val COLLECTED_MS = 12 * 3600_000L

fun stillCollected(at: Long, now: Long) = now - at in 0 until COLLECTED_MS

/** Brightness grids of two screens: moving bars and changing tips are a small part of the cells. */
fun sameScreen(a: IntArray, b: IntArray): Boolean =
    a.size == b.size && a.indices.count { kotlin.math.abs(a[it] - b[it]) <= 18 } >= a.size * 0.8
