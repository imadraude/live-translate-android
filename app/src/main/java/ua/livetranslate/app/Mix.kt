package ua.livetranslate.app

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.min

object Sessions {
    // Рядок поточної таблиці відтворення. Записи журналу мають префікс з датою.
    private val row = Regex(
        """^\s*(?:[-+*A-Za-z_][^ ]*\s+){0,2}\d+\s+(yes|no)\s+\d+\s*/\s*(\d+)\s+(\d+)\s+\d+\s+\S+\s+0x\S+\s+\S+\s+\S+\s+\d+\s+(\d+)\s+(\S+)\s+"""
    )

    fun active(lines: Sequence<String>, uid: Int): Set<Int> {
        return byOwner(lines)[uid].orEmpty()
    }

    fun byOwner(lines: Sequence<String>): Map<Int, Set<Int>> {
        val owners = mutableMapOf<Int, Int>()
        val playing = mutableSetOf<Int>()
        var table = false
        for (line in lines) {
            if (line.contains("Client(pid/uid)") && line.contains("Session")) {
                table = line.contains("Usg") && line.contains("ST")
                continue
            }
            if (!table) continue
            val fields = row.find(line)?.groupValues
            if (fields == null) {
                table = false
                continue
            }
            val session = fields[3].toIntOrNull() ?: continue
            if (session <= 0) continue
            val uid = fields[2].toIntOrNull() ?: continue
            owners[session] = if (owners.getOrDefault(session, uid) == uid) uid else -1
            if (fields[1] == "yes" && fields[4] == "3" && fields[5] in listOf("0", "1", "e", "14"))
                playing.add(session)
        }
        return playing.filter { owners.getValue(it) >= 0 }
            .groupBy { owners.getValue(it) }.mapValues { it.value.toSet() }
    }
}

fun Options.sourceLevel(talking: Boolean): Float = when {
    !spoken || volume <= 0f -> 1f
    duck && talking -> min(original, underVoice)
    else -> original
}

fun decibels(level: Float) = 20f * log10(level.coerceIn(.001f, 1f))

class Fade {
    private var start = 1f
    private var end = 1f
    private var since = 0L
    private var current = 1f
    fun step(target: Float, now: Long): Float {
        if (end != target) {
            start = current
            end = target
            since = now
        }
        val duration = if (end < start) 60f else 500f
        val progress = ((now - since) / duration).coerceIn(0f, 1f)
        current = if (progress == 1f) end else start + (end - start) * progress
        return current
    }
}

// Підсилюємо лише слабкі блоки перед перевіркою тиші. Не перевищуємо запас до піку.
class InputLevel {
    private var gain = 1f
    fun adjust(pcm: ByteArray, level: Float) {
        if (level >= 1f) {
            gain = 1f
            return
        }
        fun sample(i: Int) = (pcm[i].toInt() and 255) or (pcm[i + 1].toInt() shl 8)
        var peak = 0
        for (i in pcm.indices step 2) peak = maxOf(peak, abs(sample(i)))
        if (peak < 24) return
        val target = min(1f / level.coerceAtLeast(.08f), (9000f / peak).coerceAtLeast(1f))
        val next = min(target, gain + 3f)
        val first = min(gain, 32000f / peak)
        for (i in pcm.indices step 2) {
            val scale = first + (next - first) * min(1f, i / 320f)
            val v = (sample(i) * scale).toInt().coerceIn(-32768, 32767)
            pcm[i] = v.toByte()
            pcm[i + 1] = (v shr 8).toByte()
        }
        gain = next
    }
}

class SinglePlayer(private val self: Int) {
    private var last: Int? = null
    private var count = 0
    var ambiguous = false
        private set

    fun observe(owners: Set<Int>): Int? {
        // Враховуємо лише звичайні застосунки з поточного профілю Android.
        val candidates = owners.filter {
            it != self && it / 100000 == self / 100000 && it % 100000 in 10000..19999
        }
        ambiguous = candidates.size > 1
        val next = candidates.singleOrNull()
        count = if (next != null && next == last) count + 1 else 1
        last = next
        return next?.takeIf { count >= 2 }
    }
}
