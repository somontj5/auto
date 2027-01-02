package com.macropilotai.autoclicker.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Offset of the found target from the place where it was recorded, screen pixels. */
class Found(val dx: Int = 0, val dy: Int = 0, val rect: IntArray? = null)

/**
 * Recorded strokes moved to the current screen. With a found picture the finger goes to the same spot
 * inside the picture, so a screen size or orientation saved wrongly cannot throw the tap off screen.
 */
fun place(strokes: List<Stroke>, screen: IntArray?, now: IntArray, shift: Found): List<Stroke> {
    var rec = screen ?: now
    if ((rec[0] > rec[1]) != (now[0] > now[1])) rec = intArrayOf(rec[1], rec[0])
    val r = shift.rect
    val first = strokes.firstOrNull()?.points?.firstOrNull()
    // The picture may have been chosen somewhere else than the tap; then only the shift applies.
    val inside = r != null && first != null &&
        first[0] in r[0] - 10..r[0] + r[2] + 10 && first[1] in r[1] - 10..r[1] + r[3] + 10
    val k = min(now[0], now[1]).toDouble() / min(rec[0], rec[1])
    fun map(x: Int, y: Int): IntArray {
        if (r == null || !inside) return intArrayOf(
            (x * now[0].toDouble() / rec[0]).roundToInt() + shift.dx,
            (y * now[1].toDouble() / rec[1]).roundToInt() + shift.dy,
        )
        return intArrayOf(r[0] + shift.dx + ((x - r[0]) * k).roundToInt(), r[1] + shift.dy + ((y - r[1]) * k).roundToInt())
    }
    return strokes.map { s -> Stroke(s.points.map { val p = map(it[0], it[1]); intArrayOf(p[0], p[1], it[2]) }) }
}

class AiAction(
    val action: String, val x: Int = 0, val y: Int = 0, val x2: Int = 0, val y2: Int = 0, val reason: String = "",
    val seconds: Int = 0, val step: Int = 0,
)

/** Everything the AI is told when the scenario is stuck. */
class AiTask(
    val goal: String, val plan: String, val stepId: String, val nextId: String?, val target: Target?,
    /** What the AI has already done while this button is awaited. */
    val tried: List<String>,
)

sealed class Review {
    object Retry : Review()
    object Skip : Review()
    object AskAi : Review()
    class Fail(val reason: String) : Review()
    class Taught(val steps: List<Step>) : Review()
}

interface Device {
    fun now(): Long
    fun sleep(ms: Long)
    val stopped: Boolean
    fun refresh()
    fun locate(target: Target): Found?
    fun gesture(strokes: List<Stroke>, screen: IntArray?, shift: Found)
    fun typeText(text: String): Boolean
    fun key(name: String)
    fun launch(pkg: String)
    fun readText(region: IntArray, screen: IntArray?): String
    val aiAvailable: Boolean
    fun askAi(task: AiTask): AiAction?
    fun landmark(x: Int, y: Int): Target
    fun screenSize(): IntArray
    fun review(problem: String): Review
    fun status(text: String)
    fun errorShot(): String
    /** Presses a "close" or "skip" button that can be read on the screen. */
    fun closeButton(): Boolean = false
    /** How close the screen is to the target, for the log. */
    fun describe(target: Target): String = ""
    /** Keeps a picture of the whole screen for a step that has none yet. */
    fun keepShot(stepId: String) {}
    /** True when the whole screen looks like the one saved for the step. */
    fun looksLike(stepId: String): Boolean = false
}

class FailAccount(message: String) : RuntimeException(message)
class Stopped : RuntimeException()
/** The person asked to go back after adding a bypass. */
private class Jump : RuntimeException()
/** A button inside a bypass did not appear: the bypass is dropped, the account goes on. */
private class Abandon : RuntimeException()

data class AccountResult(
    val login: String,
    val status: String, // success | failed | unchecked
    val reason: String = "",
    val coinsBefore: Long? = null,
    val coinsAfter: Long? = null,
    val screenshot: String = "",
)

