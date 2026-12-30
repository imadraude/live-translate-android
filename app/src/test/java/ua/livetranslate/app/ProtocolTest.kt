package ua.livetranslate.app

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class ProtocolTest {
    @Test fun translationSetup() {
        val setup = JsonParser.parseString(Protocol.setup(Options())).asJsonObject["setup"].asJsonObject
        assertEquals("models/gemini-4-live-translate", setup["model"].asString)
        assertTrue(setup.has("outputAudioTranscription"))
        val gen = setup["generationConfig"].asJsonObject
        assertEquals("AUDIO", gen["responseModalities"].asJsonArray[0].asString)
        assertFalse(gen.has("speechConfig"))
        val config = gen["translationConfig"].asJsonObject
        assertEquals("uk", config["targetLanguageCode"].asString)
        assertFalse(config["echoTargetLanguage"].asBoolean)
    }

    @Test fun options() {
        val setup = Protocol.setup(Options(voice = "Kore", model = models.last(), language = "pl"))
        assertTrue(setup.contains("gemini-3.5-live-translate-preview"))
        assertTrue(setup.contains(""""voiceName":"Kore""""))
        assertTrue(setup.contains(""""targetLanguageCode":"pl""""))
    }

    @Test fun pcmRoundTrip() {
        val frame = ByteArray(3200) { it.toByte() }
        val audio = JsonParser.parseString(Protocol.packet(frame)).asJsonObject["realtimeInput"].asJsonObject["audio"].asJsonObject
        assertEquals("audio/pcm;rate=16000", audio["mimeType"].asString)
        assertArrayEquals(frame, Base64.getDecoder().decode(audio["data"].asString))
    }

    @Test fun incoming() {
        val reply = Protocol.parse("""{"serverContent":{"outputTranscription":{"text":"Привіт"},"modelTurn":{"parts":[
            {"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AAEC"}},{"text":"ignored"}]},"turnComplete":true}}""")
        assertEquals("Привіт", reply.text)
        assertArrayEquals(byteArrayOf(0,1,2), reply.audio.single())
        assertTrue(reply.end)
    }

    @Test fun signals() {
        assertTrue(Protocol.parse("""{"setupComplete":{}}""").ready)
        assertTrue(Protocol.parse("""{"goAway":{"timeLeft":"45s"}}""").goAway)
        assertTrue(Protocol.parse("""{"serverContent":{"interrupted":true}}""").interrupt)
        assertEquals(429, Protocol.parse("""{"error":{"code":429}}""").error)
    }

    @Test fun silenceAndWake() {
        val gate = SilenceGate()
        val quiet = ByteArray(3200)
        val loud = ByteArray(3200) { if (it % 2 == 1) -30 else 0 }
        repeat(149) { assertEquals(SilenceGate.Action.SEND, gate.accept(quiet)) }
        assertEquals(SilenceGate.Action.END, gate.accept(quiet))
        repeat(449) { assertEquals(SilenceGate.Action.SKIP, gate.accept(quiet)) }
        assertEquals(SilenceGate.Action.CLOSE, gate.accept(quiet))
        repeat(100) { assertEquals(SilenceGate.Action.SKIP, gate.accept(quiet)) }
        assertEquals(10, gate.history.size)
        assertEquals(SilenceGate.Action.WAKE, gate.accept(loud))
        assertEquals(SilenceGate.Action.SEND, gate.accept(quiet))
    }
}
