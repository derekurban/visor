package com.macedonga.visor.connection

import com.macedonga.visor.core.assistant.Assistant
import com.macedonga.visor.core.assistant.AssistantConfig
import com.macedonga.visor.core.assistant.AssistantConfigStore
import com.macedonga.visor.core.assistant.AssistantPhase
import com.macedonga.visor.core.assistant.EngineReport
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
 * With a speech engine set, the glasses being put on is answered once per wearing: a reconnect shorter than
 * [SHORT_GAP_MS] while worn, or a blink of the wear sensor shorter than [ADJUST_MS], is the same wearing. First the
 * engine is asked for its put-on report ([welcome]); with no news, or no answer, one of the greeting lines plays in
 * its voice. The lines are recordings on this phone ([keepEngineLines]), so the engine need not be running.
 *
 * The engine is also told whether they are worn, by the same reckoning: worn once they have stayed on for [SETTLE_MS],
 * off once they have stayed off, or the link down, for [ADJUST_MS]. While worn its agent may speak up on its own
 * ([playEngineTurns]).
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
                delay(ADJUST_MS)
                assistant.enginePresence(false)
                return@collectLatest
            }
            val longGap = downAt != 0L && now - downAt > SHORT_GAP_MS
            downAt = 0L
            val putOn = worn && (was == null || longGap || (was == false && now - offAt > ADJUST_MS))
            if (!worn && was != false) offAt = now
            was = worn
            if (!worn) {
                delay(ADJUST_MS)
                assistant.enginePresence(false)
                return@collectLatest
            }
            // Taken off again within this time, they were only handled: the next value cancels what follows.
            delay(SETTLE_MS)
            assistant.enginePresence(true)
            val config = store.config.value
            if (!putOn || config.engineUrl.isBlank() || assistant.phase.value in ASKING) return@collectLatest
            // A question asked meanwhile takes the speakers, from the report as from the greeting.
            coroutineScope {
                val playing = launch { welcome(assistant, config, voice, log) }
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
 * The glasses were just put on: the engine's put-on report when it has news, else a greeting line (when greetings are
 * on and one for this hour is recorded). The report comes from an engine not yet connected too, within a bound
 * ([EngineReport.Failed] past it, or from an engine without one). Returns what happened, for the log and for adb.
 */
internal suspend fun welcome(assistant: Assistant, config: AssistantConfig, voice: GlassesVoice, log: EventLog): String {
    fun note(text: String) = text.also(log::add)
    when (val report = assistant.engineReport()) {
        is EngineReport.Turn -> {
            log.add("Put-on report: news (${report.turn.turnId})")
            val played = try {
                voice.play(report.turn, ROUTE_WAIT_MS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.add("Put-on report: it could not be played: ${e.message}")
                false
            }
            if (played) return note("Put-on report: \"${report.turn.text}\"")
            log.add("Put-on report: not played; the news waits")
        }
        is EngineReport.NoNews ->
            if (report.elsewhere) return note("Put-on report: told another way (Live AI, or with a question)")
            else log.add("Put-on report: no news")
        is EngineReport.Failed -> log.add("Put-on report: ${report.why}; greeting instead")
    }
    if (!config.engineGreeting) return "no greeting: greetings are off"
    val line = greetings(config.engineGreetings, LocalTime.now().hour).filter(assistant.lines::has).randomOrNull()
        ?: return note("Greeting: none of the lines for this hour is recorded yet")
    log.add("Greeting: $line")
    return try {
        voice.say(line, ROUTE_WAIT_MS)
        "greeted: $line"
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        note("Greeting: it could not be played: ${e.message}")
    }
}

/**
 * News the speech engine's agent speaks up with while the glasses are worn and nothing is being asked: played on them
 * as it arrives. A question started meanwhile takes the speakers, as it does from the greeting, and the engine hears
 * how much was played, so what was not heard is told again later.
 */
fun playEngineTurns(scope: CoroutineScope, assistant: Assistant, voice: GlassesVoice, log: EventLog) {
    scope.launch {
        assistant.engineTurns.collect { turn ->
            if (assistant.phase.value in ASKING) return@collect turn.played(stopped = true)
            log.add("Speech engine speaks up (${turn.turnId})")
            coroutineScope {
                val playing = launch {
                    try {
                        if (voice.play(turn, ROUTE_WAIT_MS)) log.add("Speech engine spoke up: \"${turn.text}\"")
                        else log.add("Speech engine spoke up, but the glasses' speakers were not found; the news waits")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.add("Speech engine spoke up, but it could not be played: ${e.message}")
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
