package ua.livetranslate.app

import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.update
import java.util.concurrent.TimeUnit

private const val MIXER_TAG = "LiveTranslate.Mixer"

fun scanAudio(uid: Int): Set<Int> = playingSessions()[uid].orEmpty()

fun playingSessions(): Map<Int, Set<Int>> {
    val proc = ProcessBuilder("/system/bin/dumpsys", "-t", "2", "media.audio_flinger")
        .redirectErrorStream(true).start()
    try {
        var table = false
        val ids = proc.inputStream.bufferedReader().useLines { lines ->
            Sessions.byOwner(lines.onEach { if ("Client(pid/uid)" in it) table = true })
        }
        val exited = proc.waitFor(3, TimeUnit.SECONDS)
        check(exited && proc.exitValue() == 0 && table) {
            "dumpsys failed: exited=$exited, table=$table"
        }
        return ids
    } finally {
        proc.destroyForcibly()
    }
}

class SessionGain(session: Int) : AutoCloseable {
    private val effect: DynamicsProcessing
    private var last = 1f
    init {
        require(session > 0)
        val config = DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_TIME_RESOLUTION, 2,
            false, 0, false, 0, false, 0, false
        ).build()
        effect = DynamicsProcessing(0, session, config)
        try {
            check(effect.hasControl())
            check(effect.setEnabled(true) == AudioEffect.SUCCESS)
        } catch (e: Exception) {
            effect.release()
            throw e
        }
    }

    fun applyLevel(level: Float) {
        if (level != last) {
            check(effect.hasControl() && effect.enabled)
            effect.setInputGainAllChannelsTo(decibels(level))
            last = level
        }
    }

    override fun close() {
        runCatching {
            if (effect.hasControl()) {
                effect.setInputGainAllChannelsTo(0f)
                effect.setEnabled(false)
            }
        }
        runCatching { effect.release() }
    }
}

class SourceMixer(scope: CoroutineScope, private val uid: Int, private val app: App) {
    @Volatile private var until = 0L
    @Volatile private var level = 1f
    private val input = InputLevel()
    private val fade = Fade()
    private val mixerJob = SupervisorJob(scope.coroutineContext.job)
    private val worker = CoroutineScope(mixerJob + Dispatchers.IO)
    @Volatile private var active: Set<Int>? = emptySet()
    private val scanTrigger = Channel<Unit>(Channel.CONFLATED)
    private val mixerWake = Channel<Unit>(Channel.CONFLATED)

    private fun enabled(o: Options) = o.sourceLevel(true) < 1f

    init {
        val audioManager = app.getSystemService(AudioManager::class.java)
        val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                scanTrigger.trySend(Unit)
            }
        }

        worker.launch {
            audioManager?.registerAudioPlaybackCallback(playbackCallback, null)
            try {
                while (isActive) {
                    val next = if (enabled(app.options.value)) {
                        runCatching { scanAudio(uid) }
                            .onFailure { Log.w(MIXER_TAG, "scanAudio failed", it) }
                            .getOrNull()
                    } else emptySet()
                    if (next != active) {
                        active = next
                        mixerWake.trySend(Unit)
                    }
                    // Реагуємо миттєво на зміну відтворення; рідкий fallback раз на 12 с.
                    if (withTimeoutOrNull(12_000L) { scanTrigger.receive() } != null) {
                        delay(250)
                        while (scanTrigger.tryReceive().isSuccess) Unit
                    }
                }
            } finally {
                audioManager?.unregisterAudioPlaybackCallback(playbackCallback)
            }
        }

        worker.launch {
            app.options.collect {
                scanTrigger.trySend(Unit)
                mixerWake.trySend(Unit)
            }
        }

        worker.launch {
            val effects = mutableMapOf<Int, SessionGain>()
            var previous = ""
            var nextRetry = 0L
            var attempted = false
            try {
                while (isActive) {
                    val now = SystemClock.elapsedRealtime()
                    val o = app.options.value
                    val ids = active
                    val wanted = if (enabled(o)) ids.orEmpty() else emptySet()
                    val talking = now < until
                    val target = o.sourceLevel(talking)
                    val gain = fade.step(target, now)

                    for (id in effects.keys - wanted) effects.remove(id)?.close()
                    if (wanted.isEmpty()) attempted = false
                    if (now >= nextRetry && !effects.keys.containsAll(wanted)) {
                        for (id in wanted - effects.keys) {
                            attempted = true
                            runCatching { SessionGain(id) }
                                .onSuccess { effects[id] = it }
                                .onFailure { Log.w(MIXER_TAG, "DynamicsProcessing attach failed for session $id", it) }
                        }
                        nextRetry = now + 2000L
                    }
                    for (id in effects.keys.toList()) {
                        runCatching { effects[id]?.applyLevel(gain) }
                            .onFailure {
                                Log.w(MIXER_TAG, "applyLevel failed for session $id", it)
                                effects.remove(id)?.close()
                            }
                    }
                    level = if (effects.isEmpty()) 1f else gain

                    val note = when {
                        !enabled(o) -> ""
                        ids == null -> app.getString(R.string.mixer_no_dump)
                        wanted.isEmpty() -> app.getString(R.string.mixer_waiting)
                        level == 1f && target < 1f && effects.isEmpty() && attempted -> app.getString(R.string.mixer_unsupported)
                        else -> app.getString(R.string.mixer_level, (target * 100 + .5f).toInt())
                    }
                    if (note != previous) {
                        app.status.update { if (it.active && mixerJob.isActive) it.copy(mixer = note) else it }
                        previous = note
                    }

                    val sleepMs = when {
                        gain != target -> 20L
                        talking -> (until - now).coerceAtLeast(1L)
                        wanted.isNotEmpty() && !effects.keys.containsAll(wanted) -> (nextRetry - now).coerceAtLeast(50L)
                        else -> -1L
                    }
                    if (sleepMs < 0L) {
                        mixerWake.receive()
                    } else if (sleepMs <= 20L) {
                        delay(sleepMs)
                    } else {
                        withTimeoutOrNull(sleepMs) { mixerWake.receive() }
                    }
                }
            } finally {
                effects.values.forEach { it.close() }
                effects.clear()
                level = 1f
            }
        }
    }

    fun voice(bufferedMs: Long) {
        until = SystemClock.elapsedRealtime() + bufferedMs + 160
        mixerWake.trySend(Unit)
    }

    fun reset() {
        until = 0
        mixerWake.trySend(Unit)
    }

    fun prepare(pcm: ByteArray) { input.adjust(pcm, level) }

    fun close() {
        mixerJob.cancel()
    }
}
