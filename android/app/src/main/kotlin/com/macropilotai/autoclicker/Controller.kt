package com.macropilotai.autoclicker

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.widget.Toast
import com.macropilotai.autoclicker.engine.Account
import com.macropilotai.autoclicker.engine.AccountResult
import com.macropilotai.autoclicker.engine.Branch
import com.macropilotai.autoclicker.engine.Review
import com.macropilotai.autoclicker.engine.Runner
import com.macropilotai.autoclicker.engine.Scenario
import com.macropilotai.autoclicker.engine.Step
import com.macropilotai.autoclicker.engine.Stopped
import com.macropilotai.autoclicker.engine.Stroke
import com.macropilotai.autoclicker.engine.Target
import com.macropilotai.autoclicker.engine.deep
import com.macropilotai.autoclicker.engine.windowsInPlace
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.min

/** Running and recording of scenarios. */
@SuppressLint("StaticFieldLeak") // only the application context is kept
object Controller {
    private lateinit var context: Context
    lateinit var store: Store
        private set

    @Volatile
    private var phone: Phone? = null

    @Volatile
    var running = false
        private set

    var recording = false
        private set
    var smart = true
    private var teach = false
    private var live = false
    var optionalNext = false
    var colorNext = false
    private val optional = ArrayList<Branch>()

    @Volatile
    private var runner: Runner? = null
    private val recorded = ArrayList<Step>()
    private var lastStepAt = 0L
    private var current = Account("", "")
    private val answers = LinkedBlockingQueue<Review>()

    fun init(c: Context) {
        context = c.applicationContext
        store = Store(context)
        if (!store.prefs.getBoolean("windowsInPlace", false)) {
            fixWindows()
            store.prefs.edit().putBoolean("windowsInPlace", true).apply()
        }
    }

    /** Also needed after restoring a file saved by an older version. */
    fun fixWindows() = store.list().forEach { store.save(it.windowsInPlace()) }

    private fun overlay() = MacroService.instance?.overlay

    private fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    private fun missing(): String = when {
        MacroService.instance == null -> "Включите службу MacroPilot в спец. возможностях"
        CaptureService.instance == null -> "Разрешите захват экрана в приложении"
        else -> ""
    }

    /** Returns an error text, or an empty string when started. */
    fun start(): String {
        val error = missing()
        if (error.isNotEmpty()) return error
        if (running || recording) return "Уже идёт запуск или запись"
        val scenario = store.selected() ?: return "Нет сценария"
        if (scenario.steps.isEmpty()) return "В сценарии нет шагов"
        var accounts = store.accounts().ifEmpty { listOf(Account("", "")) }
        if (store.prefs.getBoolean("skipDone", false)) {
            val done = store.collectedLogins(scenario.id)
            accounts = accounts.filter { it.login.isEmpty() || it.login !in done }
            if (accounts.isEmpty()) return "Все аккаунты уже собраны за последние 12 часов"
        }
        val service = MacroService.instance!!
        val device = Phone(service, store)
        phone = device
        running = true
        overlay()?.showRunning()
        thread {
            // The game goes first: the search for buttons gets a lower priority.
            Process.setThreadPriority(5)
            run(device, scenario, accounts)
        }
        return ""
    }

