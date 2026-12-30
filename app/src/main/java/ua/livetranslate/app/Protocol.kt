package ua.livetranslate.app

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

val models = listOf("gemini-4-live-translate", "gemini-3.5-live-translate-preview")
val languageCodes = listOf(
    "uk", "en", "pl", "de", "fr", "es", "it", "pt",
    "nl", "sv", "cs", "ro", "tr", "ja", "ko", "zh"
)
val voices = listOf("", "Kore", "Puck", "Aoede", "Charon", "Fenrir", "Zephyr", "Leda", "Orus")

const val MAX_INSTRUCTION_CHARS = 500

data class Options(
    val language: String = "uk",
    val model: String = models.first(), val voice: String = "",
    val instruction: String = "",
    val spoken: Boolean = true, val captions: Boolean = true, val bubble: Boolean = true,
    val volume: Float = 1f, val font: Float = 19f, val opacity: Float = .78f,
    val original: Float = .20f, val duck: Boolean = true, val underVoice: Float = .08f
)

object Protocol {
    fun setup(o: Options): String {
        val generation = JSONObject().apply {
            put("responseModalities", JSONArray().put("AUDIO"))
            put("translationConfig", JSONObject().apply {
                put("targetLanguageCode", o.language)
                put("echoTargetLanguage", false)
            })
            if (o.voice.isNotEmpty()) {
                val preset = JSONObject().put("voiceName", o.voice)
                val config = JSONObject().put("prebuiltVoiceConfig", preset)
                put("speechConfig", JSONObject().put("voiceConfig", config))
            }
        }
        val setup = JSONObject().apply {
            put("model", "models/" + o.model)
            val hint = o.instruction.trim().take(MAX_INSTRUCTION_CHARS)
            if (hint.isNotEmpty()) {
                put(
                    "systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", hint)))
                )
            }
            put("outputAudioTranscription", JSONObject())
            put("generationConfig", generation)
        }
        return JSONObject().put("setup", setup).toString()
    }

    fun packet(data: ByteArray) =
        """{"realtimeInput":{"audio":{"mimeType":"audio/pcm;rate=16000","data":"${Base64.getEncoder().encodeToString(data)}"}}}"""
    const val END = """{"realtimeInput":{"audioStreamEnd":true}}"""

    data class Reply(
        val ready: Boolean, val end: Boolean, val goAwayMs: Long?, val interrupt: Boolean,
        val audio: List<ByteArray>, val text: String?, val error: Int?
    ) {
        val goAway: Boolean get() = goAwayMs != null
    }

    private fun JSONObject.optNonNullString(key: String): String? =
        if (isNull(key)) null else optString(key, "").takeIf { it.isNotEmpty() }

    internal fun parseDurationMs(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val seconds = trimmed.removeSuffix("s").toDoubleOrNull() ?: return null
        return if (seconds >= 0.0) (seconds * 1000.0).toLong() else null
    }

    fun parse(json: String): Reply {
        val msg = JSONObject(json)
        val content = msg.optJSONObject("serverContent")
        val parts = content?.optJSONObject("modelTurn")?.optJSONArray("parts")
        val audio = if (parts != null) buildList(parts.length()) {
            for (i in 0 until parts.length()) {
                val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                val mime = inline.optNonNullString("mimeType") ?: continue
                val b64 = inline.optNonNullString("data") ?: continue
                if (mime.startsWith("audio/pcm")) {
                    val decoded = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: continue
                    if (decoded.isEmpty() || (decoded.size <= 4 && decoded.all { it == 0.toByte() })) continue
                    add(decoded)
                }
            }
        } else emptyList()

        val goAwayObj = msg.optJSONObject("goAway")
        val goAwayMs = when {
            goAwayObj != null -> parseDurationMs(goAwayObj.optNonNullString("timeLeft")) ?: 45_000L
            msg.has("goAway") && !msg.isNull("goAway") -> 45_000L
            else -> null
        }

        val errObj = msg.optJSONObject("error")
        val error = when {
            errObj != null -> {
                val code = errObj.optInt("code", -1)
                if (code > 0) code else 500
            }
            msg.has("error") && !msg.isNull("error") -> 500
            else -> null
        }

        return Reply(
            ready = msg.has("setupComplete") && !msg.isNull("setupComplete"),
            end = content?.optBoolean("turnComplete", false) == true,
            goAwayMs = goAwayMs,
            interrupt = content?.optBoolean("interrupted", false) == true,
            audio = audio,
            text = content?.optJSONObject("outputTranscription")?.optNonNullString("text"),
            error = error
        )
    }
}

// Один блок — 100 мс PCM16 LE. У режимі очікування тримаємо короткий pre-roll (300 мс).
class SilenceGate(
    private val endFrames: Int = END_FRAMES,
    private val closeFrames: Int = CLOSE_FRAMES,
    private val preRollFrames: Int = PRE_ROLL_FRAMES
) {
    companion object {
        const val END_FRAMES = 150
        const val CLOSE_FRAMES = 950
        const val PRE_ROLL_FRAMES = 3
    }

    enum class Action { SEND, SKIP, END, CLOSE, WAKE }
    private var quiet = 0
    val history = ArrayDeque<ByteArray>()
    var lastSilent: Boolean = true
        private set

    fun accept(frame: ByteArray): Action {
        if (frame.size < 2) {
            lastSilent = true
            return Action.SKIP
        }
        var power = 0L
        var i = 0
        while (i + 1 < frame.size) {
            val sample = (frame[i].toInt() and 255) or (frame[i + 1].toInt() shl 8)
            power += sample.toLong() * sample
            i += 2
        }
        val silent = power < 130L * 130 * (frame.size / 2)
        lastSilent = silent
        if (!silent) {
            val wake = quiet >= endFrames
            quiet = 0
            return if (wake) Action.WAKE else Action.SEND
        }
        quiet++
        if (quiet < endFrames) return Action.SEND
        if (preRollFrames > 0) {
            if (history.size == preRollFrames) history.removeFirst()
            history.addLast(frame)
        }
        return when (quiet) {
            endFrames -> Action.END
            closeFrames -> Action.CLOSE
            else -> Action.SKIP
        }
    }
}