class Runner(private val device: Device, scenario: Scenario, private val onLearned: (Scenario) -> Unit) {
    var scenario = scenario
        private set
    private var before: Long? = null
    private var after: Long? = null
    private var account = Account("", "")
    private var lastTap: Pair<Step, Target>? = null
    private var field: Pair<Step, Found>? = null
    private val added = java.util.concurrent.ConcurrentLinkedQueue<Branch>()

    /** A bypass added by the person while the scenario runs. Safe to call from any thread. */
    fun addPopup(branch: Branch) {
        added.add(branch)
    }

    @Volatile
    private var jump = ""
    private var inMain = false
    private var inBypass = 0
    /** How many times in a row a window stayed on screen after its bypass. */
    private val stuck = HashMap<String, Int>()
    /** When each window that needs a whole-screen search may be looked for again. */
    private val slowDue = HashMap<String, Long>()
    private var gotoIndex = 0
    private var gotos = 0
    private var mainSteps = listOf<Step>()

    /** "previous" or "start"; takes effect at the next action. Safe to call from any thread. */
    fun rewind(to: String) {
        jump = to
    }

    /** Number and name of the current main step. */
    @Volatile
    var position = ""
        private set

    private fun runMain(steps: List<Step>) {
        var i = 0
        jump = ""
        inMain = true
        mainSteps = steps
        try {
            while (i < steps.size) {
                position = "${i + 1} «${steps[i].title}»"
                try {
                    runAt(steps, i, false)
                    i++
                } catch (_: Jump) {
                    var to = when (jump) {
                        "start" -> 0
                        "goto" -> gotoIndex
                        else -> max(0, i - 1)
                    }
                    // A text step needs the tap that opens its field.
                    if (to > 0 && isFieldTap(steps, to - 1)) to--
                    jump = ""
                    i = to
                    device.status("Возвращаюсь к шагу ${i + 1}")
                }
            }
        } finally {
            inMain = false
        }
    }

    private fun takeAdded() {
        while (true) {
            val branch = added.poll() ?: return
            scenario = scenario.copy(popups = scenario.popups + branch)
            onLearned(scenario)
        }
    }

    fun runAccount(acc: Account): AccountResult {
        account = acc
        before = null
        after = null
        lastTap = null
        field = null
        stuck.clear()
        slowDue.clear()
        gotos = 0
        var failure = ""
        var shot = ""
        try {
            runMain(scenario.steps)
        } catch (e: FailAccount) {
            failure = e.message ?: "Ошибка"
            shot = device.errorShot()
        }
        // Return to the login screen. A missing button here is not an error.
        try {
            runSteps(scenario.resetSteps.map {
                it.copy(onTimeout = "skip", timeoutSec = if (it.timeoutSec > 0) it.timeoutSec else 15)
            }, false)
        } catch (_: FailAccount) {
        }
        takeAdded()
        val checksCoins = scenario.steps.anyDeep { it.type == "coinsAfter" }
        val b = before
        val a = after
        val (status, reason) = when {
            failure.isNotEmpty() -> "failed" to failure
            !checksCoins -> "unchecked" to "В сценарии нет проверки монет"
            b == null || a == null -> "failed" to "Не удалось прочитать монеты"
            a > b -> "success" to ""
            else -> "failed" to "Монеты не увеличились"
        }
        return AccountResult(acc.login, status, reason, b, a, shot)
    }

    private fun check() {
        if (device.stopped) throw Stopped()
        if (inMain && jump.isNotEmpty()) throw Jump()
    }

    private fun pause(ms: Long) {
        check()
        if (ms > 0) device.sleep(ms)
        check()
    }

    private fun runSteps(steps: List<Step>, inBranch: Boolean) {
        for (i in steps.indices) runAt(steps, i, inBranch)
    }

    private fun runAt(steps: List<Step>, i: Int, inBranch: Boolean) {
        val step = steps[i]
        if (isFieldTap(steps, i)) fieldTap(step, inBranch) else runStep(step, if (step.type == "waitGone") afterLoading(steps, i) else nextVisible(steps, i), inBranch)
        if (step.afterMs > 0) {
            device.status("Пауза после шага: ${step.afterMs / 1000.0} с")
            waitInterruptible(step.afterMs.toLong(), inBranch)
        }
    }

