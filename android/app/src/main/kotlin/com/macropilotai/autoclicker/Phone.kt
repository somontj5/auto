package com.macropilotai.autoclicker

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.SystemClock
import android.util.Base64
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.macropilotai.autoclicker.engine.AiAction
import com.macropilotai.autoclicker.engine.AiTask
import com.macropilotai.autoclicker.engine.Device
import com.macropilotai.autoclicker.engine.Found
import com.macropilotai.autoclicker.engine.Gray
import com.macropilotai.autoclicker.engine.Match
import com.macropilotai.autoclicker.engine.Matcher
import com.macropilotai.autoclicker.engine.Review
import com.macropilotai.autoclicker.engine.Stroke
import com.macropilotai.autoclicker.engine.Target
import com.macropilotai.autoclicker.engine.colorClose
import com.macropilotai.autoclicker.engine.place
import com.macropilotai.autoclicker.engine.sameScreen
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

fun Bitmap.gray(): Gray {
    val px = IntArray(width * height)
    getPixels(px, 0, width, 0, 0, width, height)
    for (i in px.indices) {
        val c = px[i]
        px[i] = (((c shr 16) and 255) * 77 + ((c shr 8) and 255) * 150 + (c and 255) * 29) shr 8
    }
    return Gray(width, height, px)
}

/** A square around the point, used as the picture of a button. Null when the area is flat. */
/** Average colour of a few pixels around a screen point. */
fun colorAt(frame: Bitmap, x: Int, y: Int, screenW: Int): Int {
    val scale = frame.width.toDouble() / screenW
    val cx = (x * scale).toInt().coerceIn(2, frame.width - 3)
    val cy = (y * scale).toInt().coerceIn(2, frame.height - 3)
    var r = 0
    var g = 0
    var b = 0
    for (dy in -2..2) for (dx in -2..2) {
        val c = frame.getPixel(cx + dx, cy + dy)
        r += (c shr 16) and 255
        g += (c shr 8) and 255
        b += c and 255
    }
    return ((r / 25) shl 16) or ((g / 25) shl 8) or (b / 25)
}

/** True when the same picture is also somewhere else, like the equal arrows in a list. */
fun hasTwin(frame: Bitmap, picture: Bitmap, rect: IntArray, screenW: Int): Boolean {
    val scale = frame.width.toDouble() / screenW
    val img = frame.gray()
    val l = (rect[0] * scale).roundToInt()
    val t = (rect[1] * scale).roundToInt()
    for (y in max(0, t) until min(img.h, t + picture.height))
        for (x in max(0, l) until min(img.w, l + picture.width)) img.px[y * img.w + x] = 0
    return Matcher.find(img, picture.gray(), l, t, 0.85, true) != null
}

fun buttonPicture(frame: Bitmap, x: Int, y: Int, screenW: Int, size: Double = 0.06): Pair<Bitmap, IntArray>? {
    val scale = frame.width.toDouble() / screenW
    val r = max(8, (min(frame.width, frame.height) * size).toInt())
    val l = ((x * scale).toInt() - r).coerceIn(0, max(0, frame.width - 2 * r))
    val t = ((y * scale).toInt() - r).coerceIn(0, max(0, frame.height - 2 * r))
    val crop = Bitmap.createBitmap(frame, l, t, min(2 * r, frame.width - l), min(2 * r, frame.height - t))
    if (crop.gray().contrast() < 12) return null
    val rect = intArrayOf((l / scale).roundToInt(), (t / scale).roundToInt(),
        (crop.width / scale).roundToInt(), (crop.height / scale).roundToInt())
    return crop to rect
}

/** Brightness in 32x18 points spread over the picture. */
fun screenGrid(b: Bitmap): IntArray = IntArray(32 * 18) {
    val c = b.getPixel((it % 32 * 2 + 1) * b.width / 64, (it / 32 * 2 + 1) * b.height / 36)
    (((c shr 16) and 255) * 77 + ((c shr 8) and 255) * 150 + (c and 255) * 29) shr 8
}

class Phone(private val service: MacroService, private val store: Store) : Device {
    @Volatile
    private var stop = false

