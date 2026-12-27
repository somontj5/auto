package com.macropilotai.autoclicker

import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.inputmethod.EditorInfo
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

    /** Replaces the text of the focused field. Must not be called on the main thread. */
    fun type(value: String): Boolean {
        val done = CountDownLatch(1)
        var ok = false
        Handler(Looper.getMainLooper()).post {
            val input = currentInputConnection
            if (input != null && currentInputStarted) {
                input.performContextMenuAction(android.R.id.selectAll)
                ok = input.commitText(value, 1)
                input.performEditorAction(EditorInfo.IME_ACTION_DONE)
                requestHideSelf(0)
            }
            done.countDown()
        }
        done.await(3, TimeUnit.SECONDS)
        return ok
    }
}
