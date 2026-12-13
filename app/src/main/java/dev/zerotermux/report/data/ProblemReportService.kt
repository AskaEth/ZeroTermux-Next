package dev.zerotermux.report.data

import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import dev.zerotermux.BuildConfig
import dev.zerotermux.report.AppInfo
import dev.zerotermux.report.DeviceInfo
import dev.zerotermux.report.ProblemReport
import dev.zerotermux.report.ProblemReportDraft
import dev.zerotermux.report.ReportEnvironment
import dev.zerotermux.report.boundStackTrace
import dev.zerotermux.report.crashReportDraft
import dev.zerotermux.report.sanitizeReportText
import dev.zerotermux.report.sanitizeStackTrace
import dev.zerotermux.report.toJson
import java.io.File
import dev.zerotermux.common.BuildSigner

private const val TAG = "ProblemReportService"

/**
 * The app's side of problem reports (doc/runtime.md, "Problem reports"): turns what a failure
 * surface or a crash produces into the wire JSON, keeps the one pending crash report, installs
 * the crash handler and posts reports. Everything is inert when
 * [BuildConfig.PROBLEM_REPORT_URL] is empty — no entry points, no crash file, no sends.
 *
 * [sensitive] lists the values report text must never carry — host addresses, user names,
 * environment names, key names — gathered by the caller from the live stores at assembly time.
 */
internal class ProblemReportService(
    context: Context,
    private val sensitive: () -> List<String> = { emptyList() },
) {
    private val appContext = context.applicationContext
    private val store = ProblemReportStore(File(appContext.filesDir, "problem-reports"))
    private val sender = ProblemReportSender(endpoint = BuildConfig.PROBLEM_REPORT_URL)
    private val device = DeviceInfo(
        manufacturer = Build.MANUFACTURER,
        model = Build.MODEL,
        android = Build.VERSION.RELEASE,
        sdk = Build.VERSION.SDK_INT,
    )
    private val app = AppInfo(
        versionName = BuildConfig.VERSION_NAME,
        versionCode = BuildConfig.VERSION_CODE.toLong(),
        buildType = BuildConfig.BUILD_TYPE,
    )

    val configured: Boolean get() = BuildConfig.PROBLEM_REPORT_URL.isNotBlank() && BuildSigner.verified(appContext)

    /**
     * Chains onto the default uncaught-exception handler: the crash's report is saved first so
     * the next launch can offer to send it, then the crash proceeds exactly as it would have.
     * A build without an endpoint installs nothing — there is nowhere to send anyway.
     */
    fun installCrashHandler() {
        if (!configured) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                store.save(assemble(crashReportDraft(throwable)).toJson())
            } catch (e: Throwable) {
                // The crash must proceed exactly as it would have, so every failure
                // the save path can hit — file I/O, the caller's sensitive-value
                // gather, even an Error — is logged and ignored rather than allowed
                // to skip the previous handler. Logcat is the only place the lost
                // report can still surface.
                Log.e(TAG, "could not save the crash report", e)
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                throwable.printStackTrace()
                Process.killProcess(Process.myPid())
            }
        }
    }

    /** The stored crash report's JSON, for the next-launch ask; null when none waits. */
    fun pendingCrashJson(): String? = if (configured) store.pending() else null

    fun discardPendingCrash() = store.clear()

    /** Fills a failure surface's draft with device and app facts and the sanitized stack. */
    fun assemble(draft: ProblemReportDraft): ProblemReport = ProblemReport(
        kind = draft.kind,
        code = draft.code,
        occurredAt = draft.occurredAt,
        device = device,
        app = app,
        environment = ReportEnvironment(draft.runtime, draft.distribution, draft.system)
            .takeIf { it.runtime != null || it.distribution != null || it.system != null },
        phase = draft.phase,
        stack = draft.stack?.let { boundStackTrace(sanitizeStackTrace(it)) },
        // su and tar output is free text: the content rules and the same size bound apply.
        detail = draft.detail?.let { d ->
            d.copy(output = d.output?.let { boundStackTrace(sanitizeReportText(it, sensitive())) })
        },
        plugin = draft.plugin,
    )

    suspend fun send(json: String): SendResult =
        if (configured) sender.send(json) else SendResult.Failed
}
