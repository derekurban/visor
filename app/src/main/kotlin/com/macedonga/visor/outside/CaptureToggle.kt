package com.macedonga.visor.outside

import android.os.SystemClock
import com.macedonga.visor.BuildConfig
import com.macedonga.visor.core.connection.CAMERA_VIDEO_STARTED
import com.macedonga.visor.core.connection.GlassesConnection
import com.macedonga.visor.core.connection.GlassesState
import com.macedonga.visor.core.connection.HINGE_CLOSED
import com.macedonga.visor.core.protocol.Dat
import com.macedonga.visor.core.session.LinkState
import com.macedonga.visor.core.settings.GlassesSettings
import com.macedonga.visor.dat.ToolkitSession
import com.macedonga.visor.log.EventLog
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * A capture-button double press flips video between 3K/30 and 1080p/30 with Auto-select stabilization, and the glasses
 * say which one is set. The presses come through the toolkit's input capability, the only path this firmware sends
 * them on outside setup.
 */
@Singleton
class CaptureToggle @Inject constructor(
    private val toolkit: ToolkitSession,
    private val settings: GlassesSettings,
    private val connection: GlassesConnection,
    private val motion: GlassesMotion,
    private val log: EventLog,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var lastToggle = 0L

    /** Listens for as long as the process lives, again after every lost link. */
    fun start() {
        scope.launch {
            while (true) {
                // Folded (in the case), the glasses refuse a toolkit session with status 2: wait for them to open.
                connection.state.first { open(it) }
                delay(SETTLE_MS)
                if (!open(connection.state.value)) continue
                try {
                    toolkit.captureButtons(BuildConfig.APPLICATION_ID).collect { press ->
                        // A double press may arrive after a stray short press; only the double counts.
                        if (press.capturePress == Dat.CAPTURE_DOUBLE_PRESS) toggle()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.add("Capture toggle: listener stopped: ${e.message}")
                }
                delay(RETRY_MS)
            }
        }
    }

    // Linked, and the hinge known and open: a state without the device's report yet does not count.
    private fun open(state: GlassesState): Boolean =
        state.link == LinkState.READY && state.device?.hinge.let { it != null && it != HINGE_CLOSED }

    private suspend fun toggle() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastToggle < DEBOUNCE_MS) return
        lastToggle = now
        if (connection.state.value.device?.camera == CAMERA_VIDEO_STARTED) {
            log.add("Capture toggle: skipped while recording")
            return speak("Stop recording first")
        }
        val state = settings.state.value
        val current = state.pending[RESOLUTION] ?: settings.value(RESOLUTION)
        val target = if (current == HIGH) LOW else HIGH
        if (!settings.write(RESOLUTION, target)) {
            log.add("Capture toggle: could not write $RESOLUTION")
            return speak("Switch failed")
        }
        if ((state.pending[EIS] ?: settings.value(EIS)) != EIS_AUTO) settings.write(EIS, EIS_AUTO)
        log.add("Capture toggle: video set to ${if (target == HIGH) "3K/30" else "1080p/30 Auto-select"}")
        speak(if (target == HIGH) "Three K" else "Ten eighty P")
    }

    private suspend fun speak(text: String) {
        try {
            motion.say(text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.add("Capture toggle: the glasses could not say \"$text\": ${e.message}")
        }
    }

    private companion object {
        const val RESOLUTION = "resolution_and_framerate"
        const val HIGH = "1" // 3K/30
        const val LOW = "0" // 1080p/30
        const val EIS = "eis_mode"
        const val EIS_AUTO = "0"
        const val DEBOUNCE_MS = 1_500L
        const val SETTLE_MS = 5_000L
        const val RETRY_MS = 10_000L
    }
}
