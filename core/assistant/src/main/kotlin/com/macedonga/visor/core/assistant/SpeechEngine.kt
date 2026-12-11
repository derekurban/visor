package com.macedonga.visor.core.assistant

import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject

/**
 * A turn the engine's agent takes on its own, nobody having asked: the put-on report, or news from the coding threads
 * told while the glasses are worn. Its speech arrives in [audio] as an answer's does; whoever plays it keeps [playedS]
 * up to date and ends with [played], and the engine counts only what was played as heard.
 */
class EngineTurn internal constructor(val turnId: String, val rate: Int, private val tell: (EngineTurn, Boolean) -> Unit) {
    val audio = Channel<ShortArray>(Channel.UNLIMITED)
    val sentences = CopyOnWriteArrayList<String>()
    /** Seconds of its speech played so far. */
    @Volatile var playedS = 0.0
    @Volatile internal var receiving = true
    @Volatile internal var told = false
    val text: String get() = sentences.joinToString(" ")

    /** Played to the end of what came, or [stopped] after [playedS]. Said once; later calls do nothing. */
    fun played(stopped: Boolean) = tell(this, stopped)
}

/** What the engine said to the put-on report. */
sealed interface EngineReport {
    /** News: a turn of the agent's own tells it. */
    class Turn(val turn: EngineTurn) : EngineReport

    /** Nothing pending, or it is told another way ([elsewhere]: in Live AI, or with a question already asked). */
    data class NoNews(val elsewhere: Boolean = false) : EngineReport

    /** No answer: no engine set, an older one that does not know the report, or none in time. */
    data class Failed(val why: String) : EngineReport
}

/**
 * The speech engine's Visor endpoint, a WebSocket: a question goes up as the glasses' audio and their own words for
 * it, and the engine's agent answers in sentences and in its own voice. One socket is one conversation, kept open
 * while the conversation is remembered; the engine keeps it across a dropped socket by its id. During the glasses'
 * Live AI the same socket carries the open microphone instead, and the engine decides where each utterance ends.
 *
 * The engine is told whether the glasses are worn (`presence`), on every socket and whenever it changes. While they
 * are, and the engine says it speaks up on its own (`announce` in its `ready`), the socket is kept open and won back
 * when it drops, and the agent's own turns come to [onOwnTurn]. An engine that does not list a message is not sent it.
 */
