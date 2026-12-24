package com.adetkov.droid

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the owner reads aloud to enroll: requests like the ones they'll make, with a spread of sounds. */
private val SENTENCES = listOf(
    R.string.settings_vm_sentence_1, R.string.settings_vm_sentence_2, R.string.settings_vm_sentence_3,
    R.string.settings_vm_sentence_4, R.string.settings_vm_sentence_5, R.string.settings_vm_sentence_6,
)
/** An enrollment recording with less speech than this wasn't the whole sentence. */
private const val MIN_ENROLL_SPEECH = MIC_RATE * 7 / 5

private enum class Mode { IDLE, ENROLL, TRY }

/** Voice match settings: download the model, record the voiceprint, try it, turn it on or off, delete it. */
@Composable
fun VoiceMatchScreen(onBack: () -> Unit, onSetup: () -> Unit) {
    val ctx = LocalContext.current
    val app = ctx.applicationContext as DroidApp
    val match = app.voiceMatch
    val setup by app.setup.state.collectAsState()
    val enabled by match.enabled.collectAsState()
    val print by match.print.collectAsState()
    val misses by match.misses.collectAsState()
    val (voice, _) = rememberVoice()
    val withMic = rememberWithMic()
    val scope = rememberCoroutineScope()

    var mode by remember { mutableStateOf(Mode.IDLE) }
    val clips = remember { mutableListOf<FloatArray>() }
    var step by remember { mutableIntStateOf(0) }          // the sentence being read
    var heard by remember { mutableStateOf("") }
    var note by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }     // making the voiceprint or a score
    var score by remember { mutableStateOf<Float?>(null) }
    var tried by remember { mutableStateOf(false) }       // a try has a result (score null: too short)
    var confirmForget by remember { mutableStateOf(false) }
    var making by remember { mutableStateOf<Job?>(null) }  // the voiceprint being made

    LaunchedEffect(setup.voiceMatch) { match.warmUp() }

    fun stop() { making?.cancel(); making = null; working = false; voice.cancel(); mode = Mode.IDLE; heard = ""; clips.clear() }
    BackHandler(mode != Mode.IDLE) { stop() }

    fun record(onAudio: (FloatArray) -> Unit): Unit = withMic {
        heard = ""
        note = null
        voice.start(null,
            onPartial = { heard = it },
            onFinal = { text, audio -> heard = text; onAudio(audio) },
            onNothing = { note = str(R.string.settings_vm_didnt_catch) },
            onError = { note = it },
        )
    }

    fun finishEnroll() {
        working = true
        val recorded = clips.toList()
        making = scope.launch {
            // Cancel meanwhile (stop) cancels this, and withContext then returns no further: nothing is kept.
            val made = withContext(Dispatchers.Default) { runCatching { match.voiceprint(recorded) }.getOrNull() }
            made?.let { match.keep(it.first) }
            making = null
            stop()
            val on = str(if (match.enabled.value) R.string.settings_vm_saved_on else R.string.settings_vm_saved_off)
            note = when {
                made == null -> str(R.string.settings_vm_made_failed)
                made.second < VoiceMatch.THRESHOLD -> str(R.string.settings_vm_saved_odd, on)
                else -> on
            }
        }
    }
    fun readSentence(): Unit = record { audio ->
        if (audio.size - Voice.PADDING < MIN_ENROLL_SPEECH) { note = str(R.string.settings_vm_short_recording); return@record }
        clips += audio
        if (clips.size < SENTENCES.size) { step = clips.size; heard = ""; readSentence() } else finishEnroll()
    }
    fun startEnroll() { clips.clear(); step = 0; mode = Mode.ENROLL; readSentence() }

    fun tryIt() {
        mode = Mode.TRY
        tried = false
        record { audio ->
            working = true
            scope.launch {
                score = withContext(Dispatchers.Default) { runCatching { match.score(audio) }.getOrNull() }
                working = false
                tried = true
            }
        }
    }

    if (confirmForget) ConfirmDialog(
        stringResource(R.string.settings_vm_delete_title), stringResource(R.string.settings_vm_delete_text),
        stringResource(R.string.settings_vm_delete_confirm), { match.forget(); note = null }, { confirmForget = false }, danger = true,
    )

    SubScreen(stringResource(R.string.settings_vm_title), onBack = { if (mode != Mode.IDLE) stop() else onBack() }) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.settings_vm_intro),
                Modifier.padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 8.dp), style = MaterialTheme.typography.bodyMedium, color = P.muted)

            when {
                !setup.voice -> Group(null) {
                    NavItem(R.drawable.ic_voice_settings, stringResource(R.string.settings_vm_speech_title), stringResource(R.string.settings_vm_speech_detail), onSetup, "vm_speech")
                }
                !setup.voiceMatch -> Group(null) {
                    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(R.drawable.ic_voice), null, Modifier.size(22.dp), tint = P.text)
                        Column(Modifier.weight(1f).padding(start = 16.dp)) {
                            Text(stringResource(R.string.settings_vm_model_title), style = MaterialTheme.typography.bodyLarge)
                            Text(stringResource(R.string.settings_vm_model_detail, VoiceMatch.MODEL_MB), style = MaterialTheme.typography.bodySmall, color = P.muted)
                        }
                        TextButton({ app.setup.downloadVoiceMatch() }, Modifier.testTag("vm_download"), enabled = setup.busy == null) {
                            Text(stringResource(R.string.settings_vm_download), color = P.text)
                        }
                    }
                }
                mode == Mode.ENROLL -> Card {
                    Text(stringResource(R.string.settings_vm_read_aloud, step + 1, SENTENCES.size), style = MaterialTheme.typography.labelMedium, color = P.muted)
                    Text(stringResource(SENTENCES[step]), Modifier.padding(top = 12.dp).testTag("vm_sentence"), fontSize = 22.sp, lineHeight = 30.sp,
                        style = MaterialTheme.typography.bodyLarge)
                    Listening(voice, heard, working, if (working) stringResource(R.string.settings_vm_making) else null) { if (voice.listening) voice.finish() else readSentence() }
                    TextButton(::stop, Modifier.align(Alignment.End)) { Text(stringResource(R.string.settings_vm_cancel), color = P.muted) }
                }
                mode == Mode.TRY -> Card {
                    Text(stringResource(R.string.settings_vm_say_anything), style = MaterialTheme.typography.labelMedium, color = P.muted)
                    val result = when {
                        !tried -> null
                        score == null -> stringResource(R.string.settings_vm_too_short_to_tell)
                        score!! >= VoiceMatch.THRESHOLD -> stringResource(R.string.settings_vm_matches, "%.2f".format(score))
                        else -> stringResource(R.string.settings_vm_no_match, "%.2f".format(score), "%.2f".format(VoiceMatch.THRESHOLD))
                    }
                    Listening(voice, heard, working, result) { if (voice.listening) voice.finish() else tryIt() }
                    TextButton(::stop, Modifier.align(Alignment.End).testTag("vm_done")) { Text(stringResource(R.string.settings_vm_done), color = P.muted) }
                }
                print == null -> Group(null) {
                    NavItem(R.drawable.ic_mic, stringResource(R.string.settings_vm_set_up_title),
                        pluralStringResource(R.plurals.settings_vm_set_up_detail, SENTENCES.size, SENTENCES.size), ::startEnroll, "vm_enroll")
                }
                else -> Group(null) {
                    ToggleItem(R.drawable.ic_shield, stringResource(R.string.settings_vm_lock_title), stringResource(R.string.settings_vm_lock_detail), enabled, match::setEnabled, "vm_enabled")
                    Divider()
                    NavItem(R.drawable.ic_mic, stringResource(R.string.settings_vm_try_title), stringResource(R.string.settings_vm_try_detail), ::tryIt, "vm_try")
                    Divider()
                    NavItem(R.drawable.ic_retry, stringResource(R.string.settings_vm_again_title), stringResource(R.string.settings_vm_again_detail), ::startEnroll, "vm_reenroll")
                    Divider()
                    Row(Modifier.fillMaxWidth().clickable { confirmForget = true }.padding(16.dp).testTag("vm_forget"), verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(R.drawable.ic_delete), null, Modifier.size(22.dp), tint = P.danger)
                        Text(stringResource(R.string.settings_vm_delete_row), Modifier.padding(start = 16.dp), style = MaterialTheme.typography.bodyLarge, color = P.danger)
                    }
                }
            }

            if (mode == Mode.IDLE && enabled && print != null && misses >= VoiceMatch.MAX_MISSES) Text(
                pluralStringResource(R.plurals.settings_vm_paused, VoiceMatch.MAX_MISSES, VoiceMatch.MAX_MISSES),
                Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodyMedium, color = P.muted)
            if (mode == Mode.IDLE) note?.let { Text(it, Modifier.padding(horizontal = 4.dp).testTag("vm_note"), style = MaterialTheme.typography.bodyMedium) }
            setup.busy?.let {
                Column(Modifier.padding(horizontal = 4.dp)) {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = P.muted)
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(2.dp)), color = P.ink, trackColor = P.raised)
                }
            }
            setup.error?.let { Text(it, Modifier.padding(horizontal = 4.dp).clickable(onClick = app.setup::dismissError), color = P.danger,
                style = MaterialTheme.typography.bodyMedium) }

            Column(Modifier.padding(top = 16.dp, bottom = 24.dp)) {
                SectionLabel(stringResource(R.string.settings_vm_checks_label), Modifier.padding(start = 4.dp, bottom = 6.dp))
                Text(pluralStringResource(R.plurals.settings_vm_checks_text, VoiceMatch.MAX_MISSES, VoiceMatch.MAX_MISSES),
                    Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodySmall, color = P.muted)
            }
        }
    }
}

