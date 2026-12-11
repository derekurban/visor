package com.macedonga.visor.core.assistant

import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject

/**
 * The speech engine's Visor endpoint, a WebSocket: a question goes up as the glasses' audio and their own words for
 * it, and the engine's agent answers in sentences and in its own voice. One socket is one conversation, kept open
 * while the conversation is remembered; the engine keeps it across a dropped socket by its id. During the glasses'
 * Live AI the same socket carries the open microphone instead, and the engine decides where each utterance ends.
 */
internal class SpeechEngine(private val scope: CoroutineScope, private val say: (String) -> Unit) {

    /** One answer as it arrives. [audio] closes when the engine has sent it all, or cannot. */
    class Reply(val id: Int) {
        val audio = Channel<ShortArray>(Channel.UNLIMITED)
        val sentences = CopyOnWriteArrayList<String>()
        /** The question as the engine heard it, once it says. */
        @Volatile var question = ""
        @Volatile var rate = 24_000
        /** Why there is no answer, when there is none. */
        @Volatile var problem: String? = null
        val text: String get() = sentences.joinToString(" ")
    }

    private val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
    private var socket: WebSocket? = null
    private var address = ""
    private var conversation = ""
    private var lastUsed = 0L
    private var count = 0
    private var idle: Job? = null
    @Volatile private var current: Reply? = null
    @Volatile private var live: Live? = null
    @Volatile private var rate = 24_000
    @Volatile private var state = ""

    /** Open the socket to [url] now: a cold engine starts loading its models while the wearer is still speaking. */
    @Synchronized
    fun warm(url: String, memoryMs: Long): WebSocket {
        val now = System.currentTimeMillis()
        val to = endpoint(url)
        // A conversation is one stretch of questions: after the memory window the next one starts afresh. A live
        // conversation keeps its own however long it runs, across a reconnect too.
        if (conversation.isEmpty() || to != address || (live == null && now - lastUsed > memoryMs)) {
            socket?.close(1000, null)
            socket = null
            conversation = UUID.randomUUID().toString().take(12)
            address = to
        }
        lastUsed = now
        idle?.cancel()
        // A live conversation keeps the socket for as long as it runs.
        if (live == null) idle = scope.launch {
            delay(memoryMs)
            close()
        }
        return socket ?: client.newWebSocket(
            Request.Builder().url("$to?conversation=$conversation&client=Visor").build(), Listener(),
        ).also { socket = it }
    }

    /** Ask: [pcm] is the question at 16 kHz as the glasses' microphone heard it, [text] the glasses' own words for it. */
    @Synchronized
    fun ask(url: String, text: String, pcm: ShortArray?, method: String, memoryMs: Long): Reply {
        val ws = warm(url, memoryMs)
        val reply = next()
        ws.send("""{"type":"listen"}""")
        if (pcm != null && pcm.isNotEmpty()) ws.send(pcmToBytes(pcm).toByteString())
        ws.send(JSONObject().put("type", "turn").put("id", reply.id).put("text", text).put("method", method).toString())
        return reply
    }

    /** The glasses' Live AI: the open microphone goes up through the session returned, and the agent's speech comes back to [playout]. */
    @Synchronized
    fun live(url: String, memoryMs: Long, playout: LivePlayout, onDropped: (String) -> Unit): Live {
        live?.close()
        val ws = warm(url, memoryMs)
        idle?.cancel()
        fail("Live AI started")
        return Live(playout, onDropped) { warm(url, memoryMs) }.also {
            live = it
            ws.send("""{"type":"live","on":true}""")
        }
    }

    /** Tell the agent of [text], something that happened and nobody said: it may say a line of its own about it. */
    @Synchronized
    fun note(text: String) {
        socket?.send(JSONObject().put("type", "event").put("text", text).toString())
    }

