package dev.zerotermux.app

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.zerotermux.MainActivity

private const val TAG = "AppRelaunch"

/**
 * The launch both restart paths share — the committed switch's own restart and the
 * pending-restore dialog's retry. An explicit intent into [MainActivity] with the task
 * cleared starts a process whose [FullBackupStartup] finishes the switch before anything
 * opens the data; [android.app.Activity.recreate] cannot do that because it keeps this
 * process and its open stores alive.
 *
 * @return true only when the system accepted the launch; the caller ends this process
 * then, and never on a launch that was refused or cannot resolve.
 */
internal fun relaunchApp(context: Context): Boolean {
    val intent = Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    // Resolving an explicit intent only echoes the component it names; the system's own
    // refusal at startActivity — a disabled or missing activity — is the check that counts.
    val refusal = launchRefusal { context.startActivity(intent) }
    if (refusal != null) {
        Log.w(TAG, "the restart launch was refused", refusal)
        return false
    }
    return true
}

/**
 * Runs [launch] and answers the refusal it threw — [ActivityNotFoundException] or
 * [SecurityException] — or null when the system accepted it. Any other failure is a bug
 * and propagates.
 */
internal fun launchRefusal(launch: () -> Unit): Throwable? = try {
    launch()
    null
} catch (e: ActivityNotFoundException) {
    e
} catch (e: SecurityException) {
    e
}
