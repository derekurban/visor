package com.macedonga.visor.connection

import com.macedonga.visor.core.assistant.Assistant
import com.macedonga.visor.core.assistant.AssistantConfigStore
import com.macedonga.visor.core.assistant.AssistantPhase
import com.macedonga.visor.core.connection.GlassesConnection
import com.macedonga.visor.core.session.LinkState
import com.macedonga.visor.log.EventLog
import com.macedonga.visor.outside.CaptureToggle
import com.macedonga.visor.outside.GlassesVoice
import java.time.LocalTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * With a speech engine set, one of the greeting lines plays in its voice when the glasses are put on, once per
 * wearing: a reconnect shorter than [SHORT_GAP_MS] while worn, or a blink of the wear sensor shorter than [ADJUST_MS], is
 * the same wearing. The lines are recordings on this phone ([keepEngineLines]), so the engine need not be running.
 */
fun greetOnWear(
    scope: CoroutineScope, connection: GlassesConnection, assistant: Assistant, store: AssistantConfigStore, voice: GlassesVoice, log: EventLog,
) {
    scope.launch {
        var was: Boolean? = null
        var downAt = 0L
        var offAt = 0L
        connection.state.map { if (it.link == LinkState.READY) it.device?.worn else null }.distinctUntilChanged().collectLatest { worn ->
            val now = System.currentTimeMillis()
            if (worn == null) {
                if (downAt == 0L) downAt = now
                return@collectLatest
            }
            val longGap = downAt != 0L && now - downAt > SHORT_GAP_MS
            downAt = 0L
            val putOn = worn && (was == null || longGap || (was == false && now - offAt > ADJUST_MS))
            if (!worn && was != false) offAt = now
            was = worn
            val config = store.config.value
            if (!putOn || !config.engineGreeting || config.engineUrl.isBlank()) return@collectLatest
            // Taken off again within this time, they were only handled: the next value cancels the greeting.
            delay(SETTLE_MS)
            val line = greetings(config.engineGreetings, LocalTime.now().hour).filter(assistant.lines::has).randomOrNull()
            if (line == null) {
                log.add("Greeting: none of the lines for this hour is recorded yet")
                return@collectLatest
            }
            if (assistant.phase.value in ASKING) return@collectLatest
            log.add("Greeting: $line")
            // A question asked meanwhile takes the speakers.
            coroutineScope {
                val playing = launch {
                    try {
                        voice.say(line, ROUTE_WAIT_MS)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.add("Greeting: it could not be played: ${e.message}")
                    }
                }
                val asked = launch {
                    assistant.phase.first { it in ASKING }
                    playing.cancel()
                }
                playing.join()
                asked.cancel()
            }
        }
    }
}

/**
 * Records the greeting lines and the capture toggle's words in the speech engine's voice, whenever some are missing:
 * after the address or the lines change, and after they were cleared. An engine out of reach is tried again a few times.
 */
fun keepEngineLines(scope: CoroutineScope, store: AssistantConfigStore, assistant: Assistant) {
    scope.launch {
        combine(
            store.config.map { it.engineUrl to it.engineGreetings }.distinctUntilChanged(),
            assistant.lines.kept.map { it == 0 }.distinctUntilChanged(),
        ) { config, _ -> config }.collectLatest { (url, lines) ->
            if (url.isBlank()) return@collectLatest
            val wanted = (greetings(lines, null) + CaptureToggle.LINES).distinct()
            var wait = RETRY_MS
            repeat(RETRIES) {
                if (assistant.lines.record(wanted) >= wanted.size) return@collectLatest
                delay(wait)
                wait *= 3
            }
        }
    }
}

/** The greeting lines for [hour], or all of them: a line naming another part of the day is left out. */
private fun greetings(lines: String, hour: Int?): List<String> {
    val now = when (hour) {
        null -> null
        in 5..11 -> "morning"
        in 12..17 -> "afternoon"
        else -> "evening"
    }
    return lines.lines().map { it.trim() }.filter { it.isNotEmpty() }
        .filter { line -> now == null || DAY_PARTS.none { it != now && line.contains(it, ignoreCase = true) } }
}

private val DAY_PARTS = listOf("morning", "afternoon", "evening")
// LISTENING is the assistant at rest, waiting for the wake word.
private val ASKING = setOf(AssistantPhase.THINKING, AssistantPhase.SPEAKING)
private const val SHORT_GAP_MS = 60_000L
// Shorter than this off the face is the wear sensor losing them for a moment, not a taking off.
private const val ADJUST_MS = 1_000L
private const val SETTLE_MS = 1_000L
private const val ROUTE_WAIT_MS = 3_000L
private const val RETRY_MS = 60_000L
private const val RETRIES = 5
