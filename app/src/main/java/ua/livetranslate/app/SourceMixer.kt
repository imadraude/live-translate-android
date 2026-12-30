package ua.livetranslate.app

import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.os.SystemClock
import kotlinx.coroutines.*

fun scanAudio(uid: Int): Set<Int> = playingSessions()[uid].orEmpty()

fun playingSessions(): Map<Int, Set<Int>> {
    val proc = ProcessBuilder("/system/bin/dumpsys", "-t", "2", "media.audio_flinger")
        .redirectErrorStream(true).start()
    try {
        var table = false
        val ids = proc.inputStream.bufferedReader().useLines { lines ->
            Sessions.byOwner(lines.onEach { if ("Client(pid/uid)" in it) table = true })
        }
        check(proc.waitFor() == 0 && table)
        return ids
    } finally { proc.destroy() }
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
        check(effect.hasControl() && effect.enabled)
        if (level != last) {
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
    private val effects = mutableMapOf<Int, SessionGain>()
    private val fade = Fade()
    private val mixerJob = SupervisorJob(scope.coroutineContext.job)
    private val worker = CoroutineScope(mixerJob + Dispatchers.IO)
    @Volatile private var active: Set<Int>? = emptySet()

    private fun enabled(o: Options) = o.sourceLevel(true) < 1f

    init {
        worker.launch {
            while (isActive) {
                active = if (enabled(app.options.value)) runCatching { scanAudio(uid) }.getOrNull()
                    else emptySet()
                delay(1200)
            }
        }
        worker.launch {
            var previous = ""
            var nextRetry = 0L
            while (isActive) {
                val now = SystemClock.elapsedRealtime()
                val o = app.options.value
                val ids = active
                val wanted = if (enabled(o)) ids.orEmpty() else emptySet()
                val target = o.sourceLevel(now < until)
                val gain = fade.step(target, now)
                synchronized(effects) {
                    if (!mixerJob.isActive) return@launch
                    for (id in effects.keys - wanted) effects.remove(id)?.close()
                    if (now >= nextRetry && !effects.keys.containsAll(wanted)) {
                        for (id in wanted - effects.keys) {
                            runCatching { SessionGain(id) }.onSuccess { effects[id] = it }
                        }
                        nextRetry = now + 1500
                    }
                    for (id in effects.keys.toList()) {
                        runCatching { effects[id]?.applyLevel(gain) }
                            .onFailure { effects.remove(id)?.close() }
                    }
                    level = if (effects.isEmpty()) 1f else gain
                }
                val note = when {
                    !enabled(o) -> ""
                    ids == null -> "Немає доступу до аудіосесій. Перевірте дозвіл DUMP."
                    wanted.isEmpty() -> "Очікую на звук вибраного застосунку"
                    level == 1f && target < 1f && effects.isEmpty() -> "Цей плеєр не підтримує приглушення"
                    else -> "Оригінал · ${(target * 100 + .5f).toInt()}%"
                }
                if (note != previous) {
                    withContext(Dispatchers.Main) {
                        app.status.value = app.status.value.copy(mixer = note)
                    }
                    previous = note
                }
                delay(if (gain == target) 55 else 20)
            }
        }
    }

    fun voice(bufferedMs: Long) { until = SystemClock.elapsedRealtime() + bufferedMs + 160 }
    fun reset() { until = 0 }
    fun prepare(pcm: ByteArray) { input.adjust(pcm, level) }

    fun close() {
        mixerJob.cancel()
        synchronized(effects) {
            effects.values.forEach { it.close() }
            effects.clear()
        }
    }
}
