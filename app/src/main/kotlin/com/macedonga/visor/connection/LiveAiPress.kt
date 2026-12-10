package com.macedonga.visor.connection

import android.content.Context
import com.macedonga.visor.core.assistant.Assistant
import com.macedonga.visor.core.assistant.LiveAiPhase
import com.macedonga.visor.core.settings.GlassesSettings
import com.macedonga.visor.log.EventLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * While Live AI runs, a press of the action button means Live AI too, so it stops the session as holding it does.
 * Left on Meta AI, a press opens a question that pushes Live AI out (ev360 NEW_INTERACTION) and the glasses say
 * "Unable to start Live AI". The mapping it replaced is kept on the phone and written back when the session ends.
 */
fun pressEndsLiveAi(context: Context, scope: CoroutineScope, assistant: Assistant, settings: GlassesSettings, log: EventLog) {
    val prefs = context.getSharedPreferences("live_ai_press", Context.MODE_PRIVATE)
    scope.launch {
        combine(assistant.liveAiPhase.map { it != LiveAiPhase.OFF }, settings.state.map { it.readAt }) { live, readAt -> live to readAt }
            .distinctUntilChanged().collect { (live, readAt) ->
                if (readAt == null) return@collect
                val kept = prefs.getString(KEPT, null)
                if (live && kept == null) {
                    // Never set, the press is Meta AI.
                    val now = settings.state.value.pending[KEY] ?: settings.value(KEY) ?: META_AI
                    if (now !in ASKS) return@collect
                    prefs.edit().putString(KEPT, now).commit()
                    if (settings.writeQuietly(KEY, LIVE_AI)) log.add("Live AI: a press of the action button stops it while it runs")
                } else if (!live && kept != null && settings.writeQuietly(KEY, kept)) {
                    prefs.edit().remove(KEPT).apply()
                    log.add("Live AI: the action button's press is back to what it was")
                }
            }
    }
}

private const val KEY = "assignable_action_button_short_press_mapping"
private const val KEPT = "kept"
private const val META_AI = "2"
private const val LIVE_AI = "7"

// Meta AI and the custom Meta AI prompt: the mappings whose press opens a question.
private val ASKS = setOf(META_AI, "6")
