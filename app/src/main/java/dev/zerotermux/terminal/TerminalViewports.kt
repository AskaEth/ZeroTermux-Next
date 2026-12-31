package dev.zerotermux.terminal

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Whether this observer may take control of the pty, and the generation a fit request must echo. */
internal sealed interface FitAvailability {
    data object Unavailable : FitAvailability
    data class Available(val generation: Long) : FitAvailability
}

/**
 * A shared pty has only one window size. Keep the choice, its generation and the ioctl under
 * the same lock so a delayed browser click cannot overwrite a returning phone's measurement.
 */
internal class TerminalViewports(
    initial: TerminalSize? = null,
    private val applySize: (TerminalSize) -> Unit,
) {
    private data class Control(
        val phone: Boolean = false,
        val browser: SessionObserver? = null,
        val generation: Long = 0L,
    )

    private val control = MutableStateFlow(Control())
    private val surfaces = mutableSetOf<Any>()
    private var local = initial
    private var applied: TerminalSize? = null

    /**
     * A passive observer never takes over, even if it is the only browser. Carrying the
     * generation here also prevents StateFlow conflation from hiding a quick phone round trip.
     */
    fun fitAvailability(observer: SessionObserver): Flow<FitAvailability> = control
        .map {
            if (!it.phone && it.browser !== observer) {
                FitAvailability.Available(it.generation)
            } else {
                FitAvailability.Unavailable
            }
        }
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
        val wasHidden = surfaces.isEmpty()
        surfaces.add(surface)
        val current = control.value
        val nextGeneration = if (wasHidden) current.generation + 1L else current.generation
        control.value = Control(phone = true, browser = null, generation = nextGeneration)
        local?.let(::apply)
        return AutoCloseable {
            synchronized(this) {
                if (surfaces.remove(surface) && surfaces.isEmpty()) {
                    control.value = control.value.copy(phone = false, browser = null)
                }
            }
        }
    }

    @Synchronized
    fun report(
        observer: SessionObserver,
        size: TerminalSize,
        fit: Boolean,
        fitGeneration: Long? = null,
    ) {
        val current = control.value
        if (current.phone || observer.endReason.value != null) return
        if (fit) {
            if (fitGeneration == null || fitGeneration != current.generation) return
            control.value = current.copy(browser = observer)
        } else if (fitGeneration != null) {
            return
        }
        if (control.value.browser === observer) apply(size)
    }

    @Synchronized
    fun release(observer: SessionObserver) {
        val current = control.value
        if (current.browser !== observer) return
        control.value = current.copy(browser = null)
        local?.let(::apply)
    }

    private fun apply(size: TerminalSize) {
        if (size == applied) return
        applySize(size)
        applied = size
    }
}
