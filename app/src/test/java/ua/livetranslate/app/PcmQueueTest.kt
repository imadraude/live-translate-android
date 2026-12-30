package ua.livetranslate.app

import org.junit.Assert.*
import org.junit.Test

class PcmQueueTest {
    @Test fun fifoOrderAndPartialReads() {
        val queue = PcmQueue(maxBytes = 12)
        assertEquals(0L, queue.push(byteArrayOf(1, 2, 3, 4)))
        assertEquals(0L, queue.push(byteArrayOf(5, 6, 7, 8)))
        assertEquals(8, queue.bufferedBytes)

        val out = ByteArray(6)
        assertEquals(6, queue.popInto(out))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), out)
        assertEquals(2, queue.bufferedBytes)

        val tail = ByteArray(6)
        assertEquals(2, queue.popInto(tail))
        assertArrayEquals(byteArrayOf(7, 8), tail.copyOfRange(0, 2))
        assertEquals(0, queue.bufferedBytes)
        assertEquals(0, queue.popInto(tail))
    }

    @Test fun overflowDropsOldestWholeSamples() {
        val queue = PcmQueue(maxBytes = 8)
        assertEquals(0L, queue.push(byteArrayOf(1, 10, 2, 20, 3, 30)))
        assertEquals(4L, queue.push(byteArrayOf(4, 40, 5, 50, 6, 60)))
        assertEquals(8, queue.bufferedBytes)
        assertEquals(8, queue.peakBufferedBytes)
        assertEquals(4L, queue.droppedBytes)

        val out = ByteArray(8)
        assertEquals(8, queue.popInto(out))
        assertArrayEquals(byteArrayOf(3, 30, 4, 40, 5, 50, 6, 60), out)
    }

    @Test fun oversizedSingleChunkKeepsNewestAlignedTail() {
        val queue = PcmQueue(maxBytes = 6)
        queue.push(byteArrayOf(9, 9))
        val dropped = queue.push(byteArrayOf(1, 10, 2, 20, 3, 30, 4, 40))
        assertEquals(4L, dropped)
        assertEquals(6, queue.bufferedBytes)
        val out = ByteArray(6)
        assertEquals(6, queue.popInto(out))
        assertArrayEquals(byteArrayOf(2, 20, 3, 30, 4, 40), out)
    }

    @Test fun oddByteChunkIsSampleAligned() {
        val queue = PcmQueue(maxBytes = 10)
        assertEquals(0L, queue.push(byteArrayOf(1, 2, 3)))
        assertEquals(2, queue.bufferedBytes)
        val out = ByteArray(4)
        assertEquals(2, queue.popInto(out))
        assertArrayEquals(byteArrayOf(1, 2), out.copyOfRange(0, 2))
    }

    @Test fun closeSignalsEndAndClearsBuffer() {
        val queue = PcmQueue(maxBytes = 8)
        queue.push(byteArrayOf(1, 2, 3, 4))
        queue.close()
        assertEquals(0, queue.bufferedBytes)
        assertEquals(-1, queue.popInto(ByteArray(4)))
        assertEquals(0L, queue.push(byteArrayOf(5, 6)))
    }
}
