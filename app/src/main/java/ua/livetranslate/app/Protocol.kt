package ua.livetranslate.app

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.Base64

val models = listOf("gemini-4-live-translate", "gemini-3.5-live-translate-preview")
val languages = linkedMapOf(
    "uk" to "Українська", "en" to "Англійська", "pl" to "Польська", "de" to "Німецька",
    "fr" to "Французька", "es" to "Іспанська", "it" to "Італійська", "ja" to "Японська",
    "ko" to "Корейська", "tr" to "Турецька", "cs" to "Чеська", "ro" to "Румунська"
)
val voices = listOf("", "Kore", "Puck", "Aoede", "Charon", "Fenrir", "Zephyr", "Leda", "Orus")

data class Options(
    val language: String = "uk",
    val model: String = models.first(), val voice: String = "",
    val spoken: Boolean = true, val captions: Boolean = true, val bubble: Boolean = true,
    val volume: Float = 1f, val font: Float = 19f, val opacity: Float = .78f,
    val original: Float = .20f, val duck: Boolean = true, val underVoice: Float = .08f
)

object Protocol {
    fun setup(o: Options): String {
        val generation = JsonObject().apply {
            add("responseModalities", com.google.gson.JsonArray().apply { add("AUDIO") })
            add("translationConfig", JsonObject().apply {
                addProperty("targetLanguageCode", o.language)
                addProperty("echoTargetLanguage", false)
            })
            if (o.voice.isNotEmpty()) {
                val preset = JsonObject().apply { addProperty("voiceName", o.voice) }
                val config = JsonObject().apply { add("prebuiltVoiceConfig", preset) }
                add("speechConfig", JsonObject().apply { add("voiceConfig", config) })
            }
        }
        val setup = JsonObject().apply {
            addProperty("model", "models/" + o.model)
            add("outputAudioTranscription", JsonObject())
            add("generationConfig", generation)
        }
        return JsonObject().apply { add("setup", setup) }.toString()
    }

    fun packet(data: ByteArray) = """{"realtimeInput":{"audio":{"mimeType":"audio/pcm;rate=16000","data":"${Base64.getEncoder().encodeToString(data)}"}}}"""
    const val END = """{"realtimeInput":{"audioStreamEnd":true}}"""

    data class Reply(
        val ready: Boolean, val end: Boolean, val goAway: Boolean, val interrupt: Boolean,
        val audio: List<ByteArray>, val text: String?, val error: Int?
    )

    fun parse(json: String): Reply {
        val msg = JsonParser.parseString(json).asJsonObject
        val content = msg.getAsJsonObject("serverContent")
        val parts = content?.getAsJsonObject("modelTurn")?.getAsJsonArray("parts")
        val audio = parts?.mapNotNull {
            val inline = it.asJsonObject.getAsJsonObject("inlineData") ?: return@mapNotNull null
            if (inline.get("mimeType")?.asString?.startsWith("audio/pcm") == true)
                Base64.getDecoder().decode(inline.get("data").asString) else null
        }.orEmpty()
        return Reply(msg.has("setupComplete"), content?.get("turnComplete")?.asBoolean == true,
            msg.has("goAway"), content?.get("interrupted")?.asBoolean == true, audio,
            content?.getAsJsonObject("outputTranscription")?.get("text")?.asString,
            msg.getAsJsonObject("error")?.let { it.get("code")?.asInt ?: 500 })
    }
}

// Один блок — 100 мс PCM16 LE. У режимі очікування тримаємо останню секунду.
class SilenceGate {
    enum class Action { SEND, SKIP, END, CLOSE, WAKE }
    private var quiet = 0
    val history = ArrayDeque<ByteArray>()
    fun accept(frame: ByteArray): Action {
        var power = 0L
        for (i in frame.indices step 2) {
            val sample = (frame[i].toInt() and 255) or (frame[i + 1].toInt() shl 8)
            power += sample * sample
        }
        val silent = power < 130L * 130 * (frame.size / 2)
        if (!silent) {
            val wake = quiet >= 150
            quiet = 0
            return if (wake) Action.WAKE else Action.SEND
        }
        quiet++
        if (quiet < 150) return Action.SEND
        if (history.size == 10) history.removeFirst()
        history.addLast(frame)
        return when (quiet) {
            150 -> Action.END
            600 -> Action.CLOSE
            else -> Action.SKIP
        }
    }
}
