package ua.livetranslate.app

import android.util.Log
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString
import java.util.concurrent.TimeUnit

private const val LIVE_TAG = "LiveTranslate.Live"
private const val WS_SOFT_QUEUE_BYTES = 262_144L
private const val WS_HARD_QUEUE_BYTES = 524_288L

private val client = OkHttpClient.Builder()
    .pingInterval(20, TimeUnit.SECONDS)
    .followRedirects(false)
    .build()

interface LiveSocket {
    fun send(text: String): Boolean
    fun queueSize(): Long
    fun close(code: Int, reason: String?): Boolean
}

typealias SocketFactory = (Request, WebSocketListener) -> LiveSocket

private val defaultSocketFactory: SocketFactory = { request, listener ->
    val ws = client.newWebSocket(request, listener)
    object : LiveSocket {
        override fun send(text: String) = ws.send(text)
        override fun queueSize() = ws.queueSize()
        override fun close(code: Int, reason: String?) = ws.close(code, reason)
    }
}

private fun logWarn(msg: String, t: Throwable? = null) {
    runCatching { Log.w(LIVE_TAG, msg, t) }
}

data class LiveMessages(
    val connecting: String = "Connecting to Gemini…",
    val reconnecting: String = "Reconnecting…",
    val translating: String = "Translating live",
    val silence: String = "Quiet for a bit — check playback and audio access",
    val waitingAudio: String = "Standing by for audio",
    val invalidKey: String = "Check your Gemini API key and model access",
    val invalidConfig: String = "Check your API key, model, and selected voice",
    val quota: String = "Gemini quota reached. Please try again later",
    val lost: String = "Lost connection to Gemini. Check your internet",
    val retrying: (Int, Int) -> String = { attempt, max -> "Connection dropped · retry $attempt/$max" }
)