    /** The next button the scenario will look for; it shows whether the current tap worked. */
    private fun nextVisible(steps: List<Step>, i: Int): Target? {
        for (j in i + 1 until steps.size) {
            val s = steps[j]
            if (isFieldTap(steps, j) || s.type == "if") return null
            if (s.target?.visual == true && !s.soft) return s.target
            if (s.type in setOf("gesture", "text", "back", "home", "recents")) return null
        }
        return null
    }

    /** The button that shows that loading is over. */
    private fun afterLoading(steps: List<Step>, i: Int): Target? {
        val s = steps.drop(i + 1).firstOrNull { it.type != "wait" } ?: return null
        return s.target?.takeIf { it.visual && !s.soft && s.type != "if" && s.type != "waitGone" }
    }

    /** A tap that only opens the field for the following text step. */
    private fun isFieldTap(steps: List<Step>, i: Int): Boolean {
        val s = steps[i]
        val text = steps.getOrNull(i + 1) ?: return false
        return s.type == "gesture" && s.strokes.size == 1 && s.strokes[0].points.last()[2] < 500 &&
            text.type == "text" && text.strokes.isEmpty()
    }

    /**
     * The picture of a field contains the previous login, so it is awaited only briefly and then
     * the recorded place is tapped. The text step repeats the tap until the field really opens.
     */
    private fun fieldTap(step: Step, inBranch: Boolean) {
        device.status("${account.login}: ${step.title}")
        waitInterruptible(step.delayMs.toLong(), inBranch)
        // Empty login and password fields look the same, so a field is only looked for at its own place.
        val target = step.target?.takeIf { it.visual }?.let { if (it.mode == "image") it.copy(anywhere = false) else it }
        var found: Found? = null
        val until = device.now() + 1200
        val runs = HashMap<String, Int>()
        while (true) {
            check()
            device.refresh()
            if (!inBranch) interrupts(step.branches + scenario.popups, runs)
            found = target?.let { device.locate(it) }
            if (target == null || found != null || device.now() >= until) break
            pause(400)
        }
        val at = found ?: Found()
        device.gesture(step.strokes, step.screen, at)
        field = step to at
    }

    private fun fill(value: String) = value.replace("{login}", account.login).replace("{password}", account.password)

    private fun runStep(step: Step, next: Target?, inBranch: Boolean) {
        device.status("${account.login}: ${step.title}")
        if (step.type != "wait" && !step.soft) waitInterruptible(step.delayMs.toLong(), inBranch)
        if (step.type != "text") field = null
        when (step.type) {
            "gesture" -> gestureStep(step, next, inBranch)
            "text" -> textStep(step, inBranch)
            "wait" -> waitInterruptible(step.delayMs.toLong(), inBranch)
            "waitFor" -> step.target?.let { await(step, it, inBranch) }
            "back", "home", "recents" -> device.key(step.type)
            "launch" -> device.launch(step.value)
            "waitGone" -> awaitGone(step, next, inBranch)
            "if" -> {
                val yes = decide(step, inBranch)
                device.status("Развилка «${step.title}»: путь «${if (yes) "да" else "иначе"}»")
                runSteps(if (yes) step.yes else step.no, inBranch)
            }
            "coinsBefore" -> before = before ?: readCoins(step, null)
            "coinsAfter" -> after = readCoins(step, before)
        }
    }