@Composable
private fun Card(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(P.surface).padding(20.dp), content = content)

/** The live transcript or a result, and the mic: lit while listening, tap to start (or to stop early). */
@Composable
private fun Listening(voice: Voice, heard: String, working: Boolean, result: String?, onMic: () -> Unit) {
    Text(
        when {
            result != null && !voice.listening -> result
            heard.isNotEmpty() -> heard
            voice.listening -> stringResource(R.string.settings_vm_listening)
            else -> stringResource(R.string.settings_vm_tap_mic)
        },
        Modifier.fillMaxWidth().padding(top = 16.dp).heightIn(min = 22.dp).testTag("vm_heard"),
        color = if (result != null && !voice.listening) P.text else P.muted, style = MaterialTheme.typography.bodyMedium,
    )
    Box(Modifier.fillMaxWidth().padding(top = 16.dp), contentAlignment = Alignment.Center) {
        val lit = voice.listening
        Box(Modifier.size(64.dp).graphicsLayer { val s = if (lit) 1f + voice.level * .28f else 1f; scaleX = s; scaleY = s }
            .clip(CircleShape).background(if (lit) P.call else Lavender).clickable(enabled = !working, onClick = onMic).testTag("vm_mic"),
            contentAlignment = Alignment.Center) {
            if (working) Spinner(size = 22.dp, color = P.text, stroke = 2.dp)
            else Icon(painterResource(R.drawable.ic_mic), stringResource(if (lit) R.string.settings_vm_mic_done else R.string.settings_vm_mic_speak), Modifier.size(26.dp), tint = if (lit) OnCall else CallText)
        }
    }
}
