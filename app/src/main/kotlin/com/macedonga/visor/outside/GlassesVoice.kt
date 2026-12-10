package com.macedonga.visor.outside

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.macedonga.visor.core.assistant.Assistant
import com.macedonga.visor.core.assistant.SpeechPcm
import com.macedonga.visor.core.assistant.playAloud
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
        var speakers = speakers()
        var waited = 0L
        while (speakers == null && waited < routeWaitMs) {
            delay(ROUTE_STEP_MS)
            waited += ROUTE_STEP_MS
            speakers = speakers()
        }
        speakers ?: return motion.say(text)
        // The first moment of a Bluetooth media stream is lost while it starts.
        playAloud(SpeechPcm(ShortArray(line.rate * LEAD_MS / 1000) + line.samples, line.rate), speakers)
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
