package com.adetkov.droid

import android.util.Log
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineQwen3AsrModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsPocketModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.k2fsa.sherpa.onnx.WaveData
import com.k2fsa.sherpa.onnx.WaveReader
import java.io.File
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.concurrent.thread

const val MIC_RATE = 16000

/**
 * The speech-to-text models, one on a phone: the one for Droid's language ([Language]), picked on public speech
 * (FLEURS; docs/how-it-works.md, Languages). Each is sherpa-onnx's release archive [archive], about [mb] MB, for
 * [languages] (Android's codes; Indonesian is "in" in Android's Locale).
 */
enum class SpeechToText(val archive: String, val mb: Int, vararg val languages: String) {
    /** NVIDIA Parakeet Unified EN 0.6B: English, and any language without a model of its own. */
    PARAKEET_EN("sherpa-onnx-nemo-parakeet-unified-en-0.6b-int8-non-streaming", 500, "en"),
    /** NVIDIA Parakeet TDT 0.6B v3: 25 European languages, as fast as Unified EN (which is better in English). */
    PARAKEET_V3("sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8", 490, "es", "fr", "de", "pt", "it", "ru", "uk", "pl", "nl"),
    /** Alibaba's SenseVoice Small: Chinese, Japanese and Korean, about 8× faster than Parakeet. */
    SENSE_VOICE("sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17", 160, "zh", "ja", "ko"),
    /** Qwen3-ASR 0.6B: the only one that hears Hindi well, and the best in Indonesian; about 2× slower than Parakeet. */
    QWEN3("sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25", 880, "hi", "in", "id");

    /** What it loads, in [Speech.STT]. */
    val files get() = when (this) {
        SENSE_VOICE -> listOf("model.int8.onnx", "tokens.txt")
        QWEN3 -> listOf("conv_frontend.onnx", "encoder.int8.onnx", "decoder.int8.onnx", "tokenizer/vocab.json")
        else -> listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")
    }

    companion object {
        /** The model that hears [l]. */
        fun of(l: Locale) = entries.firstOrNull { l.language in it.languages } ?: PARAKEET_EN
        /** The model for the language Droid is in. */
        fun wanted() = of(Language.current())
    }
}

/**
 * The on-device speech models (sherpa-onnx), downloaded into [dir] by [Setup.downloadVoice]: speech-to-text
 * ([SpeechToText], in [STT]; a phone set up before Unified EN has Parakeet TDT 0.6B v2 until [Setup.updateSpeechToText]),
 * Smart Turn for whether the user is done ([Turn]), Pocket TTS for the voice (English: on English phones only), Silero
 * for voice activity ([VAD]; v4 on a phone set up before it, until the same update).
 * The big ones load on first use and are freed by [release]; speech-to-text and the voice each have their own lock so a
 * run can't free them mid-use.
 */
class Speech(val dir: File) {
    private val asrLock = Any()
    private val turnLock = Any()
    private val ttsLock = Any()
    private var asr: OfflineRecognizer? = null
    private var turn: Turn? = null
    private var tts: OfflineTts? = null
    private var voice: WaveData? = null

    /** The speech-to-text model in [STT], by its [MARKER]; null for none marked (Parakeet TDT 0.6B v2, from before). */
    private fun marker(): SpeechToText? = dir.resolve(MARKER).takeIf { it.isFile }?.readText()?.trim()
        ?.let { m -> SpeechToText.entries.firstOrNull { it.archive == m } }
    /** The speech-to-text model there is (v2 loads as Unified EN does). */
    private fun model() = marker() ?: SpeechToText.PARAKEET_EN

    /** Whether Droid can hear: voice activity and a speech-to-text model. */
    val installed get() = (dir.resolve(VAD).isFile || dir.resolve(OLD_VAD).isFile) && model().files.all { dir.resolve("$STT/$it").isFile }
    /** Whether Droid's own voice, Pocket TTS, is here: it speaks English, so only an English phone has it. */
    val speaks get() = POCKET.all { dir.resolve("pocket/$it").isFile }
    /** Whether speech-to-text hears English, so its transcripts' last words can say whether a turn is done ([readsFinished]). */
    val english get() = model() == SpeechToText.PARAKEET_EN

