package ua.livetranslate.app

import android.util.Log
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString
import java.util.concurrent.TimeUnit

private const val LIVE_TAG = "LiveTranslate.Live"
internal const val WS_SOFT_QUEUE_BYTES = 131_072L // ~3.0 s of 100 ms base64 frames (fits 25-frame burst)
internal const val WS_HARD_QUEUE_BYTES = 262_144L // ~6.0 s; cancel stalled socket immediately
private const val SOFT_DROP_LOG_INTERVAL_MS = 2_000L

private val client = OkHttpClient.Builder()
    .pingInterval(20, TimeUnit.SECONDS)
    .followRedirects(false)
    .build()

interface LiveSocket {
    fun send(text: String): Boolean
    fun queueSize(): Long
    fun close(code: Int, reason: String?): Boolean
    fun cancel()
}

typealias SocketFactory = (Request, WebSocketListener) -> LiveSocket

private val defaultSocketFactory: SocketFactory = { request, listener ->
    val ws = client.newWebSocket(request, listener)
    object : LiveSocket {
        override fun send(text: String) = ws.send(text)
        override fun queueSize() = ws.queueSize()
        override fun close(code: Int, reason: String?) = ws.close(code, reason)
        override fun cancel() = ws.cancel()
    }
}

private fun logInfo(msg: String) {
    runCatching { Log.i(LIVE_TAG, msg) }
}

private fun logWarn(msg: String, t: Throwable? = null) {
    runCatching { Log.w(LIVE_TAG, msg, t) }
}