// All state transitions run serially on a single-threaded background dispatcher.
// Stale socket callbacks are ignored by connection generation.
class Live(
    private val key: String,
    private val options: Options,
    private val status: (String) -> Unit,
    private val reply: (Protocol.Reply) -> Unit,
    private val fail: (String) -> Unit,
    private val messages: LiveMessages = LiveMessages(),
    @OptIn(ExperimentalCoroutinesApi::class)
    workDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    private val callbackDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val socketFactory: SocketFactory = defaultSocketFactory
) {
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + workDispatcher)
    private val gate = SilenceGate()
    private val queue = ArrayDeque<ByteArray>()
    private var socket: LiveSocket? = null
    private var generation = 0L
    private var ready = false
    private var retries = 0
    private var waiting = false
    private var ended = false
    private var stopped = false
    private var rotating = false
    private var rotateJob: Job? = null
    private var retryJob: Job? = null
    private var timeoutJob: Job? = null

    private fun emitStatus(text: String) {
        scope.launch(callbackDispatcher) { status(text) }
    }

    private fun emitReply(data: Protocol.Reply) {
        scope.launch(callbackDispatcher) { reply(data) }
    }

    private fun emitFail(text: String) {
        stopped = true
        disconnect()
        queue.clear()
        gate.history.clear()
        scope.launch(callbackDispatcher) { fail(text) }
    }

    fun frame(pcm: ByteArray) {
        scope.launch { handleFrame(pcm) }
    }

    private fun handleFrame(pcm: ByteArray) {
        if (stopped) return
        when (gate.accept(pcm)) {
            SilenceGate.Action.SEND -> send(pcm)
            SilenceGate.Action.SKIP -> return
            SilenceGate.Action.END -> {
                ended = true
                if (ready) socket?.send(Protocol.END)
                emitStatus(messages.silence)
            }
            SilenceGate.Action.CLOSE -> {
                waiting = true
                disconnect()
                queue.clear()
                emitStatus(messages.waitingAudio)
            }
            SilenceGate.Action.WAKE -> {
                ended = false
                if (waiting) {
                    waiting = false
                    connectNow()
                }
                if (ready) emitStatus(messages.translating)
                while (gate.history.isNotEmpty()) send(gate.history.removeFirst())
                send(pcm)
            }
        }
    }

    private fun send(pcm: ByteArray) {
        if (stopped) return
        if (ready) {
            val ws = socket ?: return
            val queued = ws.queueSize()
            if (queued >= WS_HARD_QUEUE_BYTES) {
                logWarn("WebSocket send queue stalled ($queued bytes); reconnecting")
                lost(0)
            } else if (queued >= WS_SOFT_QUEUE_BYTES) {
                // Soft-drop frame on short congestion burst instead of tearing down the socket.
                return
            } else if (ws.send(Protocol.packet(pcm))) {
                return
            } else {
                lost(0)
            }
        }
        if (stopped) return
        if (queue.size >= 25) queue.removeFirst()
        queue.addLast(pcm)
    }

    fun connect() {
        scope.launch { connectNow() }
    }

    fun onNetworkAvailable() {
        scope.launch {
            if (!stopped && !waiting && socket == null && retryJob?.isActive == true) {
                retryJob?.cancel()
                retryJob = null
                retries = 0
                connectNow()
            }
        }
    }

    private fun connectNow() {
        if (waiting || stopped || socket != null) return
        emitStatus(if (retries == 0) messages.connecting else messages.reconnecting)
        val request = Request.Builder()
            .url("wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent")
            .header("x-goog-api-key", key)
            .build()
        val connId = ++generation
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(15_000L)
            if (connId == generation && !stopped) {
                logWarn("WebSocket setup timed out")
                lost(0)
            }
        }
        socket = socketFactory(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                scope.launch {
                    if (connId == generation && !stopped) {
                        socket?.send(Protocol.setup(options))
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onMessage(webSocket, bytes.utf8())

            override fun onMessage(webSocket: WebSocket, text: String) {
                val parsed = runCatching { Protocol.parse(text) }
                scope.launch {
                    if (connId != generation || stopped) return@launch
                    val data = parsed.getOrElse {
                        logWarn("Failed to parse Gemini message", it)
                        return@launch
                    }
                    receive(data)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                logWarn("WebSocket failure (http=${response?.code})", t)
                scope.launch {
                    if (connId == generation && !stopped) lost(response?.code ?: 0)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                logWarn("WebSocket closing: code=$code reason=$reason")
                webSocket.close(1000, null)
                scope.launch {
                    if (connId != generation || stopped) return@launch
                    lost(when {
                        reason.contains("quota", true) -> 429
                        reason.contains("API key", true) -> 401
                        code == 1007 || (code == 1008 && !ready) -> 400
                        else -> code
                    })
                }
            }
        })
    }

    private fun receive(data: Protocol.Reply) {
        data.error?.let { lost(it); return }
        if (data.ready) {
            timeoutJob?.cancel()
            timeoutJob = null
            ready = true
            retries = 0
            if (!ended) emitStatus(messages.translating)
            while (queue.isNotEmpty() && ready && !stopped) send(queue.removeFirst())
            if (ended && ready && !stopped) socket?.send(Protocol.END)
        }
        emitReply(data)
        val goAwayMs = data.goAwayMs
        if (goAwayMs != null && !rotating) {
            rotating = true
            val rotateIn = (goAwayMs - 10_000L).coerceIn(1_000L, 45_000L)
            logWarn("Received goAway (${goAwayMs}ms), rotating in ${rotateIn}ms")
            rotateJob?.cancel()
            rotateJob = scope.launch {
                delay(rotateIn)
                if (!stopped) reconnect()
            }
        }
        if (rotating && data.end) reconnect()
    }

    private fun lost(code: Int) {
        disconnect()
        if (stopped) return
        when (code) {
            401, 403 -> emitFail(messages.invalidKey)
            400, 404 -> emitFail(messages.invalidConfig)
            429 -> emitFail(messages.quota)
            else -> {
                if (retries >= 5) return emitFail(messages.lost)
                val attempt = retries + 1
                val delayMs = 1000L shl retries++
                emitStatus(messages.retrying(attempt, 5))
                retryJob?.cancel()
                retryJob = scope.launch {
                    delay(delayMs)
                    if (!stopped) connectNow()
                }
            }
        }
    }

    private fun reconnect() {
        disconnect()
        connectNow()
    }

    private fun disconnect() {
        generation++
        timeoutJob?.cancel()
        timeoutJob = null
        rotateJob?.cancel()
        rotateJob = null
        retryJob?.cancel()
        retryJob = null
        rotating = false
        ready = false
        socket?.close(1000, null)
        socket = null
    }

    fun close() {
        scope.launch {
            stopped = true
            disconnect()
            queue.clear()
            gate.history.clear()
            job.cancel()
        }
    }
}