    /**
     * What the voice lacks for Droid's language, in MB, which [Setup.updateSpeechToText] downloads: its speech-to-text
     * model (a newer one, or the language changed), Smart Turn, Silero [VAD], and in English Pocket TTS; 0 when it has
     * it all.
     */
    fun missingMb(): Int {
        val want = SpeechToText.wanted()
        return (if (marker() != want) want.mb else 0) + (if (dir.resolve(TURN).isFile) 0 else TURN_MB) +
            (if (dir.resolve(VAD).isFile) 0 else VAD_MB) + (if (Language.english() && !speaks) POCKET_MB else 0)
    }

    /** The thread every screen's [Voice] transcribes on: one for the app, as one utterance is heard at a time. */
    val transcriber: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "asr").apply { isDaemon = true } }
    /** Smart Turn's thread, beside [transcriber]: a pause is judged while it's transcribed. */
    val turner: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "turn").apply { isDaemon = true } }

    /**
     * Loaded, the models hold about a gigabyte, which the phone's other apps need more while no one talks (watching Dash
     * work, say, with Droid on screen): unused for [IDLE_MS] they're freed, and load again with the next word (~3 s).
     */
    private val idle = Executors.newSingleThreadScheduledExecutor { Thread(it, "speech-idle").apply { isDaemon = true } }
    private var freeing: java.util.concurrent.ScheduledFuture<*>? = null
    private fun used() = synchronized(idle) {
        freeing?.cancel(false)
        freeing = idle.schedule({ release(wait = true) }, IDLE_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun path(name: String) = dir.resolve(name).path

    /** The voice detector: Silero [VAD], or on a phone set up before it, v4 until [Setup.updateSpeechToText]. */
    fun vad(): Detector {
        val newer = dir.resolve(VAD).isFile
        val vad = Vad(config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(model = path(if (newer) VAD else OLD_VAD), windowSize = VAD_WINDOW),
            sampleRate = MIC_RATE, numThreads = 1,
        ))
        return Detector(vad::compute, vad::release, context = if (newer) VAD_CONTEXT else 0)
    }

    /** Loads the recognizer (and Smart Turn) ahead of [transcribe], so it is ready by the time the user stops talking. */
    fun warmUp() { synchronized(asrLock) { recognizer() }; synchronized(turnLock) { turn() }; used() }

    /** The probability that [samples] (ending a moment after the last word) are a finished turn, or null without Smart Turn. */
    fun finished(samples: FloatArray): Float? = synchronized(turnLock) {
        val t = turn() ?: return null
        val start = System.nanoTime()
        t.complete(samples).also { used(); Log.i(TAG, "turn %.2f in %d ms".format(it, (System.nanoTime() - start) / 1_000_000)) }
    }

    /** Loads the voice ahead of [synthesize], e.g. while the agent works on a spoken request. */
    fun warmUpVoice() { synchronized(ttsLock) { synthesizer() }; used() }

    /**
     * Transcribes [samples], by greedy search: beam search (which hotwords would need) is 2.5–4× slower on a Pixel 6a,
     * and each transcription is on the way to sending (see docs/how-it-works.md).
     */
    fun transcribe(samples: FloatArray): String = synchronized(asrLock) {
        val r = recognizer()
        val start = System.nanoTime()
        val stream = r.createStream()
        try {
            // Qwen3-ASR is told the language (else it guesses), and its text is cut where sherpa-onnx 2.0.2 sometimes
            // goes on past the end (fixed in its next release)
            qwen3Language?.let { stream.setOption("language", it) }
            stream.acceptWaveform(samples, MIC_RATE)
            r.decode(stream)
            r.getResult(stream).text.substringBefore("<|endoftext|>").trim()
        } finally {
            stream.release()
            used()
            Log.i(TAG, "transcribed %.1f s in %d ms".format(samples.size / MIC_RATE.toFloat(), (System.nanoTime() - start) / 1_000_000))
        }
    }

    /** Speaks [text], handing audio and its sample rate to [onAudio] as it is made; [onAudio] returns false to stop. */
    fun synthesize(text: String, onAudio: (FloatArray, Int) -> Boolean) = synchronized(ttsLock) {
        val t = synthesizer()
        val ref = voice!!
        val rate = t.sampleRate()
        // An explicit class, not a lambda: the JNI side looks up invoke([F)Ljava/lang/Integer;, which an
        // invokedynamic lambda doesn't have.
        val callback = object : (FloatArray) -> Int {
            override fun invoke(samples: FloatArray) = if (onAudio(samples, rate)) 1 else 0
        }
        t.generateWithConfigAndCallback(text, GenerationConfig(referenceAudio = ref.samples, referenceSampleRate = ref.sampleRate), callback)
        used()
    }

    /** Frees both models off the main thread (or on this one, if [wait]), waiting for any use in progress. */
    fun release(wait: Boolean = false) {
        val free = {
            synchronized(asrLock) { asr?.release(); asr = null }
            synchronized(turnLock) { turn?.release(); turn = null }
            synchronized(ttsLock) { tts?.release(); tts = null; voice = null }
        }
        if (wait) free() else thread(isDaemon = true) { free() }
    }

    private var qwen3Language: String? = null

    private fun recognizer(): OfflineRecognizer = asr ?: timed("speech recognizer") {
        fun stt(name: String) = path("$STT/$name")
        val m = model()
        // Droid's language, if the model hears it: SenseVoice and Qwen3-ASR do better told than guessing
        val language = Language.current().takeIf { it.language in m.languages }
        qwen3Language = if (m == SpeechToText.QWEN3) language?.let(Language::englishName) else null  // "Hindi"
        OfflineRecognizer(config = OfflineRecognizerConfig(modelConfig = when (m) {
            SpeechToText.SENSE_VOICE -> OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(model = stt("model.int8.onnx"), language = language?.language.orEmpty(), useInverseTextNormalization = true),
                tokens = stt("tokens.txt"), numThreads = THREADS,
            )
            // room for about 90 s of speech (13 audio tokens a second) and its words; the defaults hold half a minute
            SpeechToText.QWEN3 -> OfflineModelConfig(
                qwen3Asr = OfflineQwen3AsrModelConfig(convFrontend = stt("conv_frontend.onnx"), encoder = stt("encoder.int8.onnx"),
                    decoder = stt("decoder.int8.onnx"), tokenizer = stt("tokenizer"), maxTotalLen = 2048, maxNewTokens = 512),
                numThreads = THREADS,
            )
            else -> OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(encoder = stt("encoder.int8.onnx"), decoder = stt("decoder.int8.onnx"), joiner = stt("joiner.int8.onnx")),
                tokens = stt("tokens.txt"), modelType = "nemo_transducer", numThreads = THREADS,
            )
        }))
    }.also { asr = it }

    private fun turn(): Turn? = turn ?: dir.resolve(TURN).takeIf { it.isFile }?.let { timed("turn model") { Turn(it, THREADS) } }
        ?.also { turn = it }

    private fun synthesizer(): OfflineTts = tts ?: timed("voice") {
        voice = WaveReader.readWave(path("pocket/voice.wav"))
        OfflineTts(config = OfflineTtsConfig(model = OfflineTtsModelConfig(
            pocket = OfflineTtsPocketModelConfig(
                lmFlow = path("pocket/lm_flow.int8.onnx"), lmMain = path("pocket/lm_main.int8.onnx"),
                encoder = path("pocket/encoder.onnx"), decoder = path("pocket/decoder.int8.onnx"),
                textConditioner = path("pocket/text_conditioner.onnx"), vocabJson = path("pocket/vocab.json"),
                tokenScoresJson = path("pocket/token_scores.json"),
            ),
            numThreads = THREADS,
        )))
    }.also { tts = it }

    private fun <T> timed(what: String, load: () -> T): T {
        val start = System.nanoTime()
        return load().also { Log.i(TAG, "loaded $what in ${(System.nanoTime() - start) / 1_000_000} ms") }
    }

    companion object {
        /** Where the speech-to-text model is: whichever [SpeechToText] it is (the folder is named for the first). */
        const val STT = "parakeet"
        /** Names the model in [STT] by its [SpeechToText.archive]; Parakeet TDT 0.6B v2 had none. */
        const val MARKER = "$STT/model.txt"
        private const val VAD_MB = 2
        private const val TURN_MB = 9
        private const val POCKET_MB = 100
        /** The voice download's size in MB, for Droid's language: Silero, speech-to-text, Smart Turn, in English Pocket TTS. */
        fun downloadMb() = VAD_MB + SpeechToText.wanted().mb + TURN_MB + if (Language.english()) POCKET_MB else 0
        /** Pipecat's Smart Turn v3.2 (int8), pinned to a revision of its Hugging Face repo and checked against its SHA-256. */
        const val TURN = "smart-turn-v3.2-cpu.onnx"
        const val TURN_URL = "https://huggingface.co/pipecat-ai/smart-turn-v3/resolve/f766f81d3cfdf7737ac64aad813d91bbfd56bf93/$TURN"
        const val TURN_SHA256 = "2bb026316b14a660486a75b1733cd3fbab8c2fd0314dc9af7be49f8cca967e4f"
        const val VAD_WINDOW = 512  // 32 ms at 16 kHz
        /**
         * Silero VAD v6.2 (MIT, 2 MB), from its repository at that tag, checked against its SHA-256. Over a Bluetooth
         * headset's narrowband mic it hears far more of the speech than v4, which sherpa-onnx ships, and cuts fewer
         * requests short; on the phone's own mic they're alike (docs/how-it-works.md, End of turn).
         */
        const val VAD = "silero_vad_v6.2.onnx"
        const val VAD_URL = "https://raw.githubusercontent.com/snakers4/silero-vad/v6.2/src/silero_vad/data/silero_vad.onnx"
        const val VAD_SHA256 = "1a153a22f4509e292a94e67d6f9b85e8deb25b4988682b7e174c65279d8788e3"
        /** From v5 on, Silero's model takes each window with the 64 samples before it in front (see [Detector]). */
        private const val VAD_CONTEXT = 64
        /** Silero v4 (sherpa-onnx's export), on phones whose voice was set up before [VAD]. */
        private const val OLD_VAD = "silero_vad.onnx"
        private const val THREADS = 4
        /** How long the models stay loaded unused (see [used]). */
        private const val IDLE_MS = 3 * 60_000L
        private const val TAG = "Droid"
        private val POCKET = listOf(
            "lm_flow.int8.onnx", "lm_main.int8.onnx", "encoder.onnx", "decoder.int8.onnx",
            "text_conditioner.onnx", "vocab.json", "token_scores.json", "voice.wav",
        )
    }
}

/**
 * Silero VAD's speech probability for each [Speech.VAD_WINDOW] samples, its state carried from window to window. From v5
 * on, Silero's model takes each window with the [context] samples before it in front, as Silero's own code gives them;
 * sherpa-onnx's compute hands the model just what it's given, so they're put in front here (v4: none).
 */
class Detector(private val compute: (FloatArray) -> Float, private val free: () -> Unit, private val context: Int) {
    private val input = FloatArray(context + Speech.VAD_WINDOW)

    /** The probability that [frame] ([Speech.VAD_WINDOW] samples, following the last) is speech. */
    fun speech(frame: FloatArray): Float {
        frame.copyInto(input, context)
        return compute(input).also { input.copyInto(input, 0, Speech.VAD_WINDOW, input.size) }
    }

    fun release() = free()
}