    /** One live conversation. The engine names its turns; the glasses know each by an id of its own. */
    inner class Live(private val playout: LivePlayout, private val onDropped: (String) -> Unit, private val rearm: () -> Unit) : LiveSession {
        private inner class Turn(val question: String) {
            val id = UUID.randomUUID().toString()
            val at = System.currentTimeMillis()
            val answer = StringBuilder()
        }

        /** Done once the engine's listening has started. */
        val started = CompletableDeferred<Unit>()
        /** The engine is listening on the socket now: false while it reconnects. */
        @Volatile private var listening = false
        /** When the connection was lost, while it is being won back; 0 when connected. */
        private var lostSince = 0L
        private var attempts = 0
        private var reconnect: Job? = null
        private val turns = HashMap<String, Turn>()
        private var speaking: Turn? = null
        private var staged = ShortArray(0)

        override fun hearPcm16k(samples: ShortArray) {
            val frames = synchronized(this) {
                staged += samples
                val whole = staged.size / MIC_FRAME * MIC_FRAME
                if (whole == 0) return
                staged.copyOfRange(0, whole).also { staged = staged.copyOfRange(whole, staged.size) }
            }
            if (live === this && listening) socket?.send(pcmToBytes(frames).toByteString())
        }

        override fun close() {
            synchronized(this@SpeechEngine) {
                if (live !== this) return
                live = null
                listening = false
                reconnect?.cancel()
                socket?.send("""{"type":"live","on":false}""")
                if (socket != null) rearm()
            }
            playout.interrupt()
        }

        internal fun heard(turn: String, text: String) {
            say("The speech engine heard \"$text\"")
            record(Turn(text).also { turns[turn] = it })
        }

        internal fun sentence(turn: String, text: String) {
            val t = turns.getOrPut(turn) { Turn("") }
            t.answer.append(if (t.answer.isEmpty()) "" else " ").append(text)
            speaking = t
            record(t)
        }

        internal fun audio(samples: ShortArray, rate: Int) {
            val t = speaking ?: return
            playout.pushAudio(t.id, samples, rate, t.question, t.answer.toString())
        }

        /** Everything sent so far should have played: a later passage of the same answer opens the stream again. */
        internal fun spoken() {
            speaking?.let { playout.finishAudio(it.id) }
        }

        internal fun interrupted() {
            speaking = null
            playout.interrupt()
        }

        /** The engine is listening, at the start or again after a reconnect. */
        internal fun onListening() {
            synchronized(this@SpeechEngine) {
                if (lostSince != 0L) say("Live AI: the speech engine is listening again")
                lostSince = 0L
                attempts = 0
                listening = true
            }
            started.complete(Unit)
        }

        /**
         * The socket dropped: an engine update or restart does that. Reconnect on the same conversation and ask it to
         * listen again, and give Live AI up only if the engine stays away. Called holding the engine's lock.
         */
        internal fun lost(why: String) {
            listening = false
            speaking = null
            playout.interrupt()
            val now = System.currentTimeMillis()
            if (lostSince == 0L) {
                lostSince = now
                say("Live AI: lost the speech engine ($why); reconnecting")
            }
            if (now - lostSince > RESUME_MS) {
                live = null
                say("Live AI: the speech engine did not come back")
                onDropped(why)
                return
            }
            val wait = minOf(RETRY_MAX_MS, RETRY_FIRST_MS shl minOf(attempts++, 4))
            reconnect?.cancel()
            reconnect = scope.launch {
                delay(wait)
                synchronized(this@SpeechEngine) {
                    if (live !== this@Live || socket != null) return@launch
                    rearm()
                    socket?.send("""{"type":"live","on":true}""")
                }
            }
        }

        private fun record(t: Turn) =
            playout.recordTurn(t.id, t.at, t.question.ifEmpty { "…" }, t.answer.toString(), null, emptyList(), emptyList())
    }

    // The engine stops the answer before when a new one is asked for.
    private fun next(): Reply {
        fail("another question came")
        return Reply(++count).also {
            it.rate = rate
            current = it
        }
    }

    /** Stop [reply]: the wearer heard [playedS] seconds of it, and the engine's agent remembers only that much. */
    @Synchronized
    fun interrupt(reply: Reply, playedS: Double) {
        if (current !== reply) return
        current = null
        reply.audio.close()
        socket?.send(JSONObject().put("type", "interrupt").put("played_s", playedS).toString())
    }

