package ua.livetranslate.app

import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.update
import java.util.concurrent.TimeUnit

private const val MIXER_TAG = "LiveTranslate.Mixer"
private const val EFFECT_PRIORITY = 1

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

private fun createDynamicsEffect(session: Int): DynamicsProcessing {
    // AOSP only implements VARIANT_FAVOR_FREQUENCY_RESOLUTION; VARIANT_FAVOR_TIME_RESOLUTION
    // fails with ERROR_BAD_VALUE inside the native engine on Android 9-17.
    val minimal = DynamicsProcessing.Config.Builder(
        DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2,
        false, 0, false, 0, false, 0, false
    ).build()
    return runCatching { DynamicsProcessing(EFFECT_PRIORITY, session, minimal) }
        .getOrElse { first ->
            Log.w(MIXER_TAG, "Minimal DynamicsProcessing config failed for session $session; trying default", first)
            val fallback = DynamicsProcessing(EFFECT_PRIORITY, session, null)
            try {
                val cfg = fallback.config
                val channel = cfg.getChannelByChannelIndex(0)
                channel.preEq.isEnabled = false
                channel.mbc.isEnabled = false
                channel.postEq.isEnabled = false
                channel.limiter.isEnabled = false
                fallback.setAllChannelsTo(channel)
                fallback
            } catch (e: Exception) {
                runCatching { fallback.release() }
                throw e
            }
        }
}

class SessionGain(session: Int, onStateChange: () -> Unit = {}) : AutoCloseable {
    private val effect: DynamicsProcessing
    private var last = Float.NaN
    init {
        require(session > 0)
        effect = createDynamicsEffect(session)
        try {
            effect.setControlStatusListener { _, _ -> onStateChange() }
            effect.setEnableStatusListener { _, _ -> onStateChange() }
            check(effect.hasControl()) { "No control over DynamicsProcessing on session $session" }
            check(effect.setEnabled(true) == AudioEffect.SUCCESS) {
                "Failed to enable DynamicsProcessing on session $session"
            }
        } catch (e: Exception) {
            runCatching { effect.setControlStatusListener(null) }
            runCatching { effect.setEnableStatusListener(null) }
            runCatching { effect.release() }
            throw e
        }
    }

    fun applyLevel(level: Float) {
        check(effect.hasControl() && effect.enabled) {
            "DynamicsProcessing lost control or disabled"
        }
        if (level != last) {
            effect.setInputGainAllChannelsTo(decibels(level))
            last = level
        }
    }

    override fun close() {
        runCatching { effect.setControlStatusListener(null) }
        runCatching { effect.setEnableStatusListener(null) }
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
        val mainHandler = Handler(Looper.getMainLooper())
        val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                scanTrigger.trySend(Unit)
            }
        }

        worker.launch {
            audioManager?.registerAudioPlaybackCallback(playbackCallback, mainHandler)
            try {
                while (isActive) {
                    val isEnabled = enabled(app.options.value)
                    val next = if (isEnabled) {
                        runCatching { scanAudio(uid) }
                            .onFailure { Log.w(MIXER_TAG, "scanAudio failed", it) }
                            .getOrNull()
                    } else emptySet()
                    if (next != active) {
                        active = next
                        mixerWake.trySend(Unit)
                    }
                    // Реагуємо миттєво на зміну відтворення; частіший fallback, поки сесію ще не знайдено.
                    val fallbackMs = if (isEnabled && next.isNullOrEmpty()) 2_000L else 6_000L
                    if (withTimeoutOrNull(fallbackMs) { scanTrigger.receive() } != null) {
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
            val backoff = SessionBackoff(retryDelayMs = 2000L)
            var previous = ""
            var attempted = false
            try {
                while (isActive) {
                    val now = SystemClock.elapsedRealtime()
                    val o = app.options.value
                    val isEnabled = enabled(o)
                    val ids = active
                    val wanted = if (isEnabled) ids.orEmpty() else emptySet()
                    val talking = now < until
                    val target = o.sourceLevel(talking)
                    val gain = fade.step(target, now)

                    for (id in effects.keys - wanted) effects.remove(id)?.close()
                    backoff.sync(wanted)
                    if (wanted.isEmpty()) attempted = false
                    for (id in backoff.ready(wanted, effects.keys, now)) {
                        attempted = true
                        runCatching { SessionGain(id) { mixerWake.trySend(Unit) } }
                            .onSuccess {
                                effects[id] = it
                                backoff.onAttached(id)
                                Log.i(MIXER_TAG, "Attached DynamicsProcessing to session $id")
                            }
                            .onFailure {
                                backoff.onFailed(id, now)
                                Log.w(MIXER_TAG, "DynamicsProcessing attach failed for session $id", it)
                            }
                    }
                    for (id in effects.keys.toList()) {
                        runCatching { effects[id]?.applyLevel(gain) }
                            .onFailure {
                                Log.w(MIXER_TAG, "applyLevel failed for session $id", it)
                                effects.remove(id)?.close()
                                backoff.onFailed(id, now)
                            }
                    }
                    level = if (effects.isEmpty()) 1f else gain

                    val note = when (mixerState(isEnabled, ids, effects.size, attempted)) {
                        MixerState.OFF -> ""
                        MixerState.NO_DUMP -> app.getString(R.string.mixer_no_dump)
                        MixerState.WAITING -> app.getString(R.string.mixer_waiting)
                        MixerState.UNSUPPORTED -> app.getString(R.string.mixer_unsupported)
                        MixerState.ACTIVE -> app.getString(R.string.mixer_level, (target * 100 + .5f).toInt())
                    }
                    if (note != previous) {
                        app.status.update { if (it.active && mixerJob.isActive) it.copy(mixer = note) else it }
                        previous = note
                    }

                    val retryInMs = backoff.nextRetryInMs(wanted, effects.keys, now)
                    val sleepMs = when {
                        gain != target -> 20L
                        talking -> (until - now).coerceAtLeast(1L)
                        retryInMs != null -> retryInMs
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
