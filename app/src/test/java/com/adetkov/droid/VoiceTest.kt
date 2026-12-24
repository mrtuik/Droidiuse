package com.adetkov.droid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTest {
    @Test fun aSliceIsPaddedWithSilencePastWhatWasHeard() {
        val s = Samples().apply { add(floatArrayOf(1f, 2f, 3f)) }
        assertArrayEquals(floatArrayOf(0f, 0f, 1f, 2f, 3f, 0f), s.slice(-2, 4), 0f)
        assertArrayEquals(floatArrayOf(2f), s.slice(1, 2), 0f)
        assertArrayEquals(floatArrayOf(0f, 0f), s.slice(5, 7), 0f)
    }

    @Test fun sileroFromV5GetsEachWindowAfterTheSamplesBeforeIt() {
        val seen = mutableListOf<FloatArray>()
        val d = Detector({ seen += it.copyOf(); 0.5f }, {}, context = 64)
        val one = FloatArray(Speech.VAD_WINDOW) { it.toFloat() }
        val two = FloatArray(Speech.VAD_WINDOW) { 1000f + it }
        d.speech(one); d.speech(two)
        assertArrayEquals(FloatArray(64) + one, seen[0], 0f)  // silence before the first
        assertArrayEquals(one.copyOfRange(Speech.VAD_WINDOW - 64, Speech.VAD_WINDOW) + two, seen[1], 0f)
        // v4: the window alone
        val v4 = mutableListOf<FloatArray>()
        Detector({ v4 += it.copyOf(); 0f }, {}, context = 0).apply { speech(one); speech(two) }
        assertArrayEquals(two, v4[1], 0f)
    }

    @Test fun voiceMatchCountsTheSpeechNotThePadding() {
        // 1.5 s of speech with Voice's padding around it is enough; 0.9 s with it (1.5 s in all) is not.
        assertTrue(VoiceMatch.enoughSpeech(FloatArray(MIC_RATE * 3 / 2 + Voice.PADDING)))
        assertFalse(VoiceMatch.enoughSpeech(FloatArray(MIC_RATE * 3 / 2)))
    }
}
