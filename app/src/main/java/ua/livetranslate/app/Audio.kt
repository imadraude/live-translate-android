package ua.livetranslate.app

import android.annotation.SuppressLint
import android.media.*
import android.media.projection.MediaProjection
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

private const val AUDIO_TAG = "LiveTranslate.Audio"
private const val SPEAKER_BYTES_PER_MS = 48L // 24 kHz mono PCM16
internal const val SPEAKER_MAX_QUEUE_BYTES = 240_000 // ~5 s at 24 kHz mono PCM16

private fun isTinyZeroPcm(pcm: ByteArray): Boolean =
    pcm.isEmpty() || (pcm.size <= 4 && pcm.all { it == 0.toByte() })

// Thread-safe byte-bounded FIFO for 16-bit mono PCM; drops oldest whole samples on overflow.
class PcmQueue(private val maxBytes: Int) {
    private val lock = Any()
    private val chunks = ArrayDeque<ByteArray>()
    private var headOffset = 0
    private var totalBytes = 0
    private var closed = false
    private var totalDroppedBytes = 0L
    private var peakBytes = 0

    init {
        require(maxBytes >= 2 && maxBytes % 2 == 0) { "maxBytes must be even and >= 2" }
    }

    val bufferedBytes: Int get() = synchronized(lock) { totalBytes }
    val peakBufferedBytes: Int get() = synchronized(lock) { peakBytes }
    val droppedBytes: Long get() = synchronized(lock) { totalDroppedBytes }

    fun push(pcm: ByteArray): Long {
        if (pcm.size < 2) return 0L
        val alignedLen = pcm.size and 1.inv()
        val data = if (alignedLen == pcm.size) pcm else pcm.copyOf(alignedLen)
        synchronized(lock) {
            if (closed) return 0L
            if (data.size > maxBytes) {
                val dropped = totalBytes.toLong() + (data.size - maxBytes).toLong()
                chunks.clear()
                headOffset = 0
                chunks.addLast(data.copyOfRange(data.size - maxBytes, data.size))
                totalBytes = maxBytes
                totalDroppedBytes += dropped
                if (totalBytes > peakBytes) peakBytes = totalBytes
                return dropped
            }
            chunks.addLast(data)
            totalBytes += data.size
            var dropped = 0L
            while (totalBytes > maxBytes) {
                val excess = totalBytes - maxBytes
                val head = chunks.first()
                val avail = head.size - headOffset
                val alignedExcess = if (excess % 2 == 0) excess else excess + 1
                if (alignedExcess >= avail) {
                    chunks.removeFirst()
                    headOffset = 0
                    totalBytes -= avail
                    dropped += avail
                } else {
                    headOffset += alignedExcess
                    totalBytes -= alignedExcess
                    dropped += alignedExcess
                }
            }
            totalDroppedBytes += dropped
            if (totalBytes > peakBytes) peakBytes = totalBytes
            return dropped
        }
    }

    /** Copies up to [maxRead] (even) bytes into [dst]. Returns 0 if empty, -1 if closed and empty. */
    fun popInto(dst: ByteArray, maxRead: Int = dst.size): Int {
        val limit = minOf(dst.size, maxRead) and 1.inv()
        if (limit <= 0) return 0
        synchronized(lock) {
            if (totalBytes == 0) return if (closed) -1 else 0
            var written = 0
            while (written < limit && totalBytes > 0) {
                val head = chunks.first()
                val avail = head.size - headOffset
                val take = minOf(avail, limit - written)
                System.arraycopy(head, headOffset, dst, written, take)
                written += take
                headOffset += take
                totalBytes -= take
                if (headOffset >= head.size) {
                    chunks.removeFirst()
                    headOffset = 0
                }
            }
            return written
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            chunks.clear()
            headOffset = 0
            totalBytes = 0
        }
    }
}

@SuppressLint("MissingPermission")
suspend fun capture(projection: MediaProjection, uid: Int, onFrame: (ByteArray) -> Unit) =
    withContext(Dispatchers.IO) {
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUid(uid).build()
        val format = AudioFormat.Builder().setSampleRate(16000)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
        val record = AudioRecord.Builder().setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(12800, AudioRecord.getMinBufferSize(16000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) * 2))
            .setAudioPlaybackCaptureConfig(config).build()
        try {
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            while (isActive) {
                val buffer = ByteArray(3200)
                var offset = 0
                while (offset < buffer.size) {
                    ensureActive()
                    val n = record.read(buffer, offset, buffer.size - offset)
                    if (!isActive) return@withContext
                    check(n > 0) { "AudioRecord.read failed: $n" }
                    offset += n
                }
                onFrame(buffer)
            }
        } finally {
            runCatching { record.stop() }
            record.release()
        }
    }