    // While the person adds a bypass, the run stands still and its timeouts do not count.
    @Volatile
    private var pausedAt = 0L

    @Volatile
    private var pausedTotal = 0L

    fun pause() {
        if (pausedAt == 0L) pausedAt = SystemClock.elapsedRealtime()
    }

    fun resume() {
        if (pausedAt != 0L) pausedTotal += SystemClock.elapsedRealtime() - pausedAt
        pausedAt = 0L
    }

    private fun hold() {
        while (!stop && pausedAt != 0L) SystemClock.sleep(100)
    }
    private var gray: Gray? = null
    private var grayOf: Bitmap? = null
    private val templates = HashMap<String, Gray?>()
    // A still screen (loading, lag) gives the same frame: do not search it again.
    private val found = HashMap<Target, Found?>()
    private val scores = HashMap<Target, Int>()
    private val lines = ArrayDeque<String>()
    // Where a picture was last found: looking there first saves a whole-screen search.
    private val lastAt = HashMap<String, IntArray>()
    private val shotsKept = HashSet<String>()
    private val grids = HashMap<String, IntArray?>()
    private val small = HashMap<String, Gray>()
    private val reader = lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val recognizer by reader

    /** Frees the memory of text recognition after a run. */
    fun release() {
        if (reader.isInitialized()) recognizer.close()
        templates.clear()
        grids.clear()
        small.clear()
        found.clear()
        gray = null
        grayOf = null
    }

    fun cancel() {
        stop = true
    }

    override val stopped get() = stop
    override fun now() = (if (pausedAt != 0L) pausedAt else SystemClock.elapsedRealtime()) - pausedTotal

    override fun sleep(ms: Long) {
        hold()
        val until = now() + ms
        while (!stop && now() < until) SystemClock.sleep(min(100L, until - now()))
    }

    private fun frame(): Bitmap? = CaptureService.instance?.frame()

    override fun refresh() {
        hold()
        val f = frame()
        if (f !== grayOf) {
            grayOf = f
            gray = null
            found.clear()
        }
    }

    private fun screen() = CaptureService.screenSize(service)
    override fun screenSize(): IntArray = screen().let { intArrayOf(it.x, it.y) }

