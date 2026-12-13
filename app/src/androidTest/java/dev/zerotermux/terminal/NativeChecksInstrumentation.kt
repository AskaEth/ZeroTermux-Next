package dev.zerotermux.terminal

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.util.Log

/**
 * Instrumented checks for the app's native libraries — [PtyCheck] for the
 * pty transport and [TermlibMouseCheck] for the termlib mouse JNI — run on a
 * device or emulator with
 *
 *   adb shell am instrument -w dev.zerotermux.test/dev.zerotermux.terminal.NativeChecksInstrumentation
 *
 * A bare [Instrumentation] on purpose: the project has no androidx.test
 * dependency, and these checks need none. The manifest merger keeps a single
 * instrumentation entry per test APK, so every native check runs through this
 * one runner. A pass finishes with INSTRUMENTATION_CODE: -1 and a "native
 * checks passed" status line; a failure reports each failed check's stack
 * through logcat (tag NativeChecksInstrumentation) and finishes with
 * INSTRUMENTATION_CODE: 0.
 */
class NativeChecksInstrumentation : Instrumentation() {

    // A bare Instrumentation only reaches onStart once onCreate starts its thread.
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val failures = listOfNotNull(
            runCatching { PtyCheck.run() }
                .onFailure { Log.e(TAG, "pty check failed", it) }
                .exceptionOrNull(),
            runCatching { TermlibMouseCheck.run() }
                .onFailure { Log.e(TAG, "termlib mouse check failed", it) }
                .exceptionOrNull(),
            runCatching { SessionFanoutCheck.run() }
                .onFailure { Log.e(TAG, "session fanout check failed", it) }
                .exceptionOrNull(),
        )
        if (failures.isEmpty()) {
            sendStatus(
                Activity.RESULT_OK,
                Bundle().apply {
                    putString(Instrumentation.REPORT_KEY_STREAMRESULT, "native checks passed")
                },
            )
            finish(Activity.RESULT_OK, Bundle())
        } else {
            val report = failures.joinToString("\n\n") { it.stackTraceToString() }
            sendStatus(
                Activity.RESULT_CANCELED,
                Bundle().apply {
                    putString(
                        Instrumentation.REPORT_KEY_STREAMRESULT,
                        "native checks failed:\n$report",
                    )
                },
            )
            finish(Activity.RESULT_CANCELED, Bundle())
        }
    }

    private companion object {
        const val TAG = "NativeChecksInstrumentation"
    }
}
