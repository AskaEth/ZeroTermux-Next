package dev.zerotermux.terminal

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.util.Log
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.data.CloneCheck
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.files.data.SuFileSystemCheck
import dev.zerotermux.update.data.AppUpdateCheck
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Instrumented checks for the app's native libraries — [PtyCheck] for the
 * pty transport and [TermlibMouseCheck] for the termlib mouse JNI — run on a
 * device or emulator with
 *
 *   adb shell am instrument -w dev.zerotermux.test/dev.zerotermux.terminal.NativeChecksInstrumentation
 *
 * Use `-e check ime` on an unlocked emulator to exercise a dropped keyboard
 * request and cancellation in a real window, independently of the installed IME.
 * Run `-e check review` once with TalkBack off and once with it on to cover
 * provider focus across review and live output.
 *
 * Run `-e check history` to verify default and custom termlib scrollback limits
 * for both text history and inline-image trimming on the factory, display
 * emulator, and `realEmulator`:
 *
 *   adb shell am instrument -w -e check history dev.zerotermux.test/dev.zerotermux.terminal.NativeChecksInstrumentation
 *
 * The environment-clone pipeline check runs instead when `-e check clone` is
 * passed; it is far heavier than the native checks and needs real environments
 * installed, so it never runs by default:
 *
 *   adb shell am instrument -w -e check clone dev.zerotermux.test/dev.zerotermux.terminal.NativeChecksInstrumentation
 *
 * A `cloneclean` check deletes the environment ids listed in `cloneIds` (comma
 * separated) through the real backend — the recovery path for clones a failed
 * check run leaked:
 *
 *   adb shell am instrument -w -e check cloneclean -e cloneIds 17,18,19 dev.zerotermux.test/dev.zerotermux.terminal.NativeChecksInstrumentation
 *
 * A `reinstall` check calls the backend's install for each id in `ids` (comma
 * separated) and waits for every environment to settle — the recovery path for
 * records whose files were lost:
 *
 *   adb shell am instrument -w -e check reinstall -e ids 6,10,16 dev.zerotermux.test/dev.zerotermux.terminal.NativeChecksInstrumentation
 *
 * A bare [Instrumentation] on purpose: the project has no androidx.test
 * dependency, and these checks need none. The manifest merger keeps a single
 * instrumentation entry per test APK, so every on-device check runs through this
 * one runner, dispatched by the `check` argument. A pass finishes with
 * INSTRUMENTATION_CODE: -1 and the check's status line; a failure reports each
 * failed check's stack through logcat (tag NativeChecksInstrumentation) and
 * finishes with INSTRUMENTATION_CODE: 0.
 */
class NativeChecksInstrumentation : Instrumentation() {

    private var arguments: Bundle? = null