    @Suppress("DEPRECATION")
    private fun run(device: Phone, scenario: Scenario, accounts: List<Account>) {
        val wake = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "macropilot:run")
        wake.acquire(12 * 3600_000L)
        val time = System.currentTimeMillis()
        val results = accounts.map { AccountResult(it.login, "pending") }.toMutableList()
        fun save() {
            val list = JSONArray()
            results.forEach {
                list.put(JSONObject().put("login", it.login).put("status", it.status).put("reason", it.reason)
                    .put("coinsBefore", it.coinsBefore).put("coinsAfter", it.coinsAfter).put("screenshot", it.screenshot))
            }
            store.saveReport(time.toString(), JSONObject().put("time", time).put("scenarioId", scenario.id)
                .put("scenario", scenario.name).put("results", list))
        }
        var message = "Готово"
        try {
            val runner = Runner(device, scenario) { store.save(it) }
            this.runner = runner
            save()
            accounts.forEachIndexed { i, account ->
                current = account
                results[i] = runner.runAccount(account)
                // Without a coin check a run without errors counts as done.
                if (account.login.isNotEmpty() && results[i].status != "failed") store.markCollected(scenario.id, account.login)
                save()
            }
            message = "Готово: успешно ${results.count { it.status == "success" }} из ${results.size}"
        } catch (_: Stopped) {
            message = "Остановлено"
        } catch (e: Exception) {
            message = "Ошибка: ${e.message}"
        } finally {
            if (wake.isHeld) wake.release()
            device.release()
            store.cleanup()
            MacroService.instance?.mainExecutorCompat {
                running = false
                phone = null
                runner = null
                if (live) {
                    live = false
                    recording = false
                }
                overlay()?.showIdle()
                toast(message)
            }
        }
    }

    private fun MacroService.mainExecutorCompat(block: () -> Unit) {
        android.os.Handler(mainLooper).post(block)
    }

    fun stop() {
        phone?.cancel()
        if (running) answers.offer(Review.Skip)
        if (recording && (teach || live)) finishRecording()
    }

    /** Called on the run thread; waits for the person to press a button. */
    fun review(problem: String): Review {
        answers.clear()
        val service = MacroService.instance ?: return Review.Fail(problem)
        android.os.Handler(service.mainLooper).post { service.overlay?.showReview(problem) }
        val minutes = store.prefs.getInt("askMinutes", 10).toLong()
        val answer = answers.poll(minutes, TimeUnit.MINUTES) ?: Review.Fail("Нет ответа человека: $problem")
        android.os.Handler(service.mainLooper).post { if (running) service.overlay?.showRunning() }
        return answer
    }

    fun answer(review: Review) {
        answers.offer(review)
    }

    fun startRecording(teachMode: Boolean) {
        val error = missing()
        if (error.isNotEmpty()) return toast(error)
        if (!teachMode && running) return toast("Сначала остановите запуск")
        if (!teachMode && store.selected() == null) return toast("Сначала создайте сценарий")
        teach = teachMode
        live = false
        recording = true
        if (!store.prefs.getBoolean("btnSmart", false)) smart = true
        recorded.clear()
        optional.clear()
        optionalNext = false
        colorNext = false
        lastStepAt = SystemClock.elapsedRealtime()
        if (!teachMode) current = store.accounts().firstOrNull() ?: Account("", "")
        overlay()?.showRecorder()
    }

    /** Pauses the run so that the person can show how to close what appeared. */
    fun startBypass() {
        if (!running || recording) return
        store.log("Пауза: добавляется обход на шаге ${runner?.position}")
        phone?.pause()
        live = true
        teach = false
        recording = true
        recorded.clear()
        optionalNext = false
        colorNext = false
        lastStepAt = SystemClock.elapsedRealtime()
        overlay()?.showBypass(runner?.position ?: "")
    }

    fun finishRecording(cancel: Boolean = false, rewind: String = "") {
        if (!recording) return
        recording = false
        val steps = recorded.toList()
        recorded.clear()
        if (live) {
            live = false
            val sign = steps.firstOrNull()?.target
            if (!cancel && sign?.visual == true) {
                runner?.addPopup(Branch(name = "Обход при запуске", target = sign, steps = steps))
                toast("Обход сохранён")
            } else if (!cancel && steps.isNotEmpty()) {
                toast("Обход не сохранён: нажмите на заметную кнопку (крестик)")
            }
            if (rewind.isNotEmpty()) runner?.rewind(rewind)
            store.log("Продолжаю")
            overlay()?.showRunning()
            phone?.resume()
            return
        }
        if (teach) {
            optional.forEach { runner?.addPopup(it) }
            optional.clear()
            overlay()?.showRunning()
            answers.offer(Review.Taught(steps))
            return
        }
        overlay()?.showIdle()
        val s = store.selected() ?: return
        val reset = store.prefs.getString("recordSection", "steps") == "reset"
        // "if:<step id>:yes|no" records into one path of a fork.
        val fork = (store.prefs.getString("recordSection", "steps") ?: "").split(":").takeIf { it.size == 3 }
        var list = (if (reset) s.resetSteps else s.steps).toMutableList()
        if (fork != null) {
            (s.steps + s.resetSteps).deep {
                if (it.id == fork[1]) list = (if (fork[2] == "yes") it.yes else it.no).toMutableList()
                it
            }
        }
        val at = store.prefs.getInt("recordAt", -1)
        // Old steps are replaced only when something new was really recorded.
        if (store.prefs.getBoolean("recordReplace", false) && at in 0 until list.size && steps.isNotEmpty()) {
            list.subList(at, list.size).clear()
        }
        list.addAll(if (at in 0..list.size) at else list.size, steps)
        val changed = if (fork != null) {
            fun put(all: List<Step>) = all.deep {
                when {
                    it.id != fork[1] -> it
                    fork[2] == "yes" -> it.copy(yes = list)
                    else -> it.copy(no = list)
                }
            }
            s.copy(steps = put(s.steps), resetSteps = put(s.resetSteps))
        } else if (reset) s.copy(resetSteps = list) else s.copy(steps = list)
        store.save(changed.copy(popups = changed.popups + optional))
        optional.clear()
        store.prefs.edit().putInt("recordAt", -1).putString("recordSection", "steps")
            .putBoolean("recordReplace", false).apply()
        toast("Записано шагов: ${steps.size}")
    }

    private fun elapsed(): Int {
        val now = SystemClock.elapsedRealtime()
        val gap = min(90_000L, now - lastStepAt).toInt()
        lastStepAt = now
        return gap
    }

    private fun add(step: Step) {
        recorded.add(step)
        overlay()?.status("Шаг ${recorded.size}: ${step.title}")
    }

    /** Stores a finished gesture and then repeats it in the game under the recording layer. */
    fun recordStep(strokes: List<Stroke>) {
        val service = MacroService.instance ?: return
        val screen = CaptureService.screenSize(context)
        val first = strokes.firstOrNull()?.points?.firstOrNull() ?: return
        val isTap = strokes.size == 1 && strokes[0].points.last()[2] < 500 &&
            strokes[0].points.all { abs(it[0] - first[0]) < 30 && abs(it[1] - first[1]) < 30 }
        // A tap on the navigation bar is saved as the button itself, wherever the bar puts it.
        val key = if (isTap) service.navKeyAt(first[0], first[1]) else null
        if (key != null) return recordKey(key)
        // The pause before the gesture, without the time of the gesture itself.
        val gap = (elapsed() - strokes.maxOf { it.points.last()[2] }).coerceAtLeast(0)
        var target: Target? = null
        val asOptional = isTap && optionalNext
        val byColor = isTap && colorNext
        if (byColor) {
            colorNext = false
            CaptureService.instance?.frame()?.let {
                target = Target("color", rect = intArrayOf(first[0], first[1], 1, 1), threshold = 0.88,
                    color = colorAt(it, first[0], first[1], screen.x))
            }
        } else if (isTap && (smart || asOptional || live)) {
            val element = service.elementAt(first[0], first[1])
            val bounds = element?.let { service.findElement(it.first, it.second, it.third) }
            // The picture is taken before the tap reaches the game.
            val frame = CaptureService.instance?.frame()
            // A window that is not always there is cut smaller, so less of the changing game is in the picture.
            val picture = frame?.let { buttonPicture(it, first[0], first[1], screen.x, if (asOptional) 0.042 else 0.06) }
            target = if (element != null && bounds != null && bounds.width() < screen.x / 2) {
                // Centred on the element, so both ways of finding it give the same shift.
                val middle = frame?.let { buttonPicture(it, bounds.centerX(), bounds.centerY(), screen.x) }
                Target("element", image = middle?.let { store.template(it.first) } ?: "",
                    nodeId = element.first, nodeText = element.second, nodeDesc = element.third,
                    rect = middle?.second ?: intArrayOf(bounds.left, bounds.top, bounds.width(), bounds.height()))
            } else {
                picture?.let {
                    // Optional windows and buttons that look alike are only searched at their own place.
                    val anywhere = !asOptional && !hasTwin(frame, it.first, it.second, screen.x)
                    Target("image", image = store.template(it.first), rect = it.second,
                        threshold = if (asOptional) 0.8 else 0.85, anywhere = anywhere)
                }
            }
        }
        // The first walk after a tap may meet a loading screen: remember how the joystick place looks.
        var soft = false
        if (!isTap && !live && smart && recorded.lastOrNull().let { it == null || it.type != "gesture" || it.retap }) {
            CaptureService.instance?.frame()?.let { buttonPicture(it, first[0], first[1], screen.x) }?.let {
                target = Target("image", image = store.template(it.first), rect = it.second,
                    threshold = 0.75, anywhere = false)
                soft = true
            }
        }
        // A long loading seen while recording makes the step wait longer during runs.
        val timeoutSec = if (target != null && !soft && gap > 20_000) (gap * 3 / 1000).coerceAtLeast(60) else 0
        val step = Step(name = if (isTap) "Нажатие" else "Жест", target = target, strokes = strokes,
            screen = intArrayOf(screen.x, screen.y), delayMs = if (target == null || soft) gap else 0,
            retap = target != null && !soft, soft = soft, timeoutSec = timeoutSec)
        keepShot(step.id, CaptureService.instance?.frame(), screen.x, screen.y)
        if (asOptional && target == null) {
            overlay()?.status("Не сохранено: нажмите на заметный крестик или кнопку")
        } else if (asOptional && target != null) {
            optionalNext = false
            val name = if (byColor) "Правило цвета" else "Необязательное окно"
            optional.add(Branch(name = "$name ${optional.size + 1}", target = target, steps = listOf(step)))
            overlay()?.status("Необязательный клик сохранён")
        } else {
            add(step)
        }
        val overlay = service.overlay
        overlay?.passThrough(true)
        thread {
            SystemClock.sleep(80)
            runCatching { service.perform(strokes) }
            // The pause before the next step starts when the game has received this one.
            lastStepAt = SystemClock.elapsedRealtime()
            android.os.Handler(service.mainLooper).post { overlay?.passThrough(false) }
        }
    }

    /** Saves "back", "home" or "recents" as a step and presses it. */
    fun recordKey(name: String) {
        val service = MacroService.instance ?: return
        optionalNext = false
        colorNext = false
        val title = when (name) {
            "home" -> "Домой"
            "recents" -> "Недавние"
            else -> "Назад"
        }
        val step = Step(type = name, name = "Кнопка «$title»", delayMs = elapsed(), afterMs = 1000)
        val screen = CaptureService.screenSize(context)
        keepShot(step.id, CaptureService.instance?.frame(), screen.x, screen.y)
        add(step)
        service.key(name)
    }

    /** Compressing takes a moment on a weak phone, so not on the thread that receives the touches. */
    private fun keepShot(stepId: String, frame: android.graphics.Bitmap?, w: Int, h: Int) {
        if (frame != null) thread { runCatching { store.saveStepShot(stepId, frame, w, h) } }
    }

    fun recordVariable(variable: String) {
        val value = if (variable == "{login}") current.login else current.password
        add(Step(type = "text", name = if (variable == "{login}") "Ввод логина" else "Ввод пароля", value = variable))
        lastStepAt = SystemClock.elapsedRealtime()
        if (value.isNotEmpty()) thread { Phone(MacroService.instance ?: return@thread, store).typeText(value) }
    }

    fun recordPause() {
        add(Step(type = "wait", name = "Пауза 3 с", delayMs = 3000))
        lastStepAt = SystemClock.elapsedRealtime()
    }

    /** kind: coins, appear, gone (end of loading) or fork. */
    fun recordArea(area: IntArray, kind: String) {
        val screen = CaptureService.screenSize(context)
        elapsed()
        if (kind == "coins") {
            val at = store.prefs.getInt("recordAt", -1)
            val old = store.selected()?.steps.orEmpty()
            val kept = if (store.prefs.getBoolean("recordReplace", false) && at >= 0) old.take(at) else old
            val had = (recorded + kept).any { it.type == "coinsBefore" }
            add(Step(type = if (had) "coinsAfter" else "coinsBefore",
                name = if (had) "Монеты после" else "Монеты до", region = area,
                screen = intArrayOf(screen.x, screen.y)))
            return
        }
        val frame = CaptureService.instance?.frame() ?: return
        val scale = frame.width.toDouble() / screen.x
        val l = (area[0] * scale).toInt().coerceIn(0, frame.width - 8)
        val t = (area[1] * scale).toInt().coerceIn(0, frame.height - 8)
        val crop = android.graphics.Bitmap.createBitmap(frame, l, t,
            (area[2] * scale).toInt().coerceIn(8, frame.width - l), (area[3] * scale).toInt().coerceIn(8, frame.height - t))
        val sign = Target("image", image = store.template(crop), rect = area)
        val step = when (kind) {
            "gone" -> Step(type = "waitGone", name = "Конец загрузки", afterMs = 3000,
                target = sign.copy(anywhere = false, threshold = 0.8))
            "fork" -> Step(type = "if", name = "Развилка", target = sign)
            else -> Step(type = "waitFor", name = "Ждать появления", target = sign, afterMs = 3000)
        }
        add(step)
        keepShot(step.id, frame, screen.x, screen.y)
        lastStepAt = SystemClock.elapsedRealtime()
        if (kind == "fork") toast("Пути «да» и «иначе» заполните в приложении")
    }

    fun snapshot() {
        val frame = CaptureService.instance?.frame() ?: return toast("Разрешите захват экрана в приложении")
        val screen = CaptureService.screenSize(context)
        store.shot(frame, screen.x, screen.y)
        toast("Снимок сохранён")
    }
}