    private fun gestureStep(step: Step, next: Target?, inBranch: Boolean) {
        val target = step.target?.takeIf { it.visual }
        val found = if (step.soft && target != null) {
            awaitLoaded(step, target, inBranch)
            Found()
        } else if (target != null) {
            await(step, target, inBranch) ?: return
        } else {
            if (!inBranch) {
                device.refresh()
                interrupts(step.branches + scenario.popups, HashMap())
            }
            Found()
        }
        repeat(max(1, step.repeat)) {
            if (it > 0) pause(step.intervalMs.toLong())
            device.gesture(step.strokes, step.screen, found)
        }
        if (target != null && !step.soft && !inBranch) lastTap = step to target
        if (next == null) return
        if (step.untilNext) {
            var taps = 0
            while (taps++ < 60) {
                pause(max(700, step.intervalMs).toLong())
                device.refresh()
                if (device.locate(next) != null) return
                if (!inBranch) interrupts(scenario.popups, HashMap())
                device.gesture(step.strokes, step.screen, found)
            }
        } else if (step.retap && target != null && !step.soft) {
            val until = device.now() + 10_000
            val runs = HashMap<String, Int>()
            while (device.now() < until) {
                pause(500)
                device.refresh()
                if (device.locate(next) != null) return
                if (!inBranch) interrupts(scenario.popups, runs)
            }
            // Only the very same button: after a slow loading a similar one may be elsewhere.
            val again = device.locate(target) ?: return
            if (abs(again.dx - found.dx) > 12 || abs(again.dy - found.dy) > 12) return
            device.gesture(step.strokes, step.screen, again)
        }
    }

    /**
     * For walking and other gestures without a button. Waits until the place looks as it did during
     * recording, which means loading is over. If it never does, the recorded pause decides.
     */
    private fun awaitLoaded(step: Step, target: Target, inBranch: Boolean) {
        val start = device.now()
        val until = start + step.delayMs * 3L / 2 + 10_000
        val runs = HashMap<String, Int>()
        var seen = 0
        while (device.now() < until) {
            check()
            val began = device.now()
            device.refresh()
            if (!inBranch && interrupts(step.branches + scenario.popups, runs) != null) continue
            seen = if (device.locate(target) != null) seen + 1 else 0
            if (seen >= 2 && device.now() - start >= 1000) return
            pause(rest(step, began, 400))
        }
    }

    private fun rest(step: Step, began: Long, least: Long): Long =
        // Without a chosen interval the phone rests at least as long as the search took.
        if (step.checkMs > 0) step.checkMs.coerceAtLeast(100).toLong() else (device.now() - began).coerceIn(least, 1500)

    private fun decide(step: Step, inBranch: Boolean): Boolean {
        val sign = step.target?.takeIf { it.visual } ?: return false
        val other = step.other?.takeIf { it.visual }
        // With two signs there is no hurry: whichever appears first decides, however slow the loading.
        val seconds = if (step.timeoutSec > 0) step.timeoutSec else if (other != null) scenario.timeoutSec else 5
        val until = device.now() + seconds * 1000L
        val runs = HashMap<String, Int>()
        device.status("Развилка «${step.title}»: смотрю на экран до $seconds с")
        while (true) {
            check()
            val began = device.now()
            device.refresh()
            if (!inBranch) interrupts(scenario.popups, runs)
            if (device.locate(sign) != null) return true
            if (other != null && device.locate(other) != null) return false
            if (device.now() >= until) {
                device.status("Признак не появился. ${device.describe(sign)}")
                return false
            }
            pause(rest(step, began, 300))
        }
    }

