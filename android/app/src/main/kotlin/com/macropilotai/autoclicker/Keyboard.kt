package com.macropilotai.autoclicker

import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A keyboard that types account data into game fields. */
class Keyboard : InputMethodService() {
    companion object {
        @Volatile
        var instance: Keyboard? = null
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onCreateInputView(): View = Button(this).apply {
        text = "MacroPilot: сменить клавиатуру"
        setOnClickListener { (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker() }
    }

    override fun onEvaluateFullscreenMode() = false

    private fun <T> onMain(block: () -> T): T? {
        val done = CountDownLatch(1)
        var result: T? = null
        Handler(Looper.getMainLooper()).post {
            result = runCatching(block).getOrNull()
            done.countDown()
        }
        done.await(3, TimeUnit.SECONDS)
        return result
    }

    private fun ready() = currentInputStarted && currentInputConnection != null &&
        // Some game fields report no type; a shown keyboard then tells that a field is open.
        ((currentInputEditorInfo?.inputType ?: InputType.TYPE_NULL) != InputType.TYPE_NULL || isInputViewShown)

    /** Null when the field does not report its text. */
    private fun fieldText() = onMain {
        currentInputConnection?.getExtractedText(ExtractedTextRequest(), 0)?.text?.toString()
    }

    /** Removes the old login or password. Game fields often ignore "select all", so DEL is pressed too. */
    private fun clear() {
        onMain {
            currentInputConnection?.run {
                beginBatchEdit()
                performContextMenuAction(android.R.id.selectAll)
                commitText("", 1)
                endBatchEdit()
            }
        }
        SystemClock.sleep(120)
        val left = fieldText()
        onMain {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_MOVE_END)
            repeat((left?.length ?: 0).coerceIn(40, 100)) { sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL) }
            currentInputConnection?.deleteSurroundingText(200, 200)
        }
        SystemClock.sleep(200)
    }

    /** Replaces the text of the focused field. Must not be called on the main thread. */
    fun type(value: String): Boolean {
        // The field may open a moment after the tap, especially on a slow phone.
        var waited = 0
        while (onMain { ready() } != true) {
            if (waited >= 1500) return false
            SystemClock.sleep(100)
            waited += 100
        }
        clear()
        onMain { currentInputConnection?.commitText(value, 1) }
        SystemClock.sleep(200)
        val result = fieldText()
        if (result != null && result != value) {
            // The field did not take the text at once: type it key by key.
            clear()
            onMain { value.forEach { sendKeyChar(it) } }
            SystemClock.sleep(300)
        }
        onMain {
            currentInputConnection?.performEditorAction(EditorInfo.IME_ACTION_DONE)
            requestHideSelf(0)
        }
        return true
    }
}