internal class SpeechEngine(
    private val scope: CoroutineScope,
    private val say: (String) -> Unit,
    private val onOwnTurn: (EngineTurn) -> Unit = { it.played(stopped = true) },
) {

    /** One answer as it arrives. [audio] closes when the engine has sent it all, or cannot. */
    class Reply(val id: Int) {
        val audio = Channel<ShortArray>(Channel.UNLIMITED)
        val sentences = CopyOnWriteArrayList<String>()
        /** The question as the engine heard it, once it says. */
        @Volatile var question = ""
        @Volatile var rate = 24_000
        /** Why there is no answer, when there is none. */
        @Volatile var problem: String? = null
        /** The wearer called it off with the button ([cancel]). */
        @Volatile var cancelled = false
        /** The engine heard only "never mind" and the like: the turn ends without a reply. */
        @Volatile var calledOff = false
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
    /** What the engine on this socket understands beyond 0.3.0, from its `ready`: empty until then, or for an older one. */
    @Volatile private var features = emptySet<String>()
    private var ready = CompletableDeferred<Set<String>>()
    /** The glasses worn, as last told: null when not known. */
    @Volatile private var worn: Boolean? = null
    /** Worn, with an engine that speaks up: the socket is kept, and won back when it drops. */
    @Volatile private var hold = false
    private var holdUrl = ""
    private var holdMemoryMs = 0L
    private var holdAttempts = 0
    private var holdRetry: Job? = null
    /** The agent's own turn being received or played. */
    @Volatile private var own: EngineTurn? = null
    private val reports = ConcurrentHashMap<String, CompletableDeferred<EngineReport>>()
    private var reportCount = 0

    /** Open the socket to [url] now: a cold engine starts loading its models while the wearer is still speaking. */
    @Synchronized
    fun warm(url: String, memoryMs: Long): WebSocket {
        val now = System.currentTimeMillis()
        val to = endpoint(url)
        // A conversation is one stretch of questions: after the memory window the next one starts afresh. A live
        // conversation keeps its own however long it runs, across a reconnect too.
        if (conversation.isEmpty() || to != address || (live == null && !hold && now - lastUsed > memoryMs)) {
            socket?.close(1000, null)
            socket = null
            conversation = UUID.randomUUID().toString().take(12)
            address = to
        }
        lastUsed = now
        idle?.cancel()
        // A live conversation keeps the socket for as long as it runs, and so do glasses worn with an engine that speaks up.
        if (live == null && !hold) idle = scope.launch {
            delay(memoryMs)
            close()
        }
        return socket ?: client.newWebSocket(
            Request.Builder().url("$to?conversation=$conversation&client=Visor").build(), Listener(),
        ).also {
            socket = it
            features = emptySet()
            ready = CompletableDeferred()
            // An engine still starting keeps what is sent and hands it over in order; an older one ignores it.
            worn?.let { w -> it.send(presenceJson(w)) }
        }
    }

    /**
     * The glasses are worn, or not ([worn] null: not known). The engine is told now if connected, and on every new
     * socket. Worn, the socket is kept for an engine that speaks up on its own; taken off, a turn of the agent's own
     * being played stops there.
     */
    @Synchronized
    fun presence(url: String?, worn: Boolean?, memoryMs: Long) {
        if (worn != this.worn) {
            this.worn = worn
            socket?.send(presenceJson(worn))
            if (worn != true) own?.let { stopOwn(it) }
        }
        val keep = worn == true && url != null && (socket == null || "announce" in features || !ready.isCompleted)
        if (keep && !hold) {
            hold = true
            holdUrl = url
            holdMemoryMs = memoryMs
            holdAttempts = 0
            warm(url, memoryMs)
        } else if (!keep && hold) {
            release()
        }
    }

    // No longer kept: the socket closes after the memory window, as after a question.
    private fun release() {
        hold = false
        holdRetry?.cancel()
        if (socket != null && live == null) {
            idle?.cancel()
            idle = scope.launch {
                delay(holdMemoryMs)
                close()
            }
        }
    }

    private fun presenceJson(worn: Boolean?): String = JSONObject().put("type", "presence").put("worn", worn ?: JSONObject.NULL).toString()

    /**
     * The put-on report: the engine tells what is pending as a turn of its agent's own, or says there is nothing.
     * Not connected, it connects first and waits at most [connectMs] for the engine; then at most [answerMs] for its answer.
     */
    suspend fun report(url: String, memoryMs: Long, connectMs: Long = REPORT_CONNECT_MS, answerMs: Long = REPORT_ANSWER_MS): EngineReport {
        val waiting = synchronized(this) {
            warm(url, memoryMs)
            ready
        }
        val known = withTimeoutOrNull(connectMs) { waiting.await() } ?: return EngineReport.Failed("the speech engine was not ready within ${connectMs / 1000} s")
        if ("report" !in known) return EngineReport.Failed("this speech engine has no put-on report")
        val id = synchronized(this) { "report-${++reportCount}" }
        val answer = CompletableDeferred<EngineReport>().also { reports[id] = it }
        try {
            val sent = synchronized(this) { socket?.send(JSONObject().put("type", "report").put("id", id).toString()) == true }
            if (!sent) return EngineReport.Failed("the connection to the speech engine closed")
            return withTimeoutOrNull(answerMs) { answer.await() } ?: EngineReport.Failed("no answer within ${answerMs / 1000} s")
        } finally {
            reports.remove(id)
        }
    }

    // A turn of the agent's own begins: its sentences and audio follow on this socket.
    @Synchronized
    private fun startOwn(turnId: String): EngineTurn {
        own?.let { stopOwn(it) }
        return EngineTurn(turnId, rate, ::played).also { own = it }
    }

    /** How much of [turn] was played: the engine counts that much of it as heard. */
    @Synchronized
    internal fun played(turn: EngineTurn, stopped: Boolean) {
        if (turn.told) return
        turn.told = true
        turn.receiving = false
        turn.audio.close()
        if (own === turn) own = null
        socket?.send(
            JSONObject().put("type", "played").put("turn_id", turn.turnId).put("played_s", turn.playedS).put("stopped", stopped).toString(),
        )
    }

    private fun stopOwn(turn: EngineTurn) = played(turn, stopped = true)

    /** Ask: [pcm] is the question at 16 kHz as the glasses' microphone heard it, [text] the glasses' own words for it. */
    @Synchronized
    fun ask(url: String, text: String, pcm: ShortArray?, method: String, memoryMs: Long): Reply {
        val ws = warm(url, memoryMs)
        // A question takes the speakers from a turn of the agent's own; the engine hears how far that one got first.
        own?.let { stopOwn(it) }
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
        own?.let { stopOwn(it) }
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

    /**
     * The wearer called [reply] off with the button, [playedS] seconds into its speech: it stops, and the engine's agent
     * keeps it as cancelled with only what was played. An engine without `cancel` is sent an interrupt instead.
     */
    @Synchronized
    fun cancel(reply: Reply, playedS: Double) {
        if (current !== reply) return
        current = null
        reply.cancelled = true
        reply.problem = reply.problem ?: "cancelled"
        reply.audio.close()
        val type = if ("cancel" in features) "cancel" else "interrupt"
        socket?.send(JSONObject().put("type", type).put("played_s", playedS).toString())
    }

    @Synchronized
    fun close() {
        idle?.cancel()
        socket?.close(1000, null)
        socket = null
        fail("the connection closed")
        lose()
    }

    // The socket is gone: a turn of the agent's own is given back by the engine, a report gets no answer.
    private fun lose() {
        own?.let {
            it.told = true
            it.receiving = false
            it.audio.close()
        }
        own = null
        reports.values.forEach { it.complete(EngineReport.Failed("the connection to the speech engine closed")) }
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
        lose()
        live?.lost(why)
        if (hold && live == null) {
            // Worn: won back after an engine update or restart, waiting longer each time it stays away.
            val wait = minOf(HOLD_RETRY_MAX_MS, RETRY_FIRST_MS shl minOf(holdAttempts++, 7))
            holdRetry?.cancel()
            holdRetry = scope.launch {
                delay(wait)
                synchronized(this@SpeechEngine) {
                    if (hold && socket == null && live == null) warm(holdUrl, holdMemoryMs)
                }
            }
        }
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
                    val known = m.optJSONArray("features")?.let { a -> (0 until a.length()).map(a::optString).toSet() }.orEmpty()
                    synchronized(this@SpeechEngine) {
                        if (webSocket === socket) {
                            features = known
                            ready.complete(known)
                            holdAttempts = 0
                            if (hold && "announce" !in known) release()
                        }
                    }
                    say("Speech engine: ${m.optString("agent")} is listening (conversation ${m.optString("conversation")}, ${m.optInt("turns")} turns so far)")
                }
                "presence" -> say("Speech engine: told the glasses are " + when {
                    m.isNull("worn") -> "in an unknown state"
                    m.optBoolean("worn") -> "worn" + if (m.optBoolean("announce")) "; it speaks up with news" else ""
                    else -> "not worn"
                })
                "report" -> {
                    val turnId = m.optString("turn_id").takeIf { !m.isNull("turn_id") && it.isNotEmpty() }
                    val waiting = reports.remove(m.optString("id"))
                    val result = if (m.optBoolean("news") && turnId != null) EngineReport.Turn(startOwn(turnId))
                    else EngineReport.NoNews(elsewhere = m.optBoolean("news"))
                    // Asked too late, or the question came first: it was not played.
                    if (waiting?.complete(result) != true) (result as? EngineReport.Turn)?.turn?.played(stopped = true)
                }
                "announce" -> {
                    val turn = startOwn(m.optString("turn_id"))
                    if (worn == true) onOwnTurn(turn) else turn.played(stopped = true)
                }
                "turn" -> reply?.question = m.optString("text")
                "sentence" -> own?.takeIf { it.turnId == m.optString("turn_id") }?.sentences?.add(m.optString("text"))
                    ?: reply?.sentences?.add(m.optString("text"))
                "reply_end" -> own?.takeIf { it.turnId == m.optString("turn_id") && !m.isNull("turn_id") }?.let {
                    it.receiving = false
                    it.audio.close()
                } ?: reply?.let {
                    if (m.optBoolean("cancelled")) {
                        it.calledOff = true
                        it.question = m.optString("heard").ifEmpty { m.optString("given") }
                    }
                    if (m.optBoolean("empty")) it.problem = if (it.calledOff) "called off" else "it heard no words"
                    m.optString("error").takeIf { e -> e.isNotEmpty() }?.let { e -> it.problem = e }
                    it.audio.close()
                    current = null
                }
                "interrupted" -> own?.takeIf { it.turnId == m.optString("turn_id") && !m.isNull("turn_id") }?.let {
                    it.receiving = false
                    it.audio.close()
                } ?: reply?.let {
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
            val own = own?.takeIf { it.receiving }
            live?.audio(pcm, rate) ?: own?.audio?.trySend(pcm) ?: current?.audio?.trySend(pcm)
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

        /** Worn: how long between tries to win back an engine that went away. */
        const val HOLD_RETRY_MAX_MS = 60_000L

        /** The put-on report: a stopped engine loads for about 10 s, longer than a wearer waits for a greeting. */
        const val REPORT_CONNECT_MS = 8_000L

        /** The engine looks for news for at most 3 s before it answers. */
        const val REPORT_ANSWER_MS = 5_000L

        /** The address typed in, with or without the path: the engine's front door serves the glasses on /visor. */
        fun endpoint(url: String): String {
            val base = url.trim().trimEnd('/').let { if ("://" in it) it else "https://$it" }
                .replaceFirst(Regex("^ws", RegexOption.IGNORE_CASE), "http")
            return if (base.endsWith("/visor")) base else "$base/visor"
        }
    }
}