    /**
     * Waits for a loading screen to come and go. It is over when the loading is no longer seen or the
     * next button is there. After the time limit the scenario goes on to the next step.
     */
    private fun awaitGone(step: Step, next: Target?, inBranch: Boolean) {
        val sign = step.target?.takeIf { it.visual }
        val limit = (if (step.timeoutSec > 0) step.timeoutSec else max(120, scenario.timeoutSec)) * 1000L
        val appearIn = (if (step.appearSec > 0) step.appearSec else 8) * 1000L
        val runs = HashMap<String, Int>()
        var start = device.now()
        var appeared = false
        var gone = 0
        var ready = 0
        var told = start
        device.status("Жду загрузку, не дольше ${limit / 1000} с")
        while (true) {
            check()
            val began = device.now()
            device.refresh()
            if (!inBranch) interrupts(step.branches + scenario.popups, runs)
            // A screen that merely resembles the saved one does not count once the next button is visible.
            val loading = sign != null && device.locate(sign) != null ||
                step.screenLike && device.looksLike(step.id) && (next == null || device.locate(next) == null)
            if (loading) {
                if (!appeared) device.status("Идёт загрузка, жду конца")
                appeared = true
                gone = 0
                ready = 0
            } else if (appeared) {
                ready = if (next != null && device.locate(next) != null) ready + 1 else 0
                if (ready >= 2 || ++gone >= 3) {
                    device.status(if (ready >= 2) "Загрузка закончилась: видна следующая кнопка" else "Загрузка закончилась")
                    return
                }
            } else if (device.now() - start >= appearIn) {
                device.status("Загрузки не видно, иду дальше. ${sign?.let { device.describe(it) } ?: ""}")
                return
            }
            if (appeared && device.now() - told >= 5000) {
                told = device.now()
                device.status("Загрузка идёт ${(told - start) / 1000} из ${limit / 1000} с")
            }
            if (device.now() - start >= limit) {
                val problem = "Загрузка не кончается: ${step.title}"
                when (step.onTimeout) {
                    "fail" -> throw FailAccount(problem)
                    "ask" -> when (val r = device.review(problem)) {
                        is Review.Skip -> return
                        is Review.Fail -> throw FailAccount(r.reason.ifEmpty { problem })
                        is Review.Taught -> runSteps(r.steps, true)
                        else -> {}
                    }
                    else -> {
                        device.status("Лимит загрузки ${limit / 1000} с вышел, иду к следующему шагу")
                        return
                    }
                }
                start = device.now()
            }
            pause(rest(step, began, 500))
        }
    }

    private fun textStep(step: Step, inBranch: Boolean) {
        val target = step.target?.takeIf { it.visual }
        if (step.strokes.isNotEmpty()) {
            val found = if (target != null) await(step, target, inBranch) ?: return else Found()
            device.gesture(step.strokes, step.screen, found)
            field = step to found
            pause(700)
        }
        val timeout = (if (step.timeoutSec > 0) step.timeoutSec else scenario.timeoutSec) * 1000L
        val until = device.now() + timeout
        val runs = HashMap<String, Int>()
        var attempts = 0
        while (attempts < 3 || (field != null && device.now() < until)) {
            if (device.typeText(fill(step.value))) {
                field = null
                return
            }
            attempts++
            pause(1000)
            val (tap, at) = field ?: continue
            device.refresh()
            if (!inBranch) interrupts(scenario.popups, runs)
            // The window with the field may not be open because the button before it was missed.
            lastTap?.let { (button, sign) ->
                if (attempts > 1 && button.retap) device.locate(sign)?.let { device.gesture(button.strokes, button.screen, it) }
            }
            device.gesture(tap.strokes, tap.screen, at)
            pause(800)
        }
        throw FailAccount("Не удалось ввести текст: поле не открылось или не выбрана клавиатура MacroPilot")
    }

    private fun waitInterruptible(ms: Long, inBranch: Boolean) {
        val until = device.now() + ms
        val runs = HashMap<String, Int>()
        while (device.now() < until) {
            pause(minOf(1000L, until - device.now()))
            if (!inBranch && (scenario.popups.isNotEmpty() || !added.isEmpty())) {
                device.refresh()
                interrupts(scenario.popups, runs)
            }
        }
    }

