package com.adetkov.droid

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.Executors

/**
 * Reads answers aloud with Pocket TTS on the phone, a sentence at a time so speech starts quickly. Pocket speaks
 * English: in another language, or before the voice is set up, the phone's own text-to-speech reads. Main thread only.
 */
class Speaker(private val ctx: Context, private val speech: Speech) {
    /** Key of the text currently being spoken, if any. */
    var speakingKey by mutableStateOf<String?>(null)
        private set
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "tts").apply { isDaemon = true } }
    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    /** Ducks other audio while Droid speaks. */
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attrs).build()
    private var job: Job? = null

    /** Speaks [markdown] under [key], in place of anything being spoken (a newer answer of the same chat, say). */
    fun speak(key: String, markdown: String) {
        stop()
        val text = stripMarkdown(markdown, spoken = true)
        if (text.isBlank()) return
        speakingKey = key
        if (!pocket()) return speakWithPhone(key, text)
        val j = Job(key, text)
        job = j
        worker.execute { j.run() }
    }

    /** Whether Pocket TTS reads: it's set up, and Droid is in English. */
    private fun pocket() = Language.english(ctx) && speech.speaks

    /** The phone's own text-to-speech, started ahead by [prepare] or with the first [speak]; [ready] once it can talk. */
    private var phone: TextToSpeech? = null
    private var ready = false
    /** What to say once it's ready. */
    private var waiting: (() -> Unit)? = null
    /** The language it was last told to speak. */
    private var spokenIn: java.util.Locale? = null

    private fun phone(): TextToSpeech = phone ?: TextToSpeech(ctx) { ok ->
        main.post {
            ready = ok == TextToSpeech.SUCCESS
            if (ready) phone?.setAudioAttributes(attrs)
            waiting?.let { say -> waiting = null; if (ready) say() else speakingKey = null }
        }
    }.apply {
        setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onDone(id: String) { main.post { done(id) } }
            @Deprecated("Deprecated in Java") override fun onError(id: String) { main.post { done(id) } }
        })
    }.also { phone = it }

    private fun speakWithPhone(key: String, text: String) {
        val t = phone()
        // a paragraph at a time (an utterance holds at most 4000 characters); the last one ends it
        val parts = text.split(Regex("\n+")).map { it.trim().take(TextToSpeech.getMaxSpeechInputLength()) }.filter { it.isNotEmpty() }
        val say = {
            Language.current(ctx).let { if (it != spokenIn) { t.language = it; spokenIn = it } }
            audio.requestAudioFocus(focus)
            parts.forEachIndexed { i, p -> t.speak(p, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, if (i == parts.lastIndex) key else "$key#$i") }
        }
        if (ready) say() else waiting = say
    }

    private fun done(key: String) { if (speakingKey == key) { speakingKey = null; audio.abandonAudioFocusRequest(focus) } }

    /** A read-aloud button: stops [key] if it is being spoken, else speaks it. */
    fun toggle(key: String, markdown: String) = if (speakingKey == key) stop() else speak(key, markdown)

    /** Readies the voice in the background so a coming [speak] starts sooner. */
    fun prepare() { if (pocket()) worker.execute { speech.warmUpVoice() } else phone() }

    fun stop() {
        job?.cancel()
        job = null
        if (phone != null) { waiting = null; phone?.stop(); audio.abandonAudioFocusRequest(focus) }
        speakingKey = null
    }

    fun shutdown() { stop(); worker.shutdown(); phone?.shutdown(); phone = null }

    private inner class Job(private val key: String, private val text: String) {
        @Volatile private var cancelled = false
        @Volatile private var track: AudioTrack? = null

        fun cancel() {
            cancelled = true
            track?.let { try { it.pause(); it.flush() } catch (_: IllegalStateException) {} }
        }

        fun run() {
            audio.requestAudioFocus(focus)
            var written = 0L
            var rate = 0
            try {
                for (sentence in sentences(text)) {
                    if (cancelled) break
                    speech.synthesize(sentence) { samples, r ->
                        if (cancelled) return@synthesize false
                        rate = r
                        val t = track ?: open(r).also { track = it; if (!cancelled) it.play() }
                        t.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
                        written += samples.size
                        !cancelled
                    }
                }
                // Let the buffered tail play out. (Not via stop(), which resets the head position this waits on.)
                val t = track
                if (t != null && !cancelled) {
                    val deadline = System.currentTimeMillis() + written * 1000 / rate + 1000
                    while (!cancelled && t.playbackHeadPosition < written && System.currentTimeMillis() < deadline) Thread.sleep(50)
                }
            } catch (e: Exception) {
                Log.w("Droid", "speech failed", e)
            } finally {
                Log.i("Droid", "spoke ${written} samples, played ${track?.playbackHeadPosition}, cancelled=$cancelled")
                track?.release()
                track = null
                audio.abandonAudioFocusRequest(focus)
                main.post { if (job === this) { job = null; speakingKey = null } }
            }
        }

        private fun open(rate: Int) = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(rate * 4 * 30)  // half a minute of audio, so synthesis runs ahead of playback
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .apply { startThresholdInFrames = rate / 5 }  // by default playback waits until that whole buffer is full
    }
}

/**
 * Splits text into sentences and lines (ending each in a stop), merging short ones so each synthesis call has some
 * context. A long first sentence is cut at its first comma, so speech starts sooner.
 */
internal fun sentences(text: String): List<String> {
    // A stop only ends a sentence before a capital or digit, so "6:45 a.m. on Friday" stays whole.
    val parts = text.split(Regex("(?<=[.!?…])\\s+(?=[A-Z0-9\"“(])|\\n+")).map { it.trim() }.filter { it.isNotEmpty() }
        .map { if (it.last() in ".!?…:;,") it else "$it." }.toMutableList()
    val comma = parts.firstOrNull()?.takeIf { it.length > 80 }?.indexOf(", ", 20) ?: -1
    if (comma > 0) parts[0].let { parts[0] = it.substring(0, comma + 1); parts.add(1, it.substring(comma + 2)) }
    val out = mutableListOf<String>()
    for (p in parts) if (out.size > 1 && out.last().length < 40) out[out.size - 1] = out.last() + " " + p else out += p
    return out
}
