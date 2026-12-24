package com.adetkov.droid

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class SpeechToTextTest {
    @Test fun eachLanguageHasItsModel() {
        fun of(tag: String) = SpeechToText.of(Locale.forLanguageTag(tag))
        assertEquals(SpeechToText.PARAKEET_EN, of("en-US"))
        assertEquals(SpeechToText.PARAKEET_EN, of("sv"))  // no model of its own: English's
        for (t in listOf("es", "pt-BR", "fr", "it", "de", "nl", "ru", "uk", "pl")) assertEquals(t, SpeechToText.PARAKEET_V3, of(t))
        for (t in listOf("zh-CN", "ja", "ko")) assertEquals(t, SpeechToText.SENSE_VOICE, of(t))
        for (t in listOf("hi", "id", "in")) assertEquals(t, SpeechToText.QWEN3, of(t))
    }
}
