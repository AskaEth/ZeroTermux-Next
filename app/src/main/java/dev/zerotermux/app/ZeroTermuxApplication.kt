package dev.zerotermux.app

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import dev.zerotermux.common.CrashGuard
import dev.zerotermux.fullbackup.data.DataSwap
import dev.zerotermux.fullbackup.data.SwapRoot
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Every process start passes here before an activity, service or receiver runs — a launch,
 * the boot receiver, a scheduled plugin task — so the previous process's exit is judged
 * before anything can set marks of its own, and an automatic repair session is on before
 * any backend reads [dev.zerotermux.common.RepairMode].
 */
internal class ZeroTermuxApplication : Application() {
    /**
     * Whether the data switch still owes this start: [FullBackupStartup.finish] left the
     * journal standing or its absence could not be confirmed. MainActivity reads it before
     * any view model exists; while it holds this process starts no services and no crash
     * guard, so nothing opens the half-switched data.
     */
    var restorePending = false
        private set

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // A verified full data package waits to be switched in; nothing may open the data first.
        if (!isolatedProcess()) FullBackupStartup.switchData(base)
    }

    override fun onCreate() {
        super.onCreate()
        // The plugin JS engine's isolated process can read none of the app's files and runs
        // nothing the crash guard watches; its exits are not the app's.
        if (isolatedProcess()) return
        FullBackupStartup.finish(this)
        restorePending = unfinishedRestore(dataDir)
        // A pending switch keeps the process to the pending page: the backends, the services
        // and the crash guard would all read data the journal has not finished replacing.
        if (restorePending) return
        CrashGuard.install(File(filesDir, CrashGuard.DIRECTORY))
        // A Termux environment's am socket has to come up whatever started the process: a
        // RUN_COMMAND, a boot script or a widget task runs commands that talk to it (termux-api's
        // clients, termux-open) without any activity ever having been created.
        AppTermuxAm.ensureStarted(this)
    }

    /**
     * The finished import's own restart: a launch intent into a cleared task, then this
     * process ends so the next one runs [FullBackupStartup] before anything opens the data.
     * [Activity.recreate] cannot retry — it keeps this process and its open stores alive.
     */
    fun retryRestore(activity: Activity) {
        val launch = activity.packageManager.getLaunchIntentForPackage(activity.packageName)
            ?: return
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        activity.startActivity(launch)
        Process.killProcess(Process.myPid())
    }

    /**
     * Leaves for the launcher and ends the process, so the next launch from the desktop is
     * a new process whose startup resumes the switch by itself.
     */
    fun exitRestore(activity: Activity) {
        activity.moveTaskToBack(true)
        Process.killProcess(Process.myPid())
    }

    private fun isolatedProcess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Process.isIsolated()
        } else {
            // Process.isIsolated() arrived in API 28; isolated processes get uids from this range.
            Process.myUid() % PER_USER_UID_RANGE in FIRST_ISOLATED_UID..LAST_ISOLATED_UID
        }

    private companion object {
        const val PER_USER_UID_RANGE = 100_000
        const val FIRST_ISOLATED_UID = 99_000
        const val LAST_ISOLATED_UID = 99_999
    }
}

/**
 * Whether the data switch's journal still stands or cannot be ruled out. It sits at the same
 * path [FullBackupStartup] gives it — the first swap root's control directory — without
 * reading it. [Files.notExists] answers false for a path that cannot be checked as well as
 * for one that exists, so only a definite absence lets the process start its services.
 */
internal fun unfinishedRestore(dataDir: File): Boolean {
    val journal = dataDir.toPath().resolve(SwapRoot.CONTROL_NAME).resolve(DataSwap.JOURNAL)
    return !Files.notExists(journal, LinkOption.NOFOLLOW_LINKS)
}
