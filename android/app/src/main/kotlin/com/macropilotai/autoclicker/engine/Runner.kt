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

class AiAction(val action: String, val x: Int = 0, val y: Int = 0, val x2: Int = 0, val y2: Int = 0, val reason: String = "")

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
    fun askAi(goal: String, target: Target?): AiAction?
    fun landmark(x: Int, y: Int): Target
    fun screenSize(): IntArray
    fun review(problem: String): Review
    fun status(text: String)
    fun errorShot(): String
    /** Presses a "close" or "skip" button that can be read on the screen. */
    fun closeButton(): Boolean = false
    /** How close the screen is to the target, for the log. */
    fun describe(target: Target): String = ""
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
        try {
            while (i < steps.size) {
                position = "${i + 1} «${steps[i].title}»"
                try {
                    runAt(steps, i, false)
                    i++
                } catch (_: Jump) {
                    var to = if (jump == "start") 0 else max(0, i - 1)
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
        if (isFieldTap(steps, i)) fieldTap(step, inBranch) else runStep(step, nextVisible(steps, i), inBranch)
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
            if (s.type == "gesture" || s.type == "text") return null
        }
        return null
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
        val until = device.now() + 3000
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
            "back", "home" -> device.key(step.type)
            "launch" -> device.launch(step.value)
            "waitGone" -> awaitGone(step, inBranch)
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
            pause((device.now() - began).coerceIn(500, 2000))
        }
    }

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
            pause((device.now() - began).coerceIn(400, 2000))
        }
    }

    /** Waits until the picture of a loading screen has appeared and gone again. */
    private fun awaitGone(step: Step, inBranch: Boolean) {
        val sign = step.target?.takeIf { it.visual } ?: return
        val timeout = (if (step.timeoutSec > 0) step.timeoutSec else max(120, scenario.timeoutSec)) * 1000L
        val runs = HashMap<String, Int>()
        var start = device.now()
        var appeared = false
        var gone = 0
        var told = start
        device.status("Жду начала загрузки")
        while (true) {
            check()
            val began = device.now()
            device.refresh()
            if (!inBranch) interrupts(step.branches + scenario.popups, runs)
            if (device.locate(sign) != null) {
                if (!appeared) device.status("Идёт загрузка, жду конца")
                appeared = true
                gone = 0
            } else if (appeared) {
                if (++gone >= 3) {
                    device.status("Загрузка закончилась")
                    return
                }
            } else if (device.now() - start >= 8000) {
                device.status("Загрузки не видно, иду дальше. ${device.describe(sign)}")
                return
            }
            if (appeared && device.now() - told >= 5000) {
                told = device.now()
                device.status("Загрузка идёт ${(told - start) / 1000} с")
            }
            if (device.now() - start >= timeout) {
                val problem = "Загрузка не кончается: ${step.title}"
                when {
                    step.onTimeout == "skip" -> return
                    step.onTimeout == "ask" || scenario.onError == "ask" -> when (val r = device.review(problem)) {
                        is Review.Skip -> return
                        is Review.Fail -> throw FailAccount(r.reason.ifEmpty { problem })
                        is Review.Taught -> runSteps(r.steps, true)
                        else -> {}
                    }
                    else -> throw FailAccount(problem)
                }
                start = device.now()
            }
            pause((device.now() - began).coerceIn(500, 2000))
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
        var aiTries = 0
        var pending: Branch? = null
        var popupsDue = 0L
        var popupsAt = 0L
        val start = device.now()
        var closeDue = start + 6000
        var closed = 0
        var closeGap = 6000L
        var earlyAi = false
        var told = start
        device.status("Жду кнопку: ${step.title}")
        while (true) {
            check()
            val began = device.now()
            device.refresh()
            if (!inBranch) {
                // Popups cost a full-screen search each, so weak phones check them once a second.
                val popups = if (device.now() >= popupsDue) scenario.popups else emptyList()
                // The more popups, the rarer the check: the load on the phone stays the same.
                if (popups.isNotEmpty()) popupsAt = device.now()
                if (popups.isNotEmpty()) popupsDue = device.now() + max(1000, popups.size * 500)
                val fired = interrupts(manual + popups, runs)
                if (fired != null) {
                    if (fired == "skip") return null
                    deadline = device.now() + timeout
                    seen = null
                    popupsDue = 0
                    continue
                }
            }
            val f = device.locate(target)
            if (f != null) {
                val s = seen
                if (s != null && abs(s.dx - f.dx) <= 12 && abs(s.dy - f.dy) <= 12) {
                    if (!inBranch && scenario.popups.isNotEmpty() && device.now() - popupsAt > 100) {
                        popupsAt = device.now()
                        val fired = interrupts(scenario.popups, runs)
                        if (fired != null) {
                            if (fired == "skip") return null
                            deadline = device.now() + timeout
                            seen = null
                            continue
                        }
                    }
                    pending?.let { learn(step.id, it) }
                    return f
                }
                seen = f
                pause(150)
                continue
            }
            seen = null
            if (!inBranch) {
                val fired = interrupts(learned, runs)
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
            // Something may cover the button: ask the AI once without waiting for the whole timeout.
            if (!inBranch && !earlyAi && scenario.useAi && device.aiAvailable && timeout > 20_000 &&
                device.now() - start >= max(20_000L, timeout / 3) && (step.onTimeout == "default" || step.onTimeout == "ai")
            ) {
                earlyAi = true
                device.status("Спрашиваю ИИ…")
                val action = device.askAi("${scenario.name}: ${step.title}", target)
                if (action != null && action.action == "tap") {
                    applyAi(action)?.let { pending = it }
                }
                continue
            }
            if (device.now() < deadline) {
                // Rest at least as long as the search took, so a weak phone keeps time for the game.
                pause((device.now() - began).coerceIn(350, 2000))
                continue
            }
            if (inBypass > 0) throw Abandon()
            val problem = "Не дождался: ${step.title} (шаг $position)"
            var policy = if (inBranch) "fail" else step.onTimeout
            val canAi = scenario.useAi && device.aiAvailable
            if (policy == "default") policy = if (canAi) "ai" else scenario.onError
            if (policy == "ai" && (!canAi || aiTries >= 3)) policy = scenario.onError
            var askAi = policy == "ai"
            when (policy) {
                "skip" -> return null
                "ask" -> when (val r = device.review(problem)) {
                    is Review.Retry -> {}
                    is Review.Skip -> return null
                    is Review.AskAi -> askAi = true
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
                "ai" -> {}
                else -> throw FailAccount(problem)
            }
            if (askAi) {
                aiTries++
                device.status("Спрашиваю ИИ…")
                val action = device.askAi("${scenario.name}: ${step.title}", target)
                if (action == null || action.action == "fail") {
                    aiTries = 3
                    if (scenario.onError != "ask") throw FailAccount("$problem. ИИ: ${action?.reason ?: "нет ответа"}")
                } else {
                    val branch = applyAi(action)
                    if (branch != null) pending = branch
                }
            }
            deadline = device.now() + timeout
        }
    }

    private fun applyAi(a: AiAction): Branch? {
        val size = device.screenSize()
        // The landmark is taken before the tap, while the obstacle is still on screen.
        val mark = if (a.action == "tap") device.landmark(a.x, a.y) else null
        val strokes = when (a.action) {
            "tap" -> listOf(Stroke.tap(a.x, a.y))
            "swipe" -> listOf(Stroke(listOf(intArrayOf(a.x, a.y, 0), intArrayOf(a.x2, a.y2, 500))))
            else -> emptyList()
        }
        when (a.action) {
            "back" -> device.key("back")
            "wait" -> pause(5000)
            else -> device.gesture(strokes, size, Found())
        }
        pause(1000)
        if (mark?.visual != true) return null
        val s = Step(name = "Действие ИИ", target = mark, strokes = strokes, screen = size)
        return Branch(name = "ИИ: ${a.reason}".take(60), target = mark, steps = listOf(s), source = "ai")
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
