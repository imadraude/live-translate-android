package ua.livetranslate.app

import android.annotation.SuppressLint
import android.media.*
import android.media.projection.MediaProjection
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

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
                    check(n > 0)
                    offset += n
                }
                withContext(Dispatchers.Main) { onFrame(buffer) }
            }
        } finally {
            record.release()
        }
    }

class Speaker(scope: CoroutineScope, initial: Float, private val onVoice: (Long) -> Unit, onError: () -> Unit) {
    private val packets = Channel<ByteArray>(32, kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    @Volatile var volume = initial
    private val writer = scope.launch(Dispatchers.IO) {
        try {
            val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE).build()
            val format = AudioFormat.Builder().setSampleRate(24000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
            val track = AudioTrack.Builder().setAudioAttributes(attributes).setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(9600, AudioTrack.getMinBufferSize(24000,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT))).build()
            try {
                track.play()
                var written = 0L
                for (pcm in packets) {
                    var offset = 0
                    while (offset < pcm.size) {
                        ensureActive()
                        track.setVolume(volume)
                        val n = track.write(pcm, offset, minOf(pcm.size - offset, 2400))
                        check(n > 0)
                        written += n / 2
                        val pending = (written - (track.playbackHeadPosition.toLong() and 0xffffffffL)).coerceIn(0L, 24000L)
                        if (volume > 0 && isActive) onVoice(pending / 24)
                        offset += n
                    }
                }
            } finally {
                track.release()
            }
        } catch (e: RuntimeException) {
            if (isActive) withContext(Dispatchers.Main) { onError() }
        }
    }
    fun play(bytes: ByteArray) { packets.trySend(bytes) }
    fun close() {
        writer.cancel()
        packets.cancel()
    }
}
