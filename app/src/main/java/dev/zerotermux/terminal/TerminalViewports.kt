package dev.zerotermux.terminal

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * A shared pty has only one window size. Keep the choice and the ioctl under the same
 * lock so a delayed browser report cannot overwrite a returning phone's measurement.
 */
internal class TerminalViewports(
    initial: TerminalSize? = null,
    private val applySize: (TerminalSize) -> Unit,
) {
    private data class Control(val phone: Boolean = false, val browser: SessionObserver? = null)

    private val control = MutableStateFlow(Control())
    private val surfaces = mutableSetOf<Any>()
    private var local = initial
    private var applied: TerminalSize? = null

    /** A passive observer never takes over, even if it is the only browser. */
    fun canFit(observer: SessionObserver): Flow<Boolean> = control
        .map { !it.phone && it.browser !== observer }
        .distinctUntilChanged()

    @Synchronized
    fun measured(size: TerminalSize) {
        local = size
        if (control.value.browser == null) apply(size)
    }

    /** Surfaces can overlap briefly during a transition or remain visible in split screen. */
    @Synchronized
    fun showLocal(): AutoCloseable {
        val surface = Any()
        surfaces.add(surface)
        control.value = Control(phone = true)
        local?.let(::apply)
        return AutoCloseable {
            synchronized(this) {
                if (surfaces.remove(surface) && surfaces.isEmpty()) control.value = Control()
            }
        }
    }

    @Synchronized
    fun report(observer: SessionObserver, size: TerminalSize, fit: Boolean) {
        if (control.value.phone || observer.endReason.value != null) return
        if (fit) control.value = Control(browser = observer)
        if (control.value.browser === observer) apply(size)
    }

    @Synchronized
    fun release(observer: SessionObserver) {
        if (control.value.browser !== observer) return
        control.value = Control()
        local?.let(::apply)
    }

    private fun apply(size: TerminalSize) {
        if (size == applied) return
        applySize(size)
        applied = size
    }
}
