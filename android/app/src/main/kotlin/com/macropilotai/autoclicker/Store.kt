package com.macropilotai.autoclicker

import android.content.Context
import android.graphics.Bitmap
import com.macropilotai.autoclicker.engine.Account
import com.macropilotai.autoclicker.engine.Scenario
import com.macropilotai.autoclicker.engine.mapObjects
import com.macropilotai.autoclicker.engine.newId
import com.macropilotai.autoclicker.engine.stillCollected
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class Store(context: Context) {
    val prefs = context.getSharedPreferences("macro", Context.MODE_PRIVATE)
    private val scenarios = File(context.filesDir, "scenarios").apply { mkdirs() }
    private val images = File(context.filesDir, "images").apply { mkdirs() }
    private val reportDir = File(context.filesDir, "reports").apply { mkdirs() }

    val logFile = File(context.filesDir, "log.txt")
    val logging get() = prefs.getBoolean("log", true)

    @Synchronized
    fun log(text: String) {
        if (!logging) return
        // Keep only the recent half when the file grows: weak phones have little storage.
        if (logFile.length() > 150_000) logFile.writeText(logFile.readText().takeLast(60_000))
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        logFile.appendText("$time $text\n")
    }

    private val backupPrefs = listOf("accounts", "selected", "aiHint", "geminiModel", "skipDone", "collected", "askMinutes", "log", "btnSmart", "btnPause", "btnAppear")

    /** Scenarios, button pictures and accounts in one file. */
    fun backup(out: java.io.OutputStream) = java.util.zip.ZipOutputStream(out).use { zip ->
        fun add(name: String, bytes: ByteArray) {
            zip.putNextEntry(java.util.zip.ZipEntry(name))
            zip.write(bytes)
            zip.closeEntry()
        }
        scenarios.listFiles().orEmpty().filter { it.extension == "json" }.forEach { add("scenarios/${it.name}", it.readBytes()) }
        images.listFiles().orEmpty().filter { it.name.startsWith("tpl_") || it.name.startsWith("step_") }.forEach { add("images/${it.name}", it.readBytes()) }
        val saved = JSONObject()
        backupPrefs.forEach { key -> prefs.all[key]?.let { saved.put(key, it) } }
        add("prefs.json", saved.toString().toByteArray())
    }

    fun restore(input: java.io.InputStream) = java.util.zip.ZipInputStream(input).use { zip ->
        var count = 0
        while (true) {
            val entry = zip.nextEntry ?: break
            val name = File(entry.name).name
            when {
                entry.name.startsWith("scenarios/") -> File(scenarios, name).writeBytes(zip.readBytes())
                entry.name.startsWith("images/") -> File(images, name).writeBytes(zip.readBytes())
                entry.name == "prefs.json" -> {
                    val saved = JSONObject(String(zip.readBytes()))
                    val edit = prefs.edit()
                    saved.keys().forEach { k ->
                        when (val v = saved.get(k)) {
                            is Boolean -> edit.putBoolean(k, v)
                            is Int -> edit.putInt(k, v)
                            is String -> edit.putString(k, v)
                        }
                    }
                    edit.apply()
                }
                else -> continue
            }
            count++
        }
        require(count > 0) { "Это не файл настроек MacroPilot" }
    }

    private fun read(f: File) = runCatching { JSONObject(f.readText()) }.getOrNull()

    fun list(): List<Scenario> = scenarios.listFiles().orEmpty()
        .mapNotNull { f -> read(f)?.let { Scenario.from(it) } }.sortedBy { it.name.lowercase() }

    fun load(id: String): Scenario? = read(File(scenarios, "$id.json"))?.let { Scenario.from(it) }

    fun save(s: Scenario) {
        // Write to a temporary file first: a killed process must not leave half a scenario.
        val tmp = File(scenarios, "${s.id}.tmp")
        tmp.writeText(s.toJson().toString())
        tmp.renameTo(File(scenarios, "${s.id}.json"))
    }

    fun delete(id: String) {
        File(scenarios, "$id.json").delete()
    }

    fun selected(): Scenario? = load(prefs.getString("selected", "") ?: "") ?: list().firstOrNull()

    fun accounts(): List<Account> = runCatching {
        JSONArray(prefs.getString("accounts", "[]")).mapObjects { Account(it.optString("login"), it.optString("password")) }
    }.getOrDefault(emptyList()).filter { it.login.isNotEmpty() }

    private fun collected() = runCatching { JSONObject(prefs.getString("collected", "{}")!!) }.getOrDefault(JSONObject())

    /** Logins of the scenario collected less than 12 hours ago. */
    fun collectedLogins(scenarioId: String): Set<String> {
        val all = collected()
        val now = System.currentTimeMillis()
        return all.keys().asSequence()
            .filter { it.startsWith("$scenarioId/") && stillCollected(all.optLong(it), now) }
            .map { it.removePrefix("$scenarioId/") }.toSet()
    }

    fun markCollected(scenarioId: String, login: String) {
        val all = collected()
        val now = System.currentTimeMillis()
        all.keys().asSequence().toList().forEach { if (!stillCollected(all.optLong(it), now)) all.remove(it) }
        all.put("$scenarioId/$login", now)
        prefs.edit().putString("collected", all.toString()).apply()
    }

    private fun png(prefix: String, bitmap: Bitmap): String {
        val f = File(images, "${prefix}_${newId()}.png")
        f.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return f.absolutePath
    }

    fun template(bitmap: Bitmap) = png("tpl", bitmap)

    /** The screen size is kept in the name so the editor can convert picture pixels to screen pixels. */
    fun shot(bitmap: Bitmap, screenW: Int, screenH: Int) =
        png("shot_${System.currentTimeMillis()}_${screenW}x$screenH", bitmap)

    fun errorShot(bitmap: Bitmap, screenW: Int, screenH: Int) =
        png("err_${System.currentTimeMillis()}_${screenW}x$screenH", bitmap)

    /** The whole screen as it looked when a step was recorded or first worked. */
    fun stepShot(stepId: String): File? =
        images.listFiles()?.firstOrNull { it.name.startsWith("step_${stepId}_") }

    fun saveStepShot(stepId: String, bitmap: Bitmap, screenW: Int, screenH: Int) {
        val f = File(images, "step_${stepId}_${screenW}x${screenH}_.jpg")
        f.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it) }
    }

    fun shots(): List<String> = images.listFiles().orEmpty().filter { !it.name.startsWith("tpl_") }
        .sortedByDescending { it.lastModified() }.map { it.absolutePath }

    fun saveReport(id: String, report: JSONObject) = File(reportDir, "$id.json").writeText(report.toString())

    fun reports(): List<String> = reportDir.listFiles().orEmpty().sortedByDescending { it.name }.map { it.readText() }

    /** Keeps storage small on weak phones. */
    fun cleanup() {
        reportDir.listFiles().orEmpty().sortedByDescending { it.name }.drop(30).forEach { it.delete() }
        val files = images.listFiles().orEmpty().sortedByDescending { it.lastModified() }
        files.filter { it.name.startsWith("shot_") }.drop(30).forEach { it.delete() }
        files.filter { it.name.startsWith("err_") }.drop(20).forEach { it.delete() }
        val used = scenarios.listFiles().orEmpty().joinToString { it.readText().replace("\\/", "/") }
        // Fresh templates may belong to an edit that is not saved yet.
        val old = System.currentTimeMillis() - 24 * 3600_000L
        files.filter { it.name.startsWith("tpl_") && it.lastModified() < old && !used.contains(it.name) }
            .forEach { it.delete() }
        files.filter { it.name.startsWith("step_") && it.lastModified() < old && !used.contains(it.name.split("_")[1]) }
            .forEach { it.delete() }
    }
}
