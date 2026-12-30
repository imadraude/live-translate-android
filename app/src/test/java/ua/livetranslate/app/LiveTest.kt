package ua.livetranslate.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol as OkProtocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveTest {
    private class FakeSocket(
        val request: Request,
        val listener: WebSocketListener
    ) : LiveSocket, WebSocket {
        val sent = mutableListOf<String>()
        var closed = false
        var simulatedQueueBytes = 0L

        override fun send(text: String): Boolean {
            if (closed) return false
            sent.add(text)
            return true
        }
        override fun send(bytes: ByteString): Boolean = !closed
        override fun queueSize(): Long = simulatedQueueBytes
        override fun close(code: Int, reason: String?): Boolean {
            closed = true
            return true
        }
        override fun cancel() { closed = true }
        override fun request(): Request = request

        fun open() {
            val resp = Response.Builder()
                .request(request)
                .protocol(OkProtocol.HTTP_1_1)
                .code(101)
                .message("Switching Protocols")
                .build()
            listener.onOpen(this, resp)
        }

        fun serverMessage(json: String) = listener.onMessage(this, json)
        fun serverClosing(code: Int, reason: String = "") = listener.onClosing(this, code, reason)
        fun serverFailure(httpCode: Int? = null) {
            val resp = httpCode?.let {
                Response.Builder()
                    .request(request)
                    .protocol(OkProtocol.HTTP_1_1)
                    .code(it)
                    .message("Err")
                    .build()
            }
            listener.onFailure(this, RuntimeException("boom"), resp)
        }
    }

    private fun loudFrame() = ByteArray(3200) { if (it % 2 == 1) 20 else 0 }

    @Test fun handshakeFlushesFull25FrameBurstWithoutDisconnect() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sockets = mutableListOf<FakeSocket>()
        val statuses = mutableListOf<String>()
        val fails = mutableListOf<String>()
        val live = Live(
            key = "test-key",
            options = Options(),
            status = { statuses += it },
            reply = {},
            fail = { fails += it },
            workDispatcher = dispatcher,
            callbackDispatcher = dispatcher,
            socketFactory = { req, l -> FakeSocket(req, l).also { sockets += it } }
        )

        live.connect()
        runCurrent()
        assertEquals(1, sockets.size)
        assertEquals("test-key", sockets[0].request.header("x-goog-api-key"))

        // Буферизуємо повні 25 кадрів до setupComplete.
        repeat(25) { live.frame(loudFrame()) }
        runCurrent()

        sockets[0].open()
        runCurrent()
        assertEquals(1, sockets[0].sent.size) // setup
        // Імітуємо 108 КБ у черзі (раніше > 110 КБ рвало сокет!).
        sockets[0].simulatedQueueBytes = 120_000L
        sockets[0].serverMessage("""{"setupComplete":{}}""")
        runCurrent()

        assertTrue(fails.isEmpty())
        assertFalse(sockets[0].closed)
        assertEquals(1 + 25, sockets[0].sent.size)
        assertEquals(LiveMessages().translating, statuses.last())
        live.close()
        runCurrent()
    }

    @Test fun ws1007FailsImmediatelyWithoutRetries() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sockets = mutableListOf<FakeSocket>()
        val fails = mutableListOf<String>()
        val live = Live(
            key = "k",
            options = Options(),
            status = {},
            reply = {},
            fail = { fails += it },
            workDispatcher = dispatcher,
            callbackDispatcher = dispatcher,
            socketFactory = { req, l -> FakeSocket(req, l).also { sockets += it } }
        )

        live.connect()
        runCurrent()
        sockets[0].serverClosing(1007, "invalid voice")
        runCurrent()

        assertEquals(1, fails.size)
        assertEquals(LiveMessages().invalidConfig, fails[0])
        advanceTimeBy(60_000)
        assertEquals(1, sockets.size) // No wasted retries
    }

    @Test fun goAwayRespectsTimeLeftDuration() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sockets = mutableListOf<FakeSocket>()
        val live = Live(
            key = "k",
            options = Options(),
            status = {},
            reply = {},
            fail = {},
            workDispatcher = dispatcher,
            callbackDispatcher = dispatcher,
            socketFactory = { req, l -> FakeSocket(req, l).also { sockets += it } }
        )

        live.connect()
        runCurrent()
        sockets[0].open()
        sockets[0].serverMessage("""{"setupComplete":{}}""")
        sockets[0].serverMessage("""{"goAway":{"timeLeft":"15s"}}""")
        runCurrent()

        // 15s - 10s = 5s: після 4.5 с ще старий сокет, після 5.5 с — перепідключення.
        advanceTimeBy(4_500)
        assertEquals(1, sockets.size)
        advanceTimeBy(1_000)
        assertEquals(2, sockets.size)
        assertTrue(sockets[0].closed)
        live.close()
        runCurrent()
    }

    @Test fun networkAvailableTriggersImmediateReconnect() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sockets = mutableListOf<FakeSocket>()
        val live = Live(
            key = "k",
            options = Options(),
            status = {},
            reply = {},
            fail = {},
            workDispatcher = dispatcher,
            callbackDispatcher = dispatcher,
            socketFactory = { req, l -> FakeSocket(req, l).also { sockets += it } }
        )

        live.connect()
        runCurrent()
        sockets[0].serverFailure() // retry #1 через 1s
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(2, sockets.size)
        sockets[1].serverFailure() // retry #2 через 2s
        runCurrent()
        sockets[1].serverFailure() // ігноруємо старий сокет
        runCurrent()

        // Мережа повернулася миттєво -> не чекаємо 2s!
        live.onNetworkAvailable()
        runCurrent()
        assertEquals(3, sockets.size)
        live.close()
        runCurrent()
    }

    @Test fun malformedJsonDoesNotKillSession() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sockets = mutableListOf<FakeSocket>()
        val fails = mutableListOf<String>()
        val replies = mutableListOf<Protocol.Reply>()
        val live = Live(
            key = "k",
            options = Options(),
            status = {},
            reply = { replies += it },
            fail = { fails += it },
            workDispatcher = dispatcher,
            callbackDispatcher = dispatcher,
            socketFactory = { req, l -> FakeSocket(req, l).also { sockets += it } }
        )

        live.connect()
        runCurrent()
        sockets[0].open()
        sockets[0].serverMessage("""{"setupComplete":{}}""")
        sockets[0].serverMessage("not-json-at-all")
        sockets[0].serverMessage("""{"serverContent":{"outputTranscription":{"text":"Привіт"}}}""")
        runCurrent()

        assertTrue(fails.isEmpty())
        assertEquals("Привіт", replies.last().text)
        live.close()
        runCurrent()
    }
}
