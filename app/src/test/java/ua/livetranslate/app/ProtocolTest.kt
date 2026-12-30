package ua.livetranslate.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class ProtocolTest {
    @Test fun translationSetup() {
        val setup = JSONObject(Protocol.setup(Options())).getJSONObject("setup")
        assertEquals("models/gemini-4-live-translate", setup.getString("model"))
        assertTrue(setup.has("outputAudioTranscription"))
        val gen = setup.getJSONObject("generationConfig")
        assertEquals("AUDIO", gen.getJSONArray("responseModalities").getString(0))
        assertFalse(gen.has("speechConfig"))
        val config = gen.getJSONObject("translationConfig")
        assertEquals("uk", config.getString("targetLanguageCode"))
        assertFalse(config.getBoolean("echoTargetLanguage"))
    }

    @Test fun options() {
        val setup = Protocol.setup(Options(voice = "Kore", model = models.last(), language = "pl"))
        assertTrue(setup.contains("gemini-3.5-live-translate-preview"))
        assertTrue(setup.contains(""""voiceName":"Kore""""))
        assertTrue(setup.contains(""""targetLanguageCode":"pl""""))
        assertFalse(JSONObject(setup).getJSONObject("setup").has("systemInstruction"))
    }

    @Test fun systemInstructionIncludedTrimmedAndCapped() {
        val blank = JSONObject(Protocol.setup(Options(instruction = "   \n  "))).getJSONObject("setup")
        assertFalse(blank.has("systemInstruction"))

        val hint = "  Keep Cloud Run untranslated.  "
        val setup = JSONObject(Protocol.setup(Options(instruction = hint))).getJSONObject("setup")
        val text = setup.getJSONObject("systemInstruction")
            .getJSONArray("parts").getJSONObject(0).getString("text")
        assertEquals("Keep Cloud Run untranslated.", text)

        val longHint = "a".repeat(MAX_INSTRUCTION_CHARS + 120)
        val capped = JSONObject(Protocol.setup(Options(instruction = longHint))).getJSONObject("setup")
            .getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
        assertEquals(MAX_INSTRUCTION_CHARS, capped.length)
    }

    @Test fun captionClearDelayFollowsAudioBuffer() {
        assertEquals(5500L, captionClearDelayMs(0L))
        assertEquals(5500L, captionClearDelayMs(-100L))
        assertEquals(5500L, captionClearDelayMs(2000L))
        assertEquals(6200L, captionClearDelayMs(4200L))
    }

    @Test fun pcmRoundTrip() {
        val frame = ByteArray(3200) { it.toByte() }
        val audio = JSONObject(Protocol.packet(frame))
            .getJSONObject("realtimeInput").getJSONObject("audio")
        assertEquals("audio/pcm;rate=16000", audio.getString("mimeType"))
        assertArrayEquals(frame, Base64.getDecoder().decode(audio.getString("data")))
    }

    @Test fun incoming() {
        val reply = Protocol.parse("""{"serverContent":{"outputTranscription":{"text":"Привіт"},"modelTurn":{"parts":[
            {"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AAEC"}},{"text":"ignored"}]},"turnComplete":true}}""")
        assertEquals("Привіт", reply.text)
        assertArrayEquals(byteArrayOf(0, 1, 2), reply.audio.single())
        assertTrue(reply.end)
    }

    @Test fun signals() {
        assertTrue(Protocol.parse("""{"setupComplete":{}}""").ready)
        val goAway = Protocol.parse("""{"goAway":{"timeLeft":"45s"}}""")
        assertTrue(goAway.goAway)
        assertEquals(45_000L, goAway.goAwayMs)
        assertEquals(12_500L, Protocol.parse("""{"goAway":{"timeLeft":"12.5s"}}""").goAwayMs)
        assertTrue(Protocol.parse("""{"serverContent":{"interrupted":true}}""").interrupt)
        assertEquals(429, Protocol.parse("""{"error":{"code":429}}""").error)
    }

    @Test fun nullFieldsAndTinyZeroPcmIgnored() {
        val zeroFourBytes = Base64.getEncoder().encodeToString(ByteArray(4))
        val realAudio = Base64.getEncoder().encodeToString(byteArrayOf(1, 0, 2, 0))
        val reply = Protocol.parse("""{"serverContent":{
            "outputTranscription":{"text":null},
            "modelTurn":{"parts":[
                {"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$zeroFourBytes"}},
                {"inlineData":{"mimeType":"audio/pcm;rate=24000","data":null}},
                {"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$realAudio"}}
            ]}
        },"error":null,"goAway":null}""")
        assertNull(reply.text)
        assertNull(reply.error)
        assertFalse(reply.goAway)
        assertEquals(1, reply.audio.size)
        assertArrayEquals(byteArrayOf(1, 0, 2, 0), reply.audio.single())
    }

    @Test fun captionWordBoundaryTrimming() {
        assertEquals("hello world", trimCaption("hello world", 320))
        val trimmed = trimCaption("prefix word1 word2 word3", 14)
        assertEquals("word2 word3", trimmed)
    }

    @Test fun silenceAndWake() {
        val gate = SilenceGate()
        val quiet = ByteArray(3200)
        val loud = ByteArray(3200) { if (it % 2 == 1) -30 else 0 }
        repeat(SilenceGate.END_FRAMES - 1) {
            assertEquals(SilenceGate.Action.SEND, gate.accept(quiet))
            assertTrue(gate.lastSilent)
        }
        assertEquals(SilenceGate.Action.END, gate.accept(quiet))
        repeat(SilenceGate.CLOSE_FRAMES - SilenceGate.END_FRAMES - 1) {
            assertEquals(SilenceGate.Action.SKIP, gate.accept(quiet))
        }
        assertEquals(SilenceGate.Action.CLOSE, gate.accept(quiet))
        repeat(100) { assertEquals(SilenceGate.Action.SKIP, gate.accept(quiet)) }
        assertEquals(SilenceGate.PRE_ROLL_FRAMES, gate.history.size)
        assertEquals(SilenceGate.Action.WAKE, gate.accept(loud))
        assertFalse(gate.lastSilent)
        assertEquals(SilenceGate.Action.SEND, gate.accept(quiet))
        assertTrue(gate.lastSilent)
    }
}
