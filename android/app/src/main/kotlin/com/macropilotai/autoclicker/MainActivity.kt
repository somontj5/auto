package com.macropilotai.autoclicker

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import com.macropilotai.autoclicker.engine.Scenario
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import org.json.JSONObject
import kotlin.math.min

class MainActivity : FlutterActivity() {
    private var captureResult: MethodChannel.Result? = null
    private var fileResult: MethodChannel.Result? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        Controller.init(this)
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "macro").setMethodCallHandler { call, result ->
            val store = Controller.store
            when (call.method) {
                "status" -> result.success(status())
                "openAccessibility" -> open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), result)
                "openKeyboards" -> open(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS), result)
                "openAppSettings" -> open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")), result)
                "pickKeyboard" -> {
                    inputManager().showInputMethodPicker()
                    result.success(null)
                }
                "requestCapture" -> {
                    captureResult = result
                    val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    @Suppress("DEPRECATION")
                    startActivityForResult(manager.createScreenCaptureIntent(), 7)
                }
                "showPanel" -> {
                    val overlay = MacroService.instance?.overlay
                    if (overlay != null && !Controller.running && !Controller.recording) overlay.showIdle()
                    result.success(overlay != null)
                }
                "minimize" -> {
                    moveTaskToBack(true)
                    result.success(null)
                }
                "list" -> result.success(store.list().map { it.toJson().toString() })
                "save" -> {
                    store.save(Scenario.from(JSONObject(call.arguments as String)))
                    result.success(null)
                }
                "delete" -> {
                    store.delete(call.arguments as String)
                    result.success(null)
                }
                "shots" -> result.success(store.shots())
                "stepShot" -> result.success(store.stepShot(call.arguments as String)?.path ?: "")
                "crop" -> result.success(crop(call.argument<String>("path")!!, call.argument<List<Int>>("rect")!!,
                    call.argument<List<Int>>("screen")!!))
                "pixel" -> result.success(pixel(call.argument<String>("path")!!, call.argument<List<Int>>("at")!!,
                    call.argument<List<Int>>("screen")!!))
                "reports" -> result.success(store.reports())
                "log" -> result.success(if (store.logFile.exists()) store.logFile.readText().takeLast(30_000) else "")
                "clearLog" -> {
                    store.logFile.delete()
                    result.success(null)
                }
                "backup", "restore" -> {
                    fileResult = result
                    val save = call.method == "backup"
                    val intent = Intent(if (save) Intent.ACTION_CREATE_DOCUMENT else Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType(if (save) "application/zip" else "*/*")
                    if (save) intent.putExtra(Intent.EXTRA_TITLE, "macropilot-backup.zip")
                    @Suppress("DEPRECATION")
                    startActivityForResult(intent, if (save) 8 else 9)
                }
                "apps" -> result.success(apps())
                "getPrefs" -> result.success(store.prefs.all)
                "setPrefs" -> {
                    val edit = store.prefs.edit()
                    (call.arguments as Map<*, *>).forEach { (k, v) ->
                        when (v) {
                            is Boolean -> edit.putBoolean(k as String, v)
                            is Int -> edit.putInt(k as String, v)
                            is String -> edit.putString(k as String, v)
                        }
                    }
                    edit.apply()
                    result.success(null)
                }
                else -> result.notImplemented()
            }
        }
    }

    private fun open(intent: Intent, result: MethodChannel.Result) {
        startActivity(intent)
        result.success(null)
    }

    private fun inputManager() = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager

    private fun status(): Map<String, Any> {
        val screen = CaptureService.screenSize(this)
        val selected = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) ?: ""
        return mapOf(
            "accessibility" to (MacroService.instance != null),
            "capture" to (CaptureService.instance != null),
            "keyboardEnabled" to inputManager().enabledInputMethodList.any { it.packageName == packageName },
            "keyboardSelected" to selected.startsWith("$packageName/"),
            "running" to Controller.running,
            "shortSide" to min(screen.x, screen.y),
        )
    }

    /** Cuts a button picture out of a saved screenshot; rect is in picture pixels. */
    private fun crop(path: String, rect: List<Int>, screen: List<Int>): Map<String, Any>? {
        val source = BitmapFactory.decodeFile(path) ?: return null
        val l = rect[0].coerceIn(0, source.width - 8)
        val t = rect[1].coerceIn(0, source.height - 8)
        val w = rect[2].coerceIn(8, source.width - l)
        val h = rect[3].coerceIn(8, source.height - t)
        val scale = source.width.toDouble() / screen[0]
        return mapOf(
            "image" to Controller.store.template(Bitmap.createBitmap(source, l, t, w, h)),
            "rect" to listOf(l, t, w, h).map { (it / scale).toInt() },
        )
    }

    /** Colour and screen position of a point chosen on a saved screenshot. */
    private fun pixel(path: String, at: List<Int>, screen: List<Int>): Map<String, Any>? {
        val source = BitmapFactory.decodeFile(path) ?: return null
        val scale = source.width.toDouble() / screen[0]
        val x = (at[0] / scale).toInt()
        val y = (at[1] / scale).toInt()
        return mapOf("color" to colorAt(source, x, y, screen[0]), "rect" to listOf(x, y, 1, 1))
    }

    private fun apps(): List<Map<String, String>> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(intent, 0)
            .map { mapOf("label" to it.loadLabel(packageManager).toString(), "package" to it.activityInfo.packageName) }
            .sortedBy { it["label"]!!.lowercase() }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 8 || requestCode == 9) {
            val uri = data?.data
            val message = if (resultCode != Activity.RESULT_OK || uri == null) "Отменено" else runCatching {
                if (requestCode == 8) {
                    Controller.store.backup(contentResolver.openOutputStream(uri)!!)
                    "Настройки сохранены в файл"
                } else {
                    Controller.store.restore(contentResolver.openInputStream(uri)!!)
                    Controller.fixWindows()
                    "Настройки восстановлены"
                }
            }.getOrElse { "Ошибка: ${it.message}" }
            fileResult?.success(message)
            fileResult = null
            return
        }
        if (requestCode != 7) return
        val ok = resultCode == Activity.RESULT_OK && data != null
        if (ok) {
            val intent = Intent(this, CaptureService::class.java).putExtra("code", resultCode).putExtra("data", data)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        }
        captureResult?.success(ok)
        captureResult = null
    }
}
