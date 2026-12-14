package dev.zerotermux.environment.data

import android.content.Context
import android.content.SharedPreferences
import dev.zerotermux.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Boolean key-value storage the debug switch persists through, so JVM tests can fake it. */
internal interface FlagStore {
    fun get(key: String): Boolean
    fun put(key: String, value: Boolean)
}

internal class PreferenceFlags(private val preferences: SharedPreferences) : FlagStore {
    override fun get(key: String): Boolean = preferences.getBoolean(key, false)
    override fun put(key: String, value: Boolean) {
        preferences.edit().putBoolean(key, value).apply()
    }
}

/**
 * The debug-tools switch that lets a chroot environment move back to PRoot or
 * chroot-ng: off by default and ignored by release builds. While it is on, the
 * environment backend accepts
 * chroot → PRoot/chroot-ng only after the rootfs's owners have been handed back to
 * the app through su ([ChrootHandback]); the rule itself is
 * [dev.zerotermux.environment.switchableRuntimes].
 */
internal class ChrootLeaveSettings(
    private val store: FlagStore,
    private val allowed: Boolean,
) {
    private val state = MutableStateFlow(allowed && store.get(KEY))
    val enabled: StateFlow<Boolean> = state.asStateFlow()

    fun setEnabled(leave: Boolean) {
        if (!allowed) return
        store.put(KEY, leave)
        state.value = leave
    }

    private companion object {
        const val KEY = "chroot_leave"
    }
}

/** The process-wide [ChrootLeaveSettings] the environment backend and the debug page share. */
internal object ChrootLeave {
    @Volatile
    private var instance: ChrootLeaveSettings? = null

    fun settings(context: Context): ChrootLeaveSettings = instance ?: synchronized(this) {
        instance ?: ChrootLeaveSettings(
            PreferenceFlags(
                context.applicationContext.getSharedPreferences("chroot_leave", Context.MODE_PRIVATE),
            ),
            allowed = BuildConfig.DEBUG_TOOLS,
        ).also { instance = it }
    }
}
