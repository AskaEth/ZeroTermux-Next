package dev.zerotermux.terminal

import android.app.Instrumentation
import android.content.Intent
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import dev.zerotermux.MainActivity
import org.connectbot.terminal.ImeInputView
import org.connectbot.terminal.KeyboardHandler
import org.connectbot.terminal.TerminalEmulatorFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Drop the OS show call but retain Android's real view, focus and callback queue. */
internal object ImeShowCheck {
    fun run(instrumentation: Instrumentation) {
        fun <T> onMain(block: () -> T): T {
            val task = FutureTask<T> { block() }
            instrumentation.runOnMainSync(task)
            return task.get()
        }
        val activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        val emulator = TerminalEmulatorFactory.create(
            looper = Looper.getMainLooper(),
            initialRows = 4,
            initialCols = 20,
            onKeyboardInput = {},
        )
        try {
            val other = onMain {
                View(activity).apply {
                    isFocusableInTouchMode = true
                    activity.addContentView(this, ViewGroup.LayoutParams(2, 2))
                }
            }
            fun scenario(name: String, expected: Int, afterFirst: (ImeInputView) -> Unit) {
                val first = CountDownLatch(1)
                val calls = AtomicInteger()
                val editor = onMain {
                    ImeInputView(
                        activity,
                        KeyboardHandler(emulator),
                        onShowKeyboard = {
                            calls.incrementAndGet()
                            first.countDown()
                        },
                        onHideKeyboard = {},
                    ).apply {
                        activity.addContentView(this, ViewGroup.LayoutParams(2, 2))
                        showIme()
                    }
                }
                try {
                    check(first.await(10, TimeUnit.SECONDS)) { "$name: initial request missing" }
                    onMain { afterFirst(editor) }
                    // Wait past two retry intervals to also catch an unbounded loop.
                    val settled = CountDownLatch(1)
                    activity.window.decorView.postDelayed({ settled.countDown() }, 1500L)
                    check(settled.await(10, TimeUnit.SECONDS)) { "$name: main queue stalled" }
                    check(calls.get() == expected) { "$name: expected $expected shows, got ${calls.get()}" }
                    Log.i("ImeShowCheck", "$name passed ($expected requests)")
                } finally {
                    onMain { (editor.parent as? ViewGroup)?.removeView(editor) }
                }
            }
            scenario("dropped", 2) {}
            scenario("dismissed after show", 1) {
                it.observeImeVisibility(true)
                it.observeImeVisibility(false)
            }
            scenario("explicit hide", 1) { it.hideIme() }
            scenario("disabled", 1) { it.imeAllowed = false }
            scenario("focus moved", 1) { check(other.requestFocus()) }
            scenario("window focus lost", 1) { it.dispatchWindowFocusChanged(false) }
            scenario("detached", 1) { (it.parent as ViewGroup).removeView(it) }
            scenario("superseded", 3) { it.showIme() }
        } finally {
            onMain { activity.finish() }
            emulator.close()
        }
    }
}
