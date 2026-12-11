package com.macedonga.visor.outside

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.macedonga.visor.core.assistant.Assistant
import com.macedonga.visor.core.assistant.EngineTurn
import com.macedonga.visor.core.assistant.SpeechPcm
import com.macedonga.visor.core.assistant.playAloud
import com.macedonga.visor.core.assistant.streamAloud
import com.macedonga.visor.core.connection.GlassesConnection
import com.macedonga.visor.core.connection.GlassesLink
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.delay

/**
 * Lines spoken on the glasses outside a question. One recorded in the speech engine's voice plays as the phone's media
 * on the glasses' speakers; any other, or with no media route to them, the glasses say in their own voice.
 */
@Singleton
class GlassesVoice @Inject constructor(
    @ApplicationContext private val context: Context,
    private val connection: GlassesConnection,
    private val assistant: Assistant,
    private val motion: GlassesMotion,
) {
    /** Says [text] and returns once it has played. Just put on, the glasses may need [routeWaitMs] to take the phone's media. */
    suspend fun say(text: String, routeWaitMs: Long = 0) {
        val line = assistant.lines.get(text) ?: return motion.say(text)
        val speakers = speakers(routeWaitMs) ?: return motion.say(text)
        // The first moment of a Bluetooth media stream is lost while it starts.
        playAloud(SpeechPcm(ShortArray(line.rate * LEAD_MS / 1000) + line.samples, line.rate), speakers)
    }

    /**
     * Plays a turn the speech engine's agent took on its own, as it arrives, and tells the engine how much of it was
     * heard: all of it, or as far as it got when cancelled (a question, the glasses taken off). False when it could
     * not be played on the glasses' speakers: then none of it counts as heard, and the engine keeps the news.
     */
    suspend fun play(turn: EngineTurn, routeWaitMs: Long = 0): Boolean {
        try {
            val speakers = speakers(routeWaitMs) ?: return false
            streamAloud(turn.audio, turn.rate, speakers, LEAD_MS) { turn.playedS = it }
            turn.played(stopped = false)
            return true
        } finally {
            turn.played(stopped = true) // (nothing more once told)
        }
    }

    private suspend fun speakers(routeWaitMs: Long): AudioDeviceInfo? {
        var speakers = speakers()
        var waited = 0L
        while (speakers == null && waited < routeWaitMs) {
            delay(ROUTE_STEP_MS)
            waited += ROUTE_STEP_MS
            speakers = speakers()
        }
        return speakers
    }

    private fun speakers(): AudioDeviceInfo? {
        val address = (connection.state.value.target?.link as? GlassesLink.Bluetooth)?.address ?: return null
        val audio = context.getSystemService(AudioManager::class.java) ?: return null
        return audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
            (it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET) &&
                it.address.equals(address, ignoreCase = true)
        }
    }

    private companion object {
        const val ROUTE_STEP_MS = 500L
        const val LEAD_MS = 400
    }
}