    /** Waits for the target. Returns null when the step has to be skipped. */
    private fun await(step: Step, target: Target, inBranch: Boolean): Found? {
        val own = (if (step.timeoutSec > 0) step.timeoutSec else scenario.timeoutSec) * 1000L
        val timeout = if (inBypass > 0) min(own, 10_000L) else own
        var deadline = device.now() + timeout
        val runs = HashMap<String, Int>()
        val manual = step.branches.filter { it.source == "manual" }
        val learned = step.branches.filter { it.source != "manual" }.toMutableList()
        var seen: Found? = null
        var pending: Branch? = null
        val start = device.now()
        var closeDue = start + 6000
        var closed = 0
        var closeGap = 6000L
        var told = start
        val aiReady = !inBranch && scenario.useAi && device.aiAvailable &&
            (step.onTimeout == "default" || step.onTimeout == "ai")
        var aiLeft = if (aiReady) scenario.aiActions else 0
        var aiAt = start + scenario.aiAfterSec * 1000L
        var aiReason = ""
        val tried = ArrayList<String>()
        val aiTaps = ArrayList<Step>()
        device.status("Жду кнопку: ${step.title}")
        while (true) {
            check()
            val began = device.now()
            device.refresh()
            // The awaited button comes first: searching for all the windows before it made every tap late.
            val f = device.locate(target)
            if (f != null) {
                val s = seen
                // At its recorded place it is not moving; elsewhere it has to be seen twice.
                if (abs(f.dx) <= 4 && abs(f.dy) <= 4 || s != null && abs(s.dx - f.dx) <= 12 && abs(s.dy - f.dy) <= 12) {
                    if (!inBranch) {
                        val fired = interrupts((manual + scenario.popups).filter { it.target?.slow == false }, runs)
                        if (fired != null) {
                            if (fired == "skip") return null
                            deadline = device.now() + timeout
                            seen = null
                            continue
                        }
                    }
                    pending?.let { learn(step.id, it) }
                    if (!inBranch) device.keepShot(step.id)
                    if (device.now() - start >= 1500) device.status("Нашёл «${step.title}» за ${(device.now() - start) / 1000.0} с")
                    return f
                }
                seen = f
                pause(100)
                continue
            }
            seen = null
            if (!inBranch) {
                // Whole-screen searches wait a moment: usually the button is just about to appear.
                val patient = device.now() - start < 700
                val windows = (manual + learned + scenario.popups).filter { !patient || it.target?.slow == false }
                val fired = interrupts(windows, runs)
                if (fired != null) {
                    if (fired == "skip") return null
                    deadline = device.now() + timeout
                    continue
                }
            }
            if (device.now() - told >= 5000) {
                told = device.now()
                val windows = if (inBranch) "" else scenario.popups.joinToString("") {
                    "\n  окно «${it.name}»: ${it.target?.let { t -> device.describe(t) } ?: ""}"
                }
                device.status("Жду «${step.title}» (шаг $position) ${(told - deadline + timeout) / 1000} из ${timeout / 1000} с. " +
                    device.describe(target) + windows)
            }
            if (!inBranch && scenario.autoClose && closed < 3 && device.now() >= closeDue) {
                // Reading the screen is costly, so it happens less and less often: at 6, 18, 42 s.
                closeGap *= 2
                closeDue = device.now() + closeGap
                if (device.closeButton()) {
                    closed++
                    device.status("Закрываю окно")
                    pause(700)
                    continue
                }
            }
            if (aiLeft > 0 && device.now() >= aiAt) {
                aiLeft--
                device.status("Спрашиваю ИИ…")
                val a = device.askAi(task(step, target, tried))
                when {
                    a == null || a.action == "fail" -> {
                        aiLeft = 0
                        aiReason = a?.reason ?: "нет ответа"
                        device.status("ИИ не помог: $aiReason")
                    }
                    a.action == "skip" -> {
                        device.status("ИИ: пропускаю шаг. ${a.reason}")
                        return null
                    }
                    a.action == "goto" && inMain && gotos < 2 && a.step in 1..mainSteps.size -> {
                        gotos++
                        gotoIndex = a.step - 1
                        device.status("ИИ: перехожу к шагу ${a.step}. ${a.reason}")
                        jump = "goto"
                        check()
                    }
                    else -> {
                        device.status("ИИ: ${a.action}. ${a.reason}")
                        tried.add("${a.action} ${a.x},${a.y}: ${a.reason}")
                        applyAi(a)?.let {
                            aiTaps.add(it)
                            pending = Branch(name = "ИИ: ${a.reason}".take(60), target = aiTaps.first().target,
                                steps = aiTaps.toList(), source = "ai")
                        }
                    }
                }
                // The result of the action is looked at before the next question.
                aiAt = device.now() + 3000
                deadline = max(deadline, device.now() + 12_000)
                continue
            }
            if (device.now() < deadline) {
                // A weak phone keeps time for the game between the searches.
                pause(rest(step, began, 200))
                continue
            }
            if (inBypass > 0) throw Abandon()
            val problem = "Не дождался: ${step.title} (шаг $position)"
            var policy = if (inBranch) "fail" else step.onTimeout
            if (policy == "default") policy = if (aiLeft > 0) "ai" else scenario.onError
            if (policy == "ai" && aiLeft <= 0) policy = scenario.onError
            when (policy) {
                "skip" -> return null
                "ask" -> when (val r = device.review(problem)) {
                    is Review.Retry -> {}
                    is Review.Skip -> return null
                    is Review.AskAi -> {
                        aiLeft = max(aiLeft, 1)
                        aiAt = device.now()
                    }
                    is Review.Fail -> throw FailAccount(r.reason.ifEmpty { problem })
                    is Review.Taught -> {
                        runSteps(r.steps, true)
                        val first = r.steps.firstOrNull()?.target
                        if (first?.visual == true && !r.steps.first().soft) {
                            pending = Branch(name = "Показано человеком", target = first, steps = r.steps, source = "taught")
                            learned.add(pending!!)
                        }
                    }
                }
                "ai" -> aiAt = device.now()
                else -> throw FailAccount(if (aiReason.isEmpty()) problem else "$problem. ИИ: $aiReason")
            }
            deadline = device.now() + timeout
        }
    }

