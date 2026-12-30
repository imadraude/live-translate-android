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
        var canceled = false
        var simulatedQueueBytes = 0L

        override fun send(text: String): Boolean {
            if (closed || canceled) return false
            sent.add(text)
            return true
        }
        override fun send(bytes: ByteString): Boolean = !closed && !canceled
        override fun queueSize(): Long = simulatedQueueBytes
        override fun close(code: Int, reason: String?): Boolean {
            closed = true
            return true
        }
        override fun cancel() {
            canceled = true
            closed = true
        }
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
        // Імітуємо 120 КБ у черзі — має поміщатися у WS_SOFT_QUEUE_BYTES (128 КБ).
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

    @Test fun goAwayRespectsTimeLeftDurationWhenStandbyNotReady() = runTest {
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

        // Standby opens immediately while primary remains active.
        assertEquals(2, sockets.size)
        assertFalse(sockets[0].closed)

        // 15s - 10s = 5s: після 4.5 с ще старий сокет, після 5.5 с — fallback reconnect.
        advanceTimeBy(4_500)
        assertEquals(2, sockets.size)
        assertFalse(sockets[0].closed)
        advanceTimeBy(1_000)
        assertEquals(3, sockets.size)
        assertTrue(sockets[0].closed)
        assertTrue(sockets[1].closed)
        assertEquals(1L, live.stats.fallbackRotations)
        live.close()
        runCurrent()
    }

    @Test fun goAwayMakeBeforeBreakPromotesStandbyOnTurnComplete() = runTest {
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
        sockets[0].serverMessage("""{"goAway":{"timeLeft":"50s"}}""")
        runCurrent()

        assertEquals(2, sockets.size)
        assertFalse(sockets[0].closed)

        // Warm up standby; audio still goes to primary until turnComplete.
        sockets[1].open()
        runCurrent()
        assertEquals(1, sockets[1].sent.size) // setup
        sockets[1].serverMessage("""{"setupComplete":{}}""")
        runCurrent()
        assertFalse(sockets[0].closed)

        live.frame(loudFrame())
        runCurrent()
        assertEquals(2, sockets[0].sent.size)
        assertEquals(1, sockets[1].sent.size)

        // turnComplete promotes standby without creating a 3rd socket.
        sockets[0].serverMessage("""{"serverContent":{"turnComplete":true}}""")
        runCurrent()
        assertEquals(2, sockets.size)
        assertTrue(sockets[0].closed)
        assertFalse(sockets[1].closed)
        assertEquals(1L, live.stats.seamlessRotations)

        live.frame(loudFrame())
        runCurrent()
        assertEquals(2, sockets[1].sent.size)
        live.close()
        runCurrent()
    }

    @Test fun goAwayMakeBeforeBreakPromotesAtDeadlineIfNoTurnComplete() = runTest {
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

        sockets[1].open()
        sockets[1].serverMessage("""{"setupComplete":{}}""")
        runCurrent()
        assertFalse(sockets[0].closed)

        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(2, sockets.size)
        assertTrue(sockets[0].closed)
        assertFalse(sockets[1].closed)
        assertEquals(1L, live.stats.seamlessRotations)
        live.close()
        runCurrent()
    }

    @Test fun standbyFailureDoesNotKillPrimary() = runTest {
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
        sockets[0].open()
        sockets[0].serverMessage("""{"setupComplete":{}}""")
        sockets[0].serverMessage("""{"goAway":{"timeLeft":"15s"}}""")
        runCurrent()

        sockets[1].serverFailure(401) // standby failure must not kill active primary
        runCurrent()
        assertTrue(fails.isEmpty())
        assertFalse(sockets[0].closed)
        assertTrue(sockets[1].closed)

        live.frame(loudFrame())
        runCurrent()
        assertEquals(2, sockets[0].sent.size)

        // At deadline, falls back to standard reconnect.
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(3, sockets.size)
        assertTrue(sockets[0].closed)
        assertEquals(1L, live.stats.fallbackRotations)
        live.close()
        runCurrent()
    }

    @Test fun queueLimitsSoftDropAndHardStallCancelsSocket() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sockets = mutableListOf<FakeSocket>()
        var now = 1_000L
        val live = Live(
            key = "k",
            options = Options(),
            status = {},
            reply = {},
            fail = {},
            workDispatcher = dispatcher,
            callbackDispatcher = dispatcher,
            socketFactory = { req, l -> FakeSocket(req, l).also { sockets += it } },
            clock = { now }
        )

        live.connect()
        runCurrent()
        sockets[0].open()
        now = 1_250L
        sockets[0].serverMessage("""{"setupComplete":{}}""")
        runCurrent()
        assertEquals(250L, live.stats.setupLatencyMs)

        // TTFA measured on first audio reply after the first speech frame
        now = 2_000L
        live.frame(loudFrame())
        runCurrent()
        now = 2_820L
        sockets[0].serverMessage(
            """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQACAA=="}}]}}}"""
        )
        runCurrent()
        assertEquals(820L, live.stats.lastTtfaMs)

        // Soft drop at WS_SOFT_QUEUE_BYTES
        sockets[0].simulatedQueueBytes = WS_SOFT_QUEUE_BYTES
        live.frame(loudFrame())
        runCurrent()
        assertEquals(1L, live.stats.softDrops)
        assertEquals(2, sockets[0].sent.size) // setup + first speech frame
        assertFalse(sockets[0].closed)

        // Hard stall cancels stalled socket immediately instead of graceful close
        sockets[0].simulatedQueueBytes = WS_HARD_QUEUE_BYTES
        live.frame(loudFrame())
        runCurrent()
        assertEquals(1L, live.stats.hardStalls)
        assertTrue(sockets[0].canceled)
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
