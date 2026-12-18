package dev.zerotermux.update

import dev.zerotermux.catalog.AppRelease
import java.io.File

/** Why downloading, verifying, or launching an app update failed. */
internal enum class AppUpdateFailure {
    Unreachable,
    NoProgress,
    Verify,
    Space,
    Failed,
}

/**
 * Current state of the in-app update flow, kept at package root so UI layers can observe
 * it without touching data/.
 */
internal sealed interface AppUpdate {
    data object None : AppUpdate
    data object Checking : AppUpdate
    data class Available(val release: AppRelease) : AppUpdate
    data object UpToDate : AppUpdate
    data object CheckFailed : AppUpdate
    data class Downloading(val done: Long, val total: Long) : AppUpdate
    data class Ready(val file: File) : AppUpdate
    data class Failed(val reason: AppUpdateFailure) : AppUpdate
}
