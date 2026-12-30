package ua.livetranslate.app

import android.annotation.SuppressLint
import android.media.*
import android.media.projection.MediaProjection
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel

private const val AUDIO_TAG = "LiveTranslate.Audio"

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
    private val packets = Channel<ByteArray>(32, BufferOverflow.DROP_OLDEST)
    @Volatile var volume = initial
    @Volatile private var closed = false
    @Volatile private var currentTrack: AudioTrack? = null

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
            written = 0L
            lastVolume = volume
            return created
        }

        try {
            ensureTrack()
            for (pcm in packets) {
                if (closed) break
                if (pcm.isEmpty() || (pcm.size <= 4 && pcm.all { it == 0.toByte() })) continue
                var offset = 0
                while (offset < pcm.size && !closed) {
                    ensureActive()
                    val t = ensureTrack()
                    val v = volume
                    if (v != lastVolume) {
                        t.setVolume(v)
                        lastVolume = v
                    }
                    val n = t.write(pcm, offset, minOf(pcm.size - offset, 2400))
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
                    val pending = (written - (t.playbackHeadPosition.toLong() and 0xffffffffL)).coerceIn(0L, 24000L)
                    if (v > 0f && isActive && !closed) onVoice(pending / 24)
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
        }
    }

    fun play(bytes: ByteArray) {
        if (!closed) packets.trySend(bytes)
    }

    fun close() {
        closed = true
        runCatching { currentTrack?.pause(); currentTrack?.flush() }
        writer.cancel()
        packets.cancel()
    }
}