data class LiveStats(
    val setupLatencyMs: Long = -1L,
    val lastTtfaMs: Long = -1L,
    val softDrops: Long = 0L,
    val hardStalls: Long = 0L,
    val seamlessRotations: Long = 0L,
    val fallbackRotations: Long = 0L
)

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
// Stale socket callbacks are ignored by connection ID.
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
    private val socketFactory: SocketFactory = defaultSocketFactory,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + workDispatcher)
    private val gate = SilenceGate()
    private val queue = ArrayDeque<ByteArray>()

    private var nextConnId = 0L
    private var socket: LiveSocket? = null
    private var primaryConnId = 0L
    private var ready = false

    private var standbySocket: LiveSocket? = null
    private var standbyConnId = 0L
    private var standbyReady = false
    private var standbyTimeoutJob: Job? = null
    private var standbyStartedMs = 0L

    private var retries = 0
    private var waiting = false
    private var ended = false
    private var stopped = false
    private var rotating = false
    private var rotateDeadlineReached = false
    private var rotateJob: Job? = null
    private var retryJob: Job? = null
    private var timeoutJob: Job? = null

    private var connectStartedMs = 0L
    private var awaitingFirstAudio = true
    private var pendingSpeechAtMs = 0L
    private var lastSoftDropLogMs = 0L

    @Volatile
    var stats: LiveStats = LiveStats()
        private set

    private fun buildRequest(): Request = Request.Builder()
        .url("wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent")
        .header("x-goog-api-key", key)
        .build()

    private fun makeListener(connId: Long): WebSocketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            scope.launch {
                if (stopped) return@launch
                when (connId) {
                    primaryConnId -> socket?.send(Protocol.setup(options))
                    standbyConnId -> standbySocket?.send(Protocol.setup(options))
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onMessage(webSocket, bytes.utf8())

        override fun onMessage(webSocket: WebSocket, text: String) {
            val parsed = runCatching { Protocol.parse(text) }
            scope.launch {
                if (stopped) return@launch
                if (connId != primaryConnId && connId != standbyConnId) return@launch
                val data = parsed.getOrElse {
                    logWarn("Failed to parse Gemini message", it)
                    return@launch
                }
                if (connId == primaryConnId) receive(data) else receiveStandby(data)
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            logWarn("WebSocket failure (http=${response?.code})", t)
            scope.launch {
                if (stopped) return@launch
                when (connId) {
                    primaryConnId -> lost(response?.code ?: 0, abort = true)
                    standbyConnId -> dropStandby("failure http=${response?.code}")
                }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            logWarn("WebSocket closing: code=$code reason=$reason")
            webSocket.close(1000, null)
            scope.launch {
                if (stopped) return@launch
                when (connId) {
                    primaryConnId -> lost(
                        when {
                            reason.contains("quota", true) -> 429
                            reason.contains("API key", true) -> 401
                            code == 1007 || (code == 1008 && !ready) -> 400
                            else -> code
                        },
                        abort = false
                    )
                    standbyConnId -> dropStandby("closing code=$code")
                }
            }
        }
    }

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
        val action = gate.accept(pcm)
        if (!gate.lastSilent && awaitingFirstAudio && pendingSpeechAtMs == 0L) {
            pendingSpeechAtMs = clock()
        }
        when (action) {
            SilenceGate.Action.SEND -> send(pcm)
            SilenceGate.Action.SKIP -> return
            SilenceGate.Action.END -> {
                ended = true
                awaitingFirstAudio = true
                pendingSpeechAtMs = 0L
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
                stats = stats.copy(hardStalls = stats.hardStalls + 1)
                logWarn("WebSocket send queue stalled ($queued bytes); cancelling and reconnecting")
                lost(0, abort = true)
            } else if (queued >= WS_SOFT_QUEUE_BYTES) {
                stats = stats.copy(softDrops = stats.softDrops + 1)
                val now = clock()
                if (now - lastSoftDropLogMs >= SOFT_DROP_LOG_INTERVAL_MS) {
                    lastSoftDropLogMs = now
                    logWarn("WebSocket send queue congested ($queued bytes); softDrops=${stats.softDrops}")
                }
                // Soft-drop frame on short congestion burst instead of tearing down the socket.
                return
            } else if (ws.send(Protocol.packet(pcm))) {
                return
            } else {
                lost(0, abort = true)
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
        val connId = ++nextConnId
        primaryConnId = connId
        connectStartedMs = clock()
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(15_000L)
            if (connId == primaryConnId && !stopped) {
                logWarn("WebSocket setup timed out")
                lost(0, abort = true)
            }
        }
        socket = socketFactory(buildRequest(), makeListener(connId))
    }

    private fun openStandby() {
        if (stopped || waiting || standbySocket != null) return
        val connId = ++nextConnId
        standbyConnId = connId
        standbyReady = false
        standbyStartedMs = clock()
        standbyTimeoutJob?.cancel()
        standbyTimeoutJob = scope.launch {
            delay(15_000L)
            if (connId == standbyConnId && !stopped) {
                dropStandby("setup timed out", abort = true)
            }
        }
        standbySocket = socketFactory(buildRequest(), makeListener(connId))
    }

    private fun dropStandby(reason: String, abort: Boolean = false) {
        if (standbySocket == null && standbyConnId == 0L) return
        logWarn("Dropping standby socket: $reason")
        standbyTimeoutJob?.cancel()
        standbyTimeoutJob = null
        standbyConnId = 0L
        standbyReady = false
        val sb = standbySocket
        standbySocket = null
        if (abort) sb?.cancel() else sb?.close(1000, null)
    }

    private fun promoteStandby(reason: String) {
        val next = standbySocket ?: return
        val nextId = standbyConnId
        val old = socket
        timeoutJob?.cancel()
        timeoutJob = null
        standbyTimeoutJob?.cancel()
        standbyTimeoutJob = null
        rotateJob?.cancel()
        rotateJob = null

        socket = next
        primaryConnId = nextId
        ready = true
        retries = 0

        standbySocket = null
        standbyConnId = 0L
        standbyReady = false
        rotating = false
        rotateDeadlineReached = false

        stats = stats.copy(seamlessRotations = stats.seamlessRotations + 1)
        old?.close(1000, null)
        logInfo("Promoted standby socket ($reason, seamless=${stats.seamlessRotations})")
        while (queue.isNotEmpty() && ready && !stopped) send(queue.removeFirst())
        if (ended && ready && !stopped) socket?.send(Protocol.END)
    }

    private fun receiveStandby(data: Protocol.Reply) {
        if (data.error != null) {
            dropStandby("server error ${data.error}")
            return
        }
        if (data.ready) {
            standbyTimeoutJob?.cancel()
            standbyTimeoutJob = null
            standbyReady = true
            val setupMs = (clock() - standbyStartedMs).coerceAtLeast(0L)
            stats = stats.copy(setupLatencyMs = setupMs)
            logInfo("Standby setupComplete in ${setupMs}ms")
            if (ended || rotateDeadlineReached) {
                promoteStandby(if (ended) "silence" else "deadline")
            }
        }
    }

    private fun receive(data: Protocol.Reply) {
        data.error?.let { lost(it, abort = false); return }
        if (data.ready) {
            timeoutJob?.cancel()
            timeoutJob = null
            ready = true
            retries = 0
            val setupMs = (clock() - connectStartedMs).coerceAtLeast(0L)
            stats = stats.copy(setupLatencyMs = setupMs)
            logInfo("Setup complete in ${setupMs}ms")
            if (!ended) emitStatus(messages.translating)
            while (queue.isNotEmpty() && ready && !stopped) send(queue.removeFirst())
            if (ended && ready && !stopped) socket?.send(Protocol.END)
        }
        if (data.audio.isNotEmpty() && awaitingFirstAudio && pendingSpeechAtMs > 0L) {
            val ttfa = (clock() - pendingSpeechAtMs).coerceAtLeast(0L)
            awaitingFirstAudio = false
            pendingSpeechAtMs = 0L
            stats = stats.copy(lastTtfaMs = ttfa)
            logInfo("TTFA=${ttfa}ms")
        }
        emitReply(data)
        val goAwayMs = data.goAwayMs
        if (goAwayMs != null && !rotating) {
            rotating = true
            rotateDeadlineReached = false
            val rotateIn = (goAwayMs - 10_000L).coerceIn(1_000L, 45_000L)
            logWarn("Received goAway (${goAwayMs}ms), preparing standby (deadline ${rotateIn}ms)")
            rotateJob?.cancel()
            rotateJob = scope.launch {
                delay(rotateIn)
                if (!stopped && rotating) {
                    rotateDeadlineReached = true
                    if (standbyReady) {
                        promoteStandby("deadline")
                    } else {
                        stats = stats.copy(fallbackRotations = stats.fallbackRotations + 1)
                        reconnect()
                    }
                }
            }
            openStandby()
        }
        if (rotating && data.end && standbyReady) {
            promoteStandby("turnComplete")
        }
    }

    private fun lost(code: Int, abort: Boolean) {
        disconnect(abort = abort)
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

    private fun disconnect(abort: Boolean = false) {
        primaryConnId = 0L
        standbyConnId = 0L
        timeoutJob?.cancel()
        timeoutJob = null
        standbyTimeoutJob?.cancel()
        standbyTimeoutJob = null
        rotateJob?.cancel()
        rotateJob = null
        retryJob?.cancel()
        retryJob = null
        rotating = false
        rotateDeadlineReached = false
        ready = false
        standbyReady = false
        awaitingFirstAudio = true
        pendingSpeechAtMs = 0L
        val old = socket
        socket = null
        val sb = standbySocket
        standbySocket = null
        if (abort) {
            old?.cancel()
            sb?.cancel()
        } else {
            old?.close(1000, null)
            sb?.close(1000, null)
        }
    }

    fun close() {
        scope.launch {
            stopped = true
            disconnect()
            queue.clear()
            gate.history.clear()
            val s = stats
            logInfo(
                "Session closed: setupMs=${s.setupLatencyMs} lastTtfaMs=${s.lastTtfaMs} " +
                    "softDrops=${s.softDrops} hardStalls=${s.hardStalls} " +
                    "seamlessRot=${s.seamlessRotations} fallbackRot=${s.fallbackRotations}"
            )
            job.cancel()
        }
    }
}