    private fun ocr(bitmap: Bitmap): Text? = runCatching {
        Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)), 10, TimeUnit.SECONDS)
    }.getOrNull()

    private fun offset(target: Target, found: Rect): Found {
        val r = target.rect ?: return Found()
        return Found(found.centerX() - (r[0] + r[2] / 2), found.centerY() - (r[1] + r[3] / 2), r)
    }

    override fun locate(target: Target): Found? {
        if (target.mode != "element" && grayOf != null && found.containsKey(target)) return found[target]
        val result = search(target)
        if (target.mode != "element" && grayOf != null) found[target] = result
        return result
    }

    override fun describe(target: Target): String = when {
        grayOf == null && frame() == null -> "Нет картинки экрана: включите захват заново"
        target.mode == "color" -> "Цвет в точке ${target.rect?.get(0)},${target.rect?.get(1)} не совпал"
        target.mode == "image" -> scores[target]?.let { "Похоже на $it% (нужно ${(target.threshold * 100).toInt()}%)" } ?: ""
        target.mode == "text" -> "Ищу текст «${target.text}»"
        else -> "Ищу элемент Android «${target.nodeText.ifEmpty { target.nodeDesc.ifEmpty { target.nodeId } }}»"
    }

    private fun search(target: Target): Found? {
        if (target.mode == "element") {
            service.findElement(target.nodeId, target.nodeText, target.nodeDesc)?.let { return offset(target, it) }
            // Games often hide their elements: then the picture taken during recording is looked for.
            return if (target.image.isEmpty()) null else search(target.copy(mode = "image", anywhere = false))
        }
        val frame = grayOf ?: frame()?.also { grayOf = it } ?: return null
        val scale = frame.width.toDouble() / screen().x
        if (target.mode == "color") {
            val r = target.rect ?: return null
            return if (colorClose(colorAt(frame, r[0], r[1], screen().x), target.color, target.threshold)) Found() else null
        }
        if (target.mode == "text") {
            val line = ocr(frame)?.textBlocks?.flatMap { it.lines }
                ?.firstOrNull { it.text.contains(target.text, true) } ?: return null
            val b = line.boundingBox ?: return null
            return offset(target, Rect((b.left / scale).toInt(), (b.top / scale).toInt(),
                (b.right / scale).toInt(), (b.bottom / scale).toInt()))
        }
        val tpl = templates.getOrPut(target.image) { BitmapFactory.decodeFile(target.image)?.gray() } ?: return null
        val r = target.rect ?: intArrayOf(0, 0, 0, 0)
        val anywhere = target.anywhere || target.rect == null
        val x = (r[0] * scale).roundToInt()
        val y = (r[1] * scale).roundToInt()
        var match = inPlace(frame, target.image, tpl, x, y, target.threshold)
        if (match == null && anywhere) {
            match = lastAt[target.image]?.let { inPlace(frame, target.image, tpl, it[0], it[1], target.threshold) }
                ?: Matcher.find(gray ?: frame.gray().also { gray = it }, tpl, x, y, target.threshold, true)
        }
        match?.let { lastAt[target.image] = intArrayOf(it.x, it.y) }
        scores[target] = (Matcher.lastScore * 100).toInt().coerceAtLeast(0)
        val m = match ?: return null
        if (target.rect == null) return Found()
        return Found((m.x / scale).roundToInt() - r[0], (m.y / scale).roundToInt() - r[1], r)
    }

    override fun gesture(strokes: List<Stroke>, screen: IntArray?, shift: Found) {
        hold()
        if (stop) return
        val now = screen()
        val moved = place(strokes, screen, intArrayOf(now.x, now.y), shift)
        val start = moved.firstOrNull()?.points?.firstOrNull()
        if (start != null && (start[0] !in 0 until now.x || start[1] !in 0 until now.y)) {
            status("Точка ${start[0]},${start[1]} вне экрана ${now.x}×${now.y}, не нажимаю")
            return
        }
        val overlay = service.overlay
        val covered = overlay?.covers(moved) == true
        if (covered) overlay?.passThrough(true)
        var accepted = service.perform(moved)
        // A refused tap did nothing at all, so it is safe to send it once more.
        if (!accepted && moved.all { it.points.last()[2] < 500 }) {
            SystemClock.sleep(700)
            accepted = service.perform(moved)
        }
        val from = moved.firstOrNull()?.points?.firstOrNull()
        val to = moved.firstOrNull()?.points?.lastOrNull()
        if (from != null && to != null) {
            val tap = abs(from[0] - to[0]) + abs(from[1] - to[1]) < 30
            status((if (tap) "Нажал ${from[0]},${from[1]}" else "Свайп ${from[0]},${from[1]} → ${to[0]},${to[1]}") +
                if (accepted) "" else " — телефон не принял жест")
        }
        if (covered) overlay?.passThrough(false)
    }

    override fun typeText(text: String): Boolean {
        hold()
        val ok = Keyboard.instance?.type(text) == true || service.setFocusedText(text)
        // Let the field close before the next tap, otherwise the password can land in the login field.
        status(if (ok) "Текст введён" else "Поле ввода не открыто")
        if (ok) sleep(600)
        return ok
    }

    private val closeWords = listOf("close", "close ad", "skip", "skip ad", "no thanks", "not now", "later", "закрыть", "пропустить")

    override fun closeButton(): Boolean {
        // Advertisements are often ordinary Android windows with named buttons.
        var bounds: Rect? = null
        for (word in listOf("Close", "Close ad", "Close Ad", "Skip", "Закрыть", "Пропустить")) {
            bounds = service.findElement("", "", word) ?: service.findElement("", word, "")
            if (bounds != null) break
        }
        var x = bounds?.centerX()
        var y = bounds?.centerY()
        if (x == null) {
            // Inside the game everything is a picture; only Latin words can be read from it.
            val frame = frame() ?: return false
            val box = ocr(frame)?.textBlocks?.flatMap { it.lines }
                ?.firstOrNull { it.text.trim().trim('!', '.', '>').trim().lowercase() in closeWords }
                ?.boundingBox ?: return false
            val scale = frame.width.toDouble() / screen().x
            x = (box.centerX() / scale).toInt()
            y = (box.centerY() / scale).toInt()
        }
        gesture(listOf(Stroke.tap(x, y!!)), null, Found())
        return true
    }
    override fun key(name: String) = service.key(name)

    override fun launch(pkg: String) {
        service.packageManager.getLaunchIntentForPackage(pkg)?.let {
            service.startActivity(it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    override fun readText(region: IntArray, screen: IntArray?): String {
        val frame = frame() ?: return ""
        val scale = frame.width.toDouble() / (screen?.get(0) ?: screen().x)
        val l = (region[0] * scale).toInt().coerceIn(0, frame.width - 1)
        val t = (region[1] * scale).toInt().coerceIn(0, frame.height - 1)
        val w = (region[2] * scale).toInt().coerceIn(1, frame.width - l)
        val h = (region[3] * scale).toInt().coerceIn(1, frame.height - t)
        val crop = Bitmap.createBitmap(frame, l, t, w, h)
        // Small digits are recognised much better when enlarged.
        return ocr(Bitmap.createScaledBitmap(crop, max(32, w * 3), max(32, h * 3), true))?.text ?: ""
    }

    override val aiAvailable get() = !store.prefs.getString("geminiKey", "").isNullOrBlank()

    override fun askAi(task: AiTask): AiAction? = runCatching { request(task) }
        .getOrElse { AiAction("fail", reason = "Ошибка Gemini: ${it.message}".take(150)) }

    private fun picture(bitmap: Bitmap): JSONObject {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 70, out)
        return JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg")
            .put("data", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)))
    }

    private fun request(task: AiTask): AiAction {
        val frame = frame() ?: return AiAction("fail", reason = "Нет изображения экрана")
        val hint = store.prefs.getString("aiHint", "") ?: ""
        val parts = JSONArray()
        fun text(t: String) = parts.put(JSONObject().put("text", t))
        fun image(label: String, bitmap: Bitmap?) {
            if (bitmap == null) return
            text(label)
            parts.put(picture(bitmap))
        }
        // Half size is enough to recognise a screen and costs less traffic.
        fun recorded(id: String?) = id?.let { store.stepShot(it) }
            ?.let { BitmapFactory.decodeFile(it.path, BitmapFactory.Options().apply { inSampleSize = 2 }) }
        text("Ты управляешь Android-игрой (экран горизонтальный) через автокликер.\n" +
            "ЦЕЛЬ СЦЕНАРИЯ: ${task.goal}\n" + (if (hint.isBlank()) "" else "ПОДСКАЗКА ЧЕЛОВЕКА: $hint\n") +
            "ШАГИ СЦЕНАРИЯ:\n${task.plan}\n" +
            (if (task.tried.isEmpty()) "" else "ТЫ УЖЕ ПРОБОВАЛ (не помогло или помогло частично, не повторяй впустую):\n" +
                task.tried.joinToString("\n") + "\n") +
            "Сценарий застрял на шаге, отмеченном СЕЙЧАС: нужной кнопки на экране не видно. " +
            "Выбери ОДНО следующее действие, чтобы дойти до этой кнопки: закрыть окно или рекламу, открыть нужное меню, " +
            "подойти персонажем (swipe по джойстику), подождать загрузку, ввести логин или пароль в открытое поле.")
        image("ЭКРАН СЕЙЧАС (координаты давай по этой картинке):", frame)
        image("Так экран выглядел на этом шаге при записи:", recorded(task.stepId))
        task.target?.image?.takeIf { it.isNotEmpty() }?.let { image("Кнопка, которую ждёт шаг:", BitmapFactory.decodeFile(it)) }
        image("Так выглядит следующий шаг (если он уже на экране, выбери goto):", recorded(task.nextId))
        text("Запрещено покупать, тратить, удалять и менять настройки аккаунта. Ответь только JSON: " +
            "{\"action\":\"tap|long|swipe|back|wait|login|password|goto|skip|fail\",\"x\":0,\"y\":0,\"x2\":0,\"y2\":0," +
            "\"seconds\":0,\"step\":0,\"reason\":\"кратко\"}. Координаты от 0 до 1000 по ширине и высоте первой картинки. " +
            "goto — продолжить с шага номер step; skip — этот шаг уже не нужен; fail — помочь нельзя.")
        val body = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json"))
        val model = store.prefs.getString("geminiModel", "gemini-3.5-flash-lite")
        val c = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 45_000
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("x-goog-api-key", store.prefs.getString("geminiKey", "")!!.trim())
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        if (c.responseCode != 200) return AiAction("fail", reason = "Gemini: код ${c.responseCode}")
        val reply = JSONObject(c.inputStream.bufferedReader().readText()).getJSONArray("candidates")
            .getJSONObject(0).getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text")
        val o = JSONObject(reply.substring(reply.indexOf('{'), reply.lastIndexOf('}') + 1))
        val s = screen()
        fun x(k: String) = (o.optDouble(k, 0.0) / 1000 * s.x).toInt().coerceIn(0, s.x - 1)
        fun y(k: String) = (o.optDouble(k, 0.0) / 1000 * s.y).toInt().coerceIn(0, s.y - 1)
        return AiAction(o.optString("action", "fail"), x("x"), y("y"), x("x2"), y("y2"), o.optString("reason"),
            o.optInt("seconds"), o.optInt("step"))
    }

    override fun landmark(x: Int, y: Int): Target {
        val picture = frame()?.let { buttonPicture(it, x, y, screen().x) } ?: return Target()
        // Looked for only at its place: a learned solution must not fire on a look-alike elsewhere.
        return Target("image", image = store.template(picture.first), rect = picture.second, anywhere = false)
    }

    override fun looksLike(stepId: String): Boolean {
        val saved = grids.getOrPut(stepId) {
            store.stepShot(stepId)?.let { BitmapFactory.decodeFile(it.path) }?.let { screenGrid(it) }
        } ?: return false
        return frame()?.let { sameScreen(saved, screenGrid(it)) } == true
    }

    /**
     * Search at the recorded place. Only that part of the screen is read, and a big picture
     * (a loading screen) is compared at a smaller size, so weak phones are not slowed down.
     */
    private fun inPlace(frame: Bitmap, key: String, tpl: Gray, x: Int, y: Int, threshold: Double): Match? {
        var k = 1
        while (tpl.w * tpl.h / (k * k) > 20_000) k *= 2
        val l = (x - 6 * k).coerceIn(0, frame.width - 1)
        val t = (y - 6 * k).coerceIn(0, frame.height - 1)
        val w = min(tpl.w + 12 * k, frame.width - l)
        val h = min(tpl.h + 12 * k, frame.height - t)
        if (w < tpl.w || h < tpl.h) return null
        fun shrink(g: Gray): Gray {
            var out = g
            var f = k
            while (f > 1) {
                out = out.half()
                f /= 2
            }
            return out
        }
        val part = shrink(Bitmap.createBitmap(frame, l, t, w, h).gray())
        val m = Matcher.find(part, if (k == 1) tpl else small.getOrPut(key) { shrink(tpl) },
            (x - l) / k, (y - t) / k, threshold, false) ?: return null
        return Match(m.x * k + l, m.y * k + t, m.score)
    }

    override fun keepShot(stepId: String) {
        if (!shotsKept.add(stepId) || store.stepShot(stepId) != null) return
        val screen = screen()
        frame()?.let { store.saveStepShot(stepId, it, screen.x, screen.y) }
    }

    override fun review(problem: String): Review = Controller.review(problem)
    override fun status(text: String) {
        if (!store.logging) return
        store.log(text)
        // The last three lines stay on screen.
        lines.addLast(text)
        while (lines.size > 3) lines.removeFirst()
        service.overlay?.status(lines.joinToString("\n"))
    }

    override fun errorShot(): String = frame()?.let { store.errorShot(it, screen().x, screen().y) } ?: ""
}