    private fun task(step: Step, target: Target, tried: List<String>): AiTask {
        val at = mainSteps.indexOfFirst { it.id == step.id }
        val plan = mainSteps.take(60).mapIndexed { i, s ->
            val what = when (s.type) {
                "text" -> if (s.value == "{password}") "ввести пароль" else "ввести текст"
                "waitGone" -> "дождаться конца загрузки"
                "waitFor" -> "дождаться появления"
                "coinsBefore", "coinsAfter" -> "прочитать число монет"
                "if" -> "развилка"
                "wait" -> "пауза"
                else -> "нажать или провести"
            }
            "${i + 1}. ${s.title} ($what)" + if (i == at) "  <- СЕЙЧАС" else ""
        }.joinToString("\n")
        val goal = scenario.goal.ifBlank { scenario.name }
        return AiTask(goal, plan, step.id, if (at >= 0) mainSteps.getOrNull(at + 1)?.id else null, target, tried.toList())
    }

    /** Does what the AI asked. A tap is returned as a step, so that a working solution can be kept. */
    private fun applyAi(a: AiAction): Step? {
        val size = device.screenSize()
        // The landmark is taken before the tap, while the obstacle is still on screen.
        val mark = if (a.action == "tap") device.landmark(a.x, a.y) else null
        var strokes = emptyList<Stroke>()
        when (a.action) {
            "tap" -> strokes = listOf(Stroke.tap(a.x, a.y))
            "long" -> strokes = listOf(Stroke.tap(a.x, a.y, a.seconds.coerceIn(1, 5) * 1000))
            "swipe" -> strokes = listOf(Stroke(listOf(intArrayOf(a.x, a.y, 0),
                intArrayOf(a.x2, a.y2, if (a.seconds > 0) a.seconds.coerceAtMost(8) * 1000 else 500))))
            "back" -> device.key("back")
            "wait" -> pause(a.seconds.coerceIn(1, 15) * 1000L)
            "login" -> device.typeText(account.login)
            "password" -> device.typeText(account.password)
        }
        if (strokes.isNotEmpty()) device.gesture(strokes, size, Found())
        pause(1000)
        if (mark?.visual != true) return null
        return Step(name = "Действие ИИ", target = mark, strokes = strokes, screen = size)
    }

    /** Saves a solution only after it has really led to the awaited button. */
    private fun learn(stepId: String, branch: Branch) {
        fun add(list: List<Step>) = list.deep { if (it.id == stepId) it.copy(branches = it.branches + branch) else it }
        scenario = scenario.copy(steps = add(scenario.steps), resetSteps = add(scenario.resetSteps))
        onLearned(scenario)
    }