    // A bare Instrumentation only reaches onStart once onCreate starts its thread.
    override fun onCreate(arguments: Bundle?) {
        this.arguments = arguments
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        when (arguments?.getString("check")) {
            "history" -> finishChecks(
                listOfNotNull(
                    runCatching { TermlibHistoryCheck.run(this) }
                        .onFailure { Log.e(TAG, "history check failed", it) }
                        .exceptionOrNull(),
                ),
                "history checks passed",
                "history checks failed",
            )
            "review" -> finishChecks(
                listOfNotNull(
                    runCatching { ReviewFocusCheck.run(this) }
                        .onFailure { Log.e(TAG, "Review focus check failed", it) }
                        .exceptionOrNull(),
                ),
                "review checks passed",
                "review checks failed",
            )
            "ime" -> finishChecks(
                listOfNotNull(
                    runCatching { ImeShowCheck.run(this) }
                        .onFailure { Log.e(TAG, "IME check failed", it) }
                        .exceptionOrNull(),
                ),
                "IME checks passed",
                "IME checks failed",
            )
            "cloneclean" -> {
                val ids = arguments?.getString("cloneIds").orEmpty()
                    .split(',')
                    .mapNotNull { it.trim().toLongOrNull() }
                    .toSet()
                val removed = runCatching {
                    ids.isNotEmpty() &&
                        runBlocking { EnvironmentListing.backend(targetContext).deleteAll(ids) }
                }
                finishChecks(
                    listOfNotNull(
                        removed.exceptionOrNull()
                            ?: if (removed.getOrDefault(false)) null
                            else IllegalStateException("deleteAll refused $ids"),
                    ),
                    "clone cleanup done",
                    "clone cleanup failed",
                )
            }
            "reinstall" -> {
                val ids = arguments?.getString("ids").orEmpty()
                    .split(',')
                    .mapNotNull { it.trim().toLongOrNull() }
                finishChecks(
                    listOfNotNull(
                        runCatching { reinstallEnvironments(targetContext, ids) }
                            .onFailure { Log.e(TAG, "reinstall check failed", it) }
                            .exceptionOrNull(),
                    ),
                    "reinstall checks passed",
                    "reinstall checks failed",
                )
            }
            "clone" -> finishChecks(
                listOfNotNull(
                    runCatching { CloneCheck.run(targetContext) }
                        .onFailure { Log.e(TAG, "clone check failed", it) }
                        .exceptionOrNull(),
                ),
                "clone checks passed",
                "clone checks failed",
            )
            "sufiles" -> finishChecks(
                listOfNotNull(
                    runCatching { SuFileSystemCheck.run(targetContext) }
                        .onFailure { Log.e(TAG, "sufiles check failed", it) }
                        .exceptionOrNull(),
                ),
                "sufiles checks passed",
                "sufiles checks failed",
            )
            "appupdate" -> finishChecks(
                listOfNotNull(
                    runCatching { AppUpdateCheck.run(targetContext) }
                        .onFailure { Log.e(TAG, "appupdate check failed", it) }
                        .exceptionOrNull(),
                ),
                "appupdate checks passed",
                "appupdate checks failed",
            )
            else -> finishChecks(
                listOfNotNull(
                    runCatching { PtyCheck.run() }
                        .onFailure { Log.e(TAG, "pty check failed", it) }
                        .exceptionOrNull(),
                    runCatching { TermlibMouseCheck.run() }
                        .onFailure { Log.e(TAG, "termlib mouse check failed", it) }
                        .exceptionOrNull(),
                    runCatching { SessionFanoutCheck.run() }
                        .onFailure { Log.e(TAG, "session fanout check failed", it) }
                        .exceptionOrNull(),
                ),
                "native checks passed",
                "native checks failed",
            )
        }
    }

    private fun finishChecks(failures: List<Throwable>, passText: String, failText: String) {
        if (failures.isEmpty()) {
            sendStatus(
                Activity.RESULT_OK,
                Bundle().apply {
                    putString(Instrumentation.REPORT_KEY_STREAMRESULT, passText)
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
                        "$failText:\n$report",
                    )
                },
            )
            finish(Activity.RESULT_CANCELED, Bundle())
        }
    }

    /**
     * Runs the backend's install for each id and waits for every file install to reach
     * its terminal state; a Failed or Interrupted install, an install that never starts,
     * or a timeout is the check's failure. The wait keys on [LinuxEnvironment.install]
     * because it is the installers' own progress state — status alone cannot tell a
     * finished install from one that never ran.
     */
    private fun reinstallEnvironments(context: android.content.Context, ids: List<Long>) = runBlocking {
        val backend = EnvironmentListing.backend(context)
        fun env(id: Long) = backend.snapshot.value.environments.firstOrNull { it.id == id }
        fun installOf(id: Long) = env(id)?.install
        ids.forEach { id ->
            if (env(id) == null) throw IllegalStateException("environment #$id has no record")
        }
        val before = ids.associateWith(::installOf)
        ids.forEach { backend.install(it) }
        withTimeout(900_000) {
            for (id in ids) {
                // The installer has to pick the environment up first; until the install
                // state moves off what it was before install() ran, nothing has started.
                val pickupDeadline = System.currentTimeMillis() + 120_000
                while (installOf(id) == before[id]) {
                    if (System.currentTimeMillis() > pickupDeadline) {
                        throw IllegalStateException("environment #$id: install never started")
                    }
                    delay(1000)
                }
                while (true) {
                    when (val install = installOf(id)) {
                        RootfsInstall.Installed -> break
                        is RootfsInstall.Failed -> throw IllegalStateException(
                            "environment #$id: install failed in ${install.phase}: ${install.reason}")
                        is RootfsInstall.Interrupted -> throw IllegalStateException(
                            "environment #$id: install interrupted in ${install.phase}")
                        else -> delay(1000)
                    }
                }
            }
        }
    }

    private companion object {
        const val TAG = "NativeChecksInstrumentation"
    }
}
