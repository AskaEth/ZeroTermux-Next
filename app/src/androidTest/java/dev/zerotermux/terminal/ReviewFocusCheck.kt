package dev.zerotermux.terminal

import android.app.Instrumentation
import android.content.Intent
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeProviderCompat
import dev.zerotermux.MainActivity
import org.connectbot.terminal.TerminalAccessibilityView
import org.connectbot.terminal.TerminalReviewSession
import org.connectbot.terminal.TerminalSnapshot
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Run with touch exploration off and on. The test does not change system settings. */
internal object ReviewFocusCheck {
    fun run(instrumentation: Instrumentation) {
        val activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        try {
            // Activity startup can complete before the window receives focus.
            val ready = CountDownLatch(1)
            val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                if (focused) ready.countDown()
            }
            instrumentation.runOnMainSync {
                activity.window.decorView.viewTreeObserver.addOnWindowFocusChangeListener(listener)
                if (activity.hasWindowFocus()) ready.countDown()
            }
            try {
                check(ready.await(10, TimeUnit.SECONDS)) { "Timed out waiting for the activity window" }
            } finally {
                instrumentation.runOnMainSync {
                    activity.window.decorView.viewTreeObserver.removeOnWindowFocusChangeListener(listener)
                }
            }
            val notifications = CountDownLatch(2)
            val test = FutureTask {
                check(activity.hasWindowFocus()) { "Activity must be visible" }
                val exploring = activity.getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled
                val snapshot = TerminalSnapshot.empty(rows = 4, cols = 20)
                val session = TerminalReviewSession { snapshot }
                val view = TerminalAccessibilityView(activity, session)
                activity.addContentView(view, ViewGroup.LayoutParams(200, 80))
                try {
                    view.requestInitialFocus = true
                    fun update() = view.update(snapshot, 0, 10f, 20f)
                    fun host() = checkNotNull(view.provider.createAccessibilityNodeInfo(AccessibilityNodeProviderCompat.HOST_VIEW_ID))
                    update()
                    check(host().hasRequestInitialAccessibilityFocus())
                    for (providerFirst in listOf(false, true)) {
                        check(view.focusRow(1) && session.isReviewing)
                        update()
                        session.returnToInput()
                        // A provider query may arrive before the Compose update.
                        if (providerFirst) host()
                        update()
                        check(!session.isReviewing)
                        if (exploring) {
                            check(host().isAccessibilityFocused) { "Focus lost on return to input" }
                        } else {
                            check(host().hasRequestInitialAccessibilityFocus()) { "Review consumed initial focus without a reader" }
                        }
                    }
                    // When the soft keyboard changes the visible row set, the
                    // live container must remain a screen reader focus target.
                    check(host().isScreenReaderFocusable) { "Live host is not screen reader focusable" }
                    val row = checkNotNull(view.provider.createAccessibilityNodeInfo(view.id(1)))
                    check(row.isScreenReaderFocusable)
                    check(view.provider.performAction(view.id(1), AccessibilityNodeInfoCompat.ACTION_ACCESSIBILITY_FOCUS, null))
                    check(session.isReviewing)
                    update()
                    check(!host().isScreenReaderFocusable)
                    // If the reader already moved to another control, do not steal its focus.
                    view.focusRow(1)
                    update()
                    check(view.provider.performAction(view.id(1), AccessibilityNodeInfoCompat.ACTION_CLEAR_ACCESSIBILITY_FOCUS, null))
                    session.returnToInput()
                    update()
                    check(!host().isAccessibilityFocused)
                    if (exploring) {
                        // An overlay can mute the terminal while a review row still owns focus.
                        for (providerFirst in listOf(false, true)) {
                            check(view.focusRow(1))
                            update()
                            view.requestInitialFocus = false
                            session.returnToInput()
                            view.requestLiveAccessibilityFocus()
                            if (providerFirst) host()
                            update()
                            check(!host().isAccessibilityFocused) { "Muted terminal reclaimed reader focus" }
                            view.requestInitialFocus = true
                        }
                        // A muted host must not reclaim focus behind another layer.
                        view.requestInitialFocus = false
                        view.requestLiveAccessibilityFocus()
                        view.requestInitialFocus = true
                        check(!host().hasRequestInitialAccessibilityFocus())
                        // Explicitly sending a command can close a dialog before
                        // the terminal has window focus again.
                        view.requestLiveAccessibilityFocus()
                        check(host().hasRequestInitialAccessibilityFocus())
                    }
                } finally {
                    (view.parent as? ViewGroup)?.removeView(view)
                }
                if (exploring) {
                    // Keep the old host focused locally, as when the reader
                    // switches to a dialog without sending a clear action.
                    val parent = object : FrameLayout(activity) {
                        override fun requestSendAccessibilityEvent(child: View, event: AccessibilityEvent): Boolean {
                            if (event.eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED) {
                                notifications.countDown()
                            }
                            return true
                        }
                    }
                    val retained = TerminalAccessibilityView(activity, TerminalReviewSession { snapshot })
                    parent.addView(retained)
                    activity.addContentView(parent, ViewGroup.LayoutParams(200, 80))
                    retained.requestInitialFocus = true
                    retained.update(snapshot, 0, 10f, 20f)
                    check(retained.provider.performAction(
                        AccessibilityNodeProviderCompat.HOST_VIEW_ID,
                        AccessibilityNodeInfoCompat.ACTION_ACCESSIBILITY_FOCUS,
                        null,
                    ))
                    check(notifications.count == 1L)
                    retained.requestLiveAccessibilityFocus()
                }
                exploring
            }
            instrumentation.runOnMainSync(test)
            val exploring = test.get()
            if (exploring) {
                check(notifications.await(8, TimeUnit.SECONDS)) { "Retained host did not refresh reader focus" }
                Log.i("ReviewFocusCheck", "Retained host sent a fresh focus event")
            }
            Log.i("ReviewFocusCheck", "Review transitions passed, touch exploration=$exploring")
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }
}