class Speaker(scope: CoroutineScope, initial: Float, private val onVoice: (Long) -> Unit, onError: () -> Unit) {
    private val queue = PcmQueue(SPEAKER_MAX_QUEUE_BYTES)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    @Volatile var volume = initial
    @Volatile private var closed = false
    @Volatile private var currentTrack: AudioTrack? = null
    @Volatile private var lastOverflowLogMs = 0L
    @Volatile private var peakPendingMs = 0L
    @Volatile private var voiceEndElapsedMs = 0L

    private fun buildTrack(): AudioTrack {
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE).build()
        val format = AudioFormat.Builder().setSampleRate(24000)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
        val minBuf = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(maxOf(9600, minBuf))
            .build()
    }

    private val writer = scope.launch(Dispatchers.IO) {
        var track: AudioTrack? = null
        var written = 0L
        var lastVolume = Float.NaN
        var consecutiveDead = 0
        var maxTrackFrames = 24000L
        val chunk = ByteArray(2400)

        fun releaseTrack() {
            val t = track
            track = null
            currentTrack = null
            if (t != null) {
                runCatching { t.pause(); t.flush(); t.stop() }
                runCatching { t.release() }
            }
        }

        fun ensureTrack(): AudioTrack {
            track?.let { return it }
            val created = buildTrack()
            created.setVolume(volume)
            created.play()
            track = created
            currentTrack = created
            maxTrackFrames = created.bufferSizeInFrames.toLong().coerceAtLeast(24000L)
            written = 0L
            lastVolume = volume
            return created
        }

        try {
            ensureTrack()
            while (isActive && !closed) {
                val read = queue.popInto(chunk)
                if (read == -1) break
                if (read == 0) {
                    if (wake.receiveCatching().isClosed) break
                    continue
                }
                if (volume > 0f && isActive && !closed) {
                    onVoice(maxOf(read / SPEAKER_BYTES_PER_MS, 50L))
                }
                var offset = 0
                while (offset < read && !closed) {
                    ensureActive()
                    val t = ensureTrack()
                    val v = volume
                    if (v != lastVolume) {
                        t.setVolume(v)
                        lastVolume = v
                    }
                    val n = t.write(chunk, offset, read - offset)
                    if (n == AudioTrack.ERROR_DEAD_OBJECT) {
                        Log.w(AUDIO_TAG, "AudioTrack dead object (route change); recreating")
                        releaseTrack()
                        if (++consecutiveDead > 3) error("AudioTrack repeatedly died")
                        delay(120)
                        continue
                    }
                    if (!isActive || closed) break
                    check(n > 0) { "AudioTrack.write failed: $n" }
                    consecutiveDead = 0
                    written += n / 2
                    val pending = (written - (t.playbackHeadPosition.toLong() and 0xffffffffL))
                        .coerceIn(0L, maxTrackFrames)
                    val trackPendingMs = pending / 24
                    val totalPendingMs = trackPendingMs + queue.bufferedBytes / SPEAKER_BYTES_PER_MS
                    if (totalPendingMs > peakPendingMs) peakPendingMs = totalPendingMs
                    if (v > 0f && isActive && !closed) {
                        voiceEndElapsedMs = android.os.SystemClock.elapsedRealtime() + totalPendingMs
                        onVoice(trackPendingMs)
                    }
                    offset += n
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            Log.e(AUDIO_TAG, "Speaker playback error", e)
            if (isActive && !closed) withContext(Dispatchers.Main) { onError() }
        } finally {
            releaseTrack()
            Log.i(
                AUDIO_TAG,
                "Speaker closed: peakQueueMs=${queue.peakBufferedBytes / SPEAKER_BYTES_PER_MS}, " +
                    "peakPendingMs=$peakPendingMs, droppedMs=${queue.droppedBytes / SPEAKER_BYTES_PER_MS}"
            )
        }
    }

    fun remainingMs(): Long =
        if (closed) 0L else (voiceEndElapsedMs - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)

    fun play(bytes: ByteArray) {
        if (closed || isTinyZeroPcm(bytes)) return
        val dropped = queue.push(bytes)
        if (dropped > 0L) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastOverflowLogMs >= 2000L) {
                lastOverflowLogMs = now
                Log.w(
                    AUDIO_TAG,
                    "Speaker queue overflow: droppedMs=${dropped / SPEAKER_BYTES_PER_MS} " +
                        "totalDroppedMs=${queue.droppedBytes / SPEAKER_BYTES_PER_MS} " +
                        "peakQueueMs=${queue.peakBufferedBytes / SPEAKER_BYTES_PER_MS}"
                )
            }
        }
        wake.trySend(Unit)
    }

    fun close() {
        closed = true
        voiceEndElapsedMs = 0L
        queue.close()
        wake.close()
        runCatching { currentTrack?.pause(); currentTrack?.flush() }
        writer.cancel()
    }
}
