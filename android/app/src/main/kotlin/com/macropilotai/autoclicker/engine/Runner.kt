package com.macropilotai.autoclicker.engine

import kotlin.math.abs
import kotlin.math.max

/** Offset of the found target from the place where it was recorded, screen pixels. */
class Found(val dx: Int = 0, val dy: Int = 0)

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
}

class FailAccount(message: String) : RuntimeException(message)
class Stopped : RuntimeException()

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

    fun runAccount(acc: Account): AccountResult {
        account = acc
        before = null
        after = null
        lastTap = null
        var failure = ""
        var shot = ""
        try {
            runSteps(scenario.steps, false)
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
        val checksCoins = scenario.steps.any { it.type == "coinsAfter" }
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
    }

    private fun pause(ms: Long) {
        check()
        if (ms > 0) device.sleep(ms)
        check()
    }

    private fun runSteps(steps: List<Step>, inBranch: Boolean) {
        steps.forEachIndexed { i, step -> runStep(step, nextVisible(steps, i), inBranch) }
    }

    /** The next button the scenario will look for; it shows whether the current tap worked. */
    private fun nextVisible(steps: List<Step>, i: Int): Target? {
        for (s in steps.drop(i + 1)) {
            if (s.target?.visual == true) return s.target
            if (s.type == "gesture" || s.type == "text") return null
        }
        return null
    }

    private fun fill(value: String) = value.replace("{login}", account.login).replace("{password}", account.password)

    private fun runStep(step: Step, next: Target?, inBranch: Boolean) {
        device.status("${account.login}: ${step.title}")
        if (step.type != "wait") pause(step.delayMs.toLong())
        when (step.type) {
            "gesture" -> gestureStep(step, next, inBranch)
            "text" -> textStep(step, inBranch)
            "wait" -> waitInterruptible(step.delayMs.toLong(), inBranch)
            "waitFor" -> step.target?.let { await(step, it, inBranch) }
            "back", "home" -> device.key(step.type)
            "launch" -> device.launch(step.value)
            "coinsBefore" -> before = readCoins(step, null)
            "coinsAfter" -> after = readCoins(step, before)
        }
    }

    private fun gestureStep(step: Step, next: Target?, inBranch: Boolean) {
        val target = step.target?.takeIf { it.visual }
        val found = if (target != null) {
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
        if (target != null && !inBranch) lastTap = step to target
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
        } else if (step.retap && target != null) {
            val until = device.now() + 10_000
            while (device.now() < until) {
                pause(500)
                device.refresh()
                if (device.locate(next) != null) return
            }
            val again = device.locate(target) ?: return
            device.gesture(step.strokes, step.screen, again)
        }
    }

    private fun textStep(step: Step, inBranch: Boolean) {
        val target = step.target?.takeIf { it.visual }
        if (step.strokes.isNotEmpty()) {
            val found = if (target != null) await(step, target, inBranch) ?: return else Found()
            device.gesture(step.strokes, step.screen, found)
            pause(700)
        }
        for (attempt in 1..3) {
            if (device.typeText(fill(step.value))) return
            pause(1000)
        }
        throw FailAccount("Не удалось ввести текст: выберите клавиатуру MacroPilot")
    }

    private fun waitInterruptible(ms: Long, inBranch: Boolean) {
        val until = device.now() + ms
        val runs = HashMap<String, Int>()
        while (device.now() < until) {
            pause(minOf(1000L, until - device.now()))
            if (!inBranch && scenario.popups.isNotEmpty()) {
                device.refresh()
                interrupts(scenario.popups, runs)
            }
        }
    }

    /** Waits for the target. Returns null when the step has to be skipped. */
    private fun await(step: Step, target: Target, inBranch: Boolean): Found? {
        val timeout = (if (step.timeoutSec > 0) step.timeoutSec else scenario.timeoutSec) * 1000L
        var deadline = device.now() + timeout
        val runs = HashMap<String, Int>()
        val manual = step.branches.filter { it.source == "manual" }
        val learned = step.branches.filter { it.source != "manual" }.toMutableList()
        var seen: Found? = null
        var aiTries = 0
        var pending: Branch? = null
        var popupsDue = 0L
        while (true) {
            check()
            device.refresh()
            if (!inBranch) {
                // Popups cost a full-screen search each, so weak phones check them once a second.
                val popups = if (device.now() >= popupsDue) scenario.popups else emptyList()
                if (popups.isNotEmpty()) popupsDue = device.now() + 1000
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
            if (device.now() < deadline) {
                pause(350)
                continue
            }
            val problem = "Не дождался: ${step.title}"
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
                        if (first?.visual == true) {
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
        fun add(list: List<Step>) = list.map { if (it.id == stepId) it.copy(branches = it.branches + branch) else it }
        scenario = scenario.copy(steps = add(scenario.steps), resetSteps = add(scenario.resetSteps))
        onLearned(scenario)
    }

    /** Runs the first branch whose sign is on screen; returns its "then", or null if none fired. */
    private fun interrupts(list: List<Branch>, runs: HashMap<String, Int>): String? {
        for (b in list) {
            val target = b.target?.takeIf { it.visual } ?: continue
            if ((runs[b.id] ?: 0) >= 5 || device.locate(target) == null) continue
            runs[b.id] = (runs[b.id] ?: 0) + 1
            device.status("Обход: ${b.name}")
            runSteps(b.steps, true)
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
            return b.then
        }
        return null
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
