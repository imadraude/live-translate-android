package ua.livetranslate.app

import org.junit.Assert.*
import org.junit.Test

class MixTest {
    private val header = "Type     Id Active Client(pid/uid) Session Port Id S  Flags   Format Chn mask SRate ST Usg CT"
    private val row = "       13298    yes   13113/  10399   73945   14789 A  0x000 00000001 00000003  48000  3   1  0   -37"

    @Test fun onlyActiveTracksOfSelectedUid() {
        val lines = sequenceOf(header, row, row.replace("10399","10400").replace("73945","73953"),
            row.replace("yes","no").replace("73945","73771"), row.replace("73945","0"),
            row.replace("73945","73222").replace("3   1","0   2"),
            "12-29 11:54:31 AT::add " + row, row.replace("73945","77771"))
        assertEquals(setOf(73945), Sessions.active(lines, 10399))
    }

    @Test fun mixedAndDuplicateSessions() {
        val other = row.replace("10399","10400")
        assertTrue(Sessions.active(sequenceOf(header,row,header,other),10399).isEmpty())
        val second = "-        P  " + row.trimStart().replace("73945","73951")
        assertEquals(setOf(73945,73951), Sessions.active(sequenceOf(header,row,row,second),10399))
    }

    @Test fun ignoreOwnOutputOtherProfilesAndSystem() {
        val detector = SinglePlayer(10111)
        val uids = setOf(10111, 10399, 110399, 1000)
        assertNull(detector.observe(uids))
        assertEquals(10399, detector.observe(uids))
        assertNull(detector.observe(emptySet()))
        assertNull(detector.observe(uids))
    }

    @Test fun waitUntilOneStablePlayer() {
        val both = Sessions.byOwner(sequenceOf(header, row, row.replace("10399","10400").replace("73945","73953")))
        val d = SinglePlayer(10222)
        assertNull(d.observe(setOf(10399)))
        assertNull(d.observe(both.keys))
        assertTrue(d.ambiguous)
        assertNull(d.observe(setOf(10399)))
        assertNull(d.observe(setOf(10400)))
        assertEquals(10400, d.observe(setOf(10400)))
        assertFalse(d.ambiguous)
    }

    @Test fun twoStreamsOneOwner() {
        val players = Sessions.byOwner(sequenceOf(header, row, row.replace("73945","73953")))
        assertEquals(setOf(10399), players.keys)
        assertEquals(setOf(73945,73953), players.getValue(10399))
    }

    @Test fun levelDuringVoiceAndMute() {
        val o = Options()
        assertEquals(.20f, o.sourceLevel(false))
        assertEquals(.08f, o.sourceLevel(true))
        assertEquals(.20f, o.copy(duck=false).sourceLevel(true))
        assertEquals(1f, o.copy(spoken=false).sourceLevel(true))
        assertEquals(1f, o.copy(volume=0f).sourceLevel(true))
        assertEquals(.05f, o.copy(original=.05f).sourceLevel(true))
        assertEquals(-13.9794f, decibels(.2f), .001f)
        assertEquals(-21.9382f, decibels(.08f), .001f)
    }

    @Test fun smoothRecovery() {
        val f = Fade()
        f.step(.08f, 0)
        assertEquals(.08f, f.step(.08f, 60))
        f.step(.2f, 100)
        assertEquals(.14f, f.step(.2f, 350), .0001f)
        assertEquals(.2f, f.step(.2f, 600))
    }

    @Test fun weakSignalAndClipping() {
        val pcm = ByteArray(3200)
        val adjust = InputLevel()
        adjust.adjust(pcm, .08f)
        assertTrue(pcm.all { it == 0.toByte() })
        for (i in 1 until pcm.size step 2) pcm[i] = 1
        adjust.adjust(pcm, .08f)
        assertTrue(pcm.last() > 1)
        pcm[0] = -1
        pcm[1] = 127
        pcm[3] = -128
        adjust.adjust(pcm, .08f)
        assertTrue(pcm[1] > 0 && pcm[3] < 0)
    }

    @Test fun inputLevelPreservesSilenceGate() {
        val adjust = InputLevel()
        val gate = SilenceGate()
        // Тихий фоновий шум (пік 40, RMS ~7) при приглушенні 8% не повинен ламати SilenceGate.
        val hum = ByteArray(3200)
        for (i in 0 until hum.size step 40) hum[i] = 40
        repeat(149) {
            val frame = hum.copyOf()
            adjust.adjust(frame, .08f)
            assertEquals(SilenceGate.Action.SEND, gate.accept(frame))
        }
        val trigger = hum.copyOf()
        adjust.adjust(trigger, .08f)
        assertEquals(SilenceGate.Action.END, gate.accept(trigger))
    }
}