    /** Runs the first branch whose sign is on screen; returns its "then", or null if none fired. */
    private fun interrupts(list: List<Branch>, runs: HashMap<String, Int>): String? {
        val known = scenario.popups.size
        takeAdded()
        for (b in list + scenario.popups.drop(known)) {
            val target = b.target?.takeIf { it.visual } ?: continue
            if ((runs[b.id] ?: 0) >= 5 || (stuck[b.id] ?: 0) >= 3) continue
            if (target.slow) {
                // The more windows, the rarer each whole-screen search: the load stays the same.
                if (device.now() < (slowDue[b.id] ?: 0)) continue
                slowDue[b.id] = device.now() + max(1500L, scenario.popups.size * 600L)
            }
            val found = device.locate(target) ?: continue
            runs[b.id] = (runs[b.id] ?: 0) + 1
            device.status("Обход: ${b.name}")
            runBypass(b, target, found)
            when (b.then) {
                "fail" -> throw FailAccount(b.message.ifEmpty { b.name })
                "ask" -> when (val r = device.review(b.message.ifEmpty { b.name })) {
                    is Review.Fail -> throw FailAccount(r.reason.ifEmpty { b.name })
                    is Review.Skip -> return "skip"
                    is Review.Taught -> runSteps(r.steps, true)
                    else -> {}
                }
            }
            pause(500)
            if (b.then == "continue") {
                device.refresh()
                // A colour rule may have to click many times in a row.
                if (target.mode == "color" || device.locate(target) == null) stuck.remove(b.id) else {
                    stuck[b.id] = (stuck[b.id] ?: 0) + 1
                    if (stuck[b.id] == 3) device.status(
                        "«${b.name}» не исчезает после нажатия: в этом аккаунте больше не трогаю. Перезапишите его"
                    )
                }
            }
            return b.then
        }
        return null
    }

    private fun runBypass(b: Branch, sign: Target, found: Found) {
        var steps = b.steps
        inBypass++
        try {
            val first = steps.firstOrNull()
            val own = first?.target
            // The first tap is usually on the very picture that was just found: do not wait for it again.
            if (first != null && first.type == "gesture" && own != null && own.mode == sign.mode &&
                own.image == sign.image && own.text == sign.text && own.nodeId == sign.nodeId &&
                own.nodeText == sign.nodeText && own.nodeDesc == sign.nodeDesc && own.color == sign.color &&
                (own.mode != "color" || own.rect.contentEquals(sign.rect))
            ) {
                repeat(max(1, first.repeat)) {
                    if (it > 0) pause(first.intervalMs.toLong())
                    device.gesture(first.strokes, first.screen, found)
                }
                pause(max(500, first.afterMs).toLong())
                steps = steps.drop(1)
            }
            runSteps(steps, true)
        } catch (_: Abandon) {
            device.status("Обход «${b.name}» прерван: следующая кнопка не появилась")
        } finally {
            inBypass--
        }
    }

    private fun readCoins(step: Step, previous: Long?): Long? {
        val region = step.region ?: return null
        val timeout = (if (step.timeoutSec > 0) step.timeoutSec else 20) * 1000L
        val start = device.now()
        var last: Long? = null
        var stable: Long? = null
        val runs = HashMap<String, Int>()
        var retapped = false
        while (device.now() - start < timeout) {
            check()
            device.refresh()
            interrupts(scenario.popups, runs)
            val v = parseCoins(device.readText(region, step.screen))
            if (v != null && v == last) {
                stable = v
                // Before collecting: 0 often means "not loaded yet". After: wait for the increase.
                val done = if (step.type == "coinsAfter") previous == null || v > previous
                else v > 0 || device.now() - start > timeout - 2000
                if (done) return v
            }
            last = v
            // The collect tap can be lost on a lagging phone: press once more if the button is still there.
            if (step.type == "coinsAfter" && !retapped && device.now() - start >= timeout / 2) {
                retapped = true
                lastTap?.let { (tapStep, target) ->
                    if (tapStep.retap) device.locate(target)?.let { device.gesture(tapStep.strokes, tapStep.screen, it) }
                }
            }
            pause(700)
        }
        return stable
    }
}
