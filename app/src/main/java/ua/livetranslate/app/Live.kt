package ua.livetranslate.app

import android.os.Handler
import android.os.Looper
import okhttp3.*
import okio.ByteString
import java.util.concurrent.TimeUnit

private val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS)
    .followRedirects(false).build()

// Усі переходи стану відбуваються в головному потоці. Події старих сокетів ігноруємо.
class Live(private val key: String, private val options: Options,
           private val status: (String) -> Unit, private val reply: (Protocol.Reply) -> Unit,
           private val fail: (String) -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private val gate = SilenceGate()
    private val queue = ArrayDeque<ByteArray>()
    private var socket: WebSocket? = null
    private var ready = false
    private var retries = 0
    private var waiting = false
    private var ended = false
    private var stopped = false
    private var rotating = false
    private val rotate = Runnable { reconnect() }
    private val retry = Runnable { connect() }
    private val timeout = Runnable { lost(0) }

    fun frame(pcm: ByteArray) {
        if (stopped) return
        when (gate.accept(pcm)) {
            SilenceGate.Action.SEND -> send(pcm)
            SilenceGate.Action.SKIP -> return
            SilenceGate.Action.END -> {
                ended = true
                if (ready) socket?.send(Protocol.END)
                status("Тиша • перевірте відтворення та доступ до звуку")
            }
            SilenceGate.Action.CLOSE -> {
                waiting = true
                disconnect()
                queue.clear()
                status("Очікуємо на звук")
            }
            SilenceGate.Action.WAKE -> {
                ended = false
                if (waiting) {
                    waiting = false
                    connect()
                }
                if (ready) status("Перекладаємо")
                while (gate.history.isNotEmpty()) send(gate.history.removeFirst())
                send(pcm)
            }
        }
    }

    private fun send(pcm: ByteArray) {
        if (ready) {
            val ws = socket ?: return
            if (ws.queueSize() < 110000 && ws.send(Protocol.packet(pcm))) return
            lost(0)
        }
        if (queue.size >= 25) queue.removeFirst()
        queue.addLast(pcm)
    }

    fun connect() {
        if (waiting || stopped || socket != null) return
        status(if (retries == 0) "З’єднуємося з Gemini…" else "Відновлюємо зв’язок…")
        val request = Request.Builder()
            .url("wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent")
            .header("x-goog-api-key", key).build()
        handler.postDelayed(timeout, 15000)
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(Protocol.setup(options))
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onMessage(webSocket, bytes.utf8())
            override fun onMessage(webSocket: WebSocket, text: String) {
                val data = runCatching { Protocol.parse(text) }.getOrNull()
                handler.post {
                    if (socket === webSocket) {
                        if (data == null) fail("Не вдалося прочитати відповідь Gemini") else receive(data)
                    }
                }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                handler.post { if (socket === webSocket) lost(response?.code ?: 0) }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                handler.post {
                    if (socket === webSocket) lost(when {
                        reason.contains("quota", true) -> 429
                        reason.contains("API key", true) -> 401
                        code == 1008 && !ready -> 400
                        else -> code
                    })
                }
            }
        })
    }

    private fun receive(data: Protocol.Reply) {
        data.error?.let { lost(it); return }
        if (data.ready) {
            handler.removeCallbacks(timeout)
            ready = true
            retries = 0
            if (!ended) status("Перекладаємо")
            while (queue.isNotEmpty() && ready) send(queue.removeFirst())
            if (ended && ready) socket?.send(Protocol.END)
        }
        reply(data)
        if (data.goAway && !rotating) {
            rotating = true
            handler.postDelayed(rotate, 35000)
        }
        if (rotating && data.end) reconnect()
    }

    private fun lost(code: Int) {
        disconnect()
        when (code) {
            401, 403 -> fail("Перевірте ключ Gemini та доступ до моделі")
            400, 404 -> fail("Перевірте ключ, модель і вибраний голос")
            429 -> fail("Квоту Gemini вичерпано. Спробуйте пізніше")
            else -> {
                if (retries >= 5) return fail("Зв’язок із Gemini втрачено. Перевірте мережу")
                status("Немає зв’язку • повторна спроба ${retries + 1}/5")
                handler.postDelayed(retry, 1000L shl retries++)
            }
        }
    }

    private fun reconnect() {
        disconnect()
        connect()
    }

    private fun disconnect() {
        handler.removeCallbacksAndMessages(null)
        rotating = false
        ready = false
        socket?.close(1000, null)
        socket = null
    }

    fun close() {
        stopped = true
        disconnect()
        queue.clear()
        gate.history.clear()
    }
}
