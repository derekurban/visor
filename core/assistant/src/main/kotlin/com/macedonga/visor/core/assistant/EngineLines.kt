package com.macedonga.visor.core.assistant

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Lines in the speech engine's voice, recorded once and kept on this phone: a greeting or a confirmation then plays at
 * once, with the engine off or out of reach.
 */
class EngineLines internal constructor(private val dir: File, private val url: () -> String?, private val say: (String) -> Unit) {
    // A stopped engine loads its models first, about half a minute.
    private val client = OkHttpClient.Builder().callTimeout(90, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS).build()
    private val _kept = MutableStateFlow(count())
    /** How many lines are on the phone. */
    val kept: StateFlow<Int> = _kept.asStateFlow()

    fun has(text: String): Boolean = file(text).isFile

    /** [text] as recorded, or null when it is not on the phone. */
    fun get(text: String): SpeechPcm? = file(text).takeIf { it.isFile }?.let { runCatching { parseWav(it.readBytes()) }.getOrNull() }

    /** Records those of [texts] not yet on the phone. How many of them are there afterwards. */
    suspend fun record(texts: List<String>): Int = withContext(Dispatchers.IO) {
        val base = url()?.trim()?.trimEnd('/')?.removeSuffix("/visor")?.let { if ("://" in it) it else "https://$it" }
        var have = 0
        for (text in texts.distinct()) {
            val file = file(text)
            if (file.isFile) {
                have++
                continue
            }
            base ?: continue
            runCatching {
                val body = JSONObject().put("text", text).toString().toRequestBody("application/json".toMediaType())
                client.newCall(Request.Builder().url("$base/api/visor/say").post(body).build()).execute().use { answer ->
                    check(answer.isSuccessful) { "the engine answered ${answer.code}" }
                    val wav = answer.body.bytes()
                    check(parseWav(wav).samples.isNotEmpty()) { "the recording is empty" }
                    dir.mkdirs()
                    File(dir, file.name + ".part").let { part ->
                        part.writeBytes(wav)
                        check(part.renameTo(file)) { "the recording could not be kept" }
                    }
                }
                have++
                say("Recorded in the speech engine's voice: $text")
            }.onFailure { say("Could not record \"$text\" in the speech engine's voice: ${it.message}") }
        }
        _kept.value = count()
        have
    }

    /** Forget [text], a line said once such as the time. */
    fun forget(text: String) {
        if (file(text).delete()) _kept.value = count()
    }

    /** Forget every line, for a voice that changed. */
    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
        _kept.value = 0
    }

    private fun count(): Int = dir.listFiles { f -> f.name.endsWith(".wav") }?.size ?: 0

    private fun file(text: String): File {
        val hash = MessageDigest.getInstance("SHA-1").digest(text.trim().toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, "$hash.wav")
    }
}