    @Synchronized
    fun close() {
        idle?.cancel()
        socket?.close(1000, null)
        socket = null
        fail("the connection closed")
    }

    private fun fail(why: String) {
        current?.let {
            it.problem = it.problem ?: why
            it.audio.close()
        }
        current = null
    }

    @Synchronized
    private fun dropped(ws: WebSocket, why: String) {
        if (socket !== ws) return
        socket = null
        state = ""
        fail(why)
        live?.lost(why)
    }

    private inner class Listener : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            val m = runCatching { JSONObject(text) }.getOrNull() ?: return
            val reply = current?.takeIf { m.optInt("id", -1) == it.id }
            val live = live
            if (live != null && onLive(live, m)) return
            when (m.optString("type")) {
                // The engine's models load on demand, about half a minute from cold.
                "engine" -> m.optString("state").takeIf { it != state }?.let {
                    state = it
                    say("Speech engine: $it" + (m.optString("error").takeIf { e -> e.isNotEmpty() && e != "null" }?.let { e -> " ($e)" } ?: ""))
                }
                "ready" -> {
                    rate = m.optInt("tts_sr", 24_000)
                    current?.rate = rate
                    say("Speech engine: ${m.optString("agent")} is listening (conversation ${m.optString("conversation")}, ${m.optInt("turns")} turns so far)")
                }
                "turn" -> reply?.question = m.optString("text")
                "sentence" -> reply?.sentences?.add(m.optString("text"))
                "reply_end" -> reply?.let {
                    if (m.optBoolean("empty")) it.problem = "it heard no words"
                    m.optString("error").takeIf { e -> e.isNotEmpty() }?.let { e -> it.problem = e }
                    it.audio.close()
                    current = null
                }
                "interrupted" -> reply?.let {
                    it.problem = "stopped"
                    it.audio.close()
                    current = null
                }
                "error" -> say("Speech engine: ${m.optString("message")}")
            }
        }

        // What a live conversation sends. False: a message that means the same outside one.
        private fun onLive(live: Live, m: JSONObject): Boolean {
            when (m.optString("type")) {
                "live" -> if (m.optBoolean("on")) live.onListening()
                "turn" -> live.heard(m.optString("turn_id"), m.optString("text"))
                "sentence" -> live.sentence(m.optString("turn_id"), m.optString("text"))
                "speaking" -> if (!m.optBoolean("on")) live.spoken()
                "interrupted" -> live.interrupted()
                "control" -> if (m.optString("action") == "ignore") say("Speech engine: left that unanswered (${m.optString("reason")})")
                "state" -> Unit
                else -> return false
            }
            return true
        }

        // 0x01, then the answer's speech as 16-bit little-endian mono.
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (bytes.size < 3 || bytes[0] != 1.toByte()) return
            val raw = bytes.toByteArray()
            val pcm = bytesToPcm(raw.copyOfRange(1, raw.size))
            live?.audio(pcm, rate) ?: current?.audio?.trySend(pcm)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = dropped(webSocket, "the engine closed the connection")

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            dropped(webSocket, t.message ?: t::class.simpleName.orEmpty())
    }

    private companion object {
        /** The engine's microphone frame: 40 ms at 16 kHz. */
        const val MIC_FRAME = 640

        /** How long Live AI waits for a lost engine to come back: an update restarts it in well under a minute. */
        const val RESUME_MS = 180_000L
        const val RETRY_FIRST_MS = 500L
        const val RETRY_MAX_MS = 5_000L

        /** The address typed in, with or without the path: the engine's front door serves the glasses on /visor. */
        fun endpoint(url: String): String {
            val base = url.trim().trimEnd('/').let { if ("://" in it) it else "https://$it" }
                .replaceFirst(Regex("^ws", RegexOption.IGNORE_CASE), "http")
            return if (base.endsWith("/visor")) base else "$base/visor"
        }
    }
}
