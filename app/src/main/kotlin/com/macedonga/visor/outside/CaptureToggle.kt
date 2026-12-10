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
 * say which one is set, in the speech engine's voice once it has recorded the lines. The presses come through the toolkit's input capability, the only path this firmware sends
 * them on outside setup.
 */
@Singleton
class CaptureToggle @Inject constructor(
    private val toolkit: ToolkitSession,
    private val settings: GlassesSettings,
    private val connection: GlassesConnection,
    private val voice: GlassesVoice,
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
            return speak(STOP_FIRST)
        }
        val state = settings.state.value
        val current = state.pending[RESOLUTION] ?: settings.value(RESOLUTION)
        val target = if (current == HIGH) LOW else HIGH
        if (!settings.write(RESOLUTION, target)) {
            log.add("Capture toggle: could not write $RESOLUTION")
            return speak(FAILED)
        }
        if ((state.pending[EIS] ?: settings.value(EIS)) != EIS_AUTO) settings.write(EIS, EIS_AUTO)
        log.add("Capture toggle: video set to ${if (target == HIGH) "3K/30" else "1080p/30 Auto-select"}")
        speak(if (target == HIGH) SAY_HIGH else SAY_LOW)
    }

    private suspend fun speak(text: String) {
        try {
            voice.say(text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.add("Capture toggle: the glasses could not say \"$text\": ${e.message}")
        }
    }

    companion object {
        private const val SAY_HIGH = "Three K."
        private const val SAY_LOW = "Ten eighty P."
        private const val STOP_FIRST = "Stop recording first."
        private const val FAILED = "Switch failed."
        /** What the toggle says, for recording in the speech engine's voice. */
        val LINES = listOf(SAY_HIGH, SAY_LOW, STOP_FIRST, FAILED)
        private const val RESOLUTION = "resolution_and_framerate"
        private const val HIGH = "1" // 3K/30
        private const val LOW = "0" // 1080p/30
        private const val EIS = "eis_mode"
        private const val EIS_AUTO = "0"
        private const val DEBOUNCE_MS = 1_500L
        private const val SETTLE_MS = 5_000L
        private const val RETRY_MS = 10_000L
    }
}
