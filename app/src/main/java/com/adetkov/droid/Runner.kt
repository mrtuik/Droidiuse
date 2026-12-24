package com.adetkov.droid

import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

private const val WARM_FOR = 120_000L

/**
 * The oldest a warm process may be to take a message: phone-agent ends one that got none within FIRST_WAIT (3 min), and
 * may do so as the message comes. Only matters when [WARM_FOR] didn't drop it (Android had the app frozen).
 */
private const val WARM_USABLE = 150_000L

/**
 * How long a run that answered keeps its process and hidden screen. A reply in that time goes on on the same screen,
 * with whatever the agent left open there, and the user can look at it or take it over in Watch. The screen keeps the
 * phone awake (see docs/how-it-works.md), so not for long; it stays as long as Watch is open on it.
 */
const val HOLD_FOR = 10 * 60_000L
/** How often a run's lease is renewed while it's wanted, and how long each lasts (see [Proc.lease]). */
const val LEASE_EVERY = 60_000L
const val LEASE_FOR = 150_000L
/** A held screen's lease outlasts its countdown by this: the app closes it, the lease is only for when it can't. */
const val LEASE_SLACK = 30_000L

/**
 * How long an agent has to exit once its stdin is closed after an answer, before it is killed: nothing else would end
 * it (an answered run has nothing to stop), and its screen keeps the phone awake.
 */
private const val EXIT_WITHIN = 30_000L

/**
 * What the agent asks of the app, for the app to act on. Unbounded: acting may take a call into Android each (`su`, or
 * Droid's helper), and a burst waits for that rather than being dropped (the agent was told it's done).
 */
private fun <T> requests() = MutableSharedFlow<T>(extraBufferCapacity = Int.MAX_VALUE)

/** Put before the next message when the user used the hidden screen (Watch's take over) since the agent's last turn. */
internal const val TOOK_OVER = "[I used your hidden screen myself since your last turn, so it may have changed.]\n\n"
/** Told at once when the owner takes the hidden screen while the agent works (Watch's Do it myself), and gives it back. */
internal const val HANDS_ON = "[I'm using your hidden screen myself right now. Leave it alone until I give it back.]"
internal const val HANDS_OFF = "[I'm done with your hidden screen: it's yours again, and it may have changed.]"

/** How soon the same words again are the last request sent twice (see [repeats]). */
private const val REPEAT_WITHIN = 10_000L

/**
 * Whether [text] is chat [c]'s last request again, moments later, with that request still on its way (neither stopped
 * nor answered since): the same message sent twice, not a new one. The owner's chats had two, 2 s and 5 s apart (the
 * second without the first's photo); someone who means it again stops the first, or says it after the answer.
 */
internal fun repeats(c: Conv, text: String, now: Long = System.currentTimeMillis()): Boolean {
    val i = c.messages.indexOfLast { it.kind.opensTurn }
    val last = c.messages.getOrNull(i) ?: return false
    return last.kind == Kind.USER && last.data == null && last.text.trim() == text.trim() && now - last.ts < REPEAT_WITHIN &&
        c.messages.drop(i + 1).none { it.kind == Kind.STATUS || it.kind == Kind.AGENT }
}

/**
 * A chat's run: its process id, and the port and token of its live view, once the run reports them. [started]: when the
 * current request was sent. [closesAt]: when a run that answered will close its screen (null while working or watched).
 */
/** A page chat [conv]'s agent asked to look at, [id] (`droid look`), to draw on its [display]; [html] null: done with it. */
data class Look(val conv: String, val id: String, val display: Int, val html: String?, val base: String? = null)

data class RunInfo(
    val pid: Int? = null, val port: Int? = null, val token: String? = null,
    val started: Long = System.currentTimeMillis(), val closesAt: Long? = null,
)

/**
 * What a working chat's agent did last, for Dash: the kind of its latest step, whether the latest thing was it saying
 * something, and a count of both that goes up with each (so each can be reacted to, even two of a kind in a row).
 */
data class Doing(val work: Work, val n: Int = 0, val said: Boolean = false)

/**
 * Something the agent set for later in chat [conv]: at [at], [text] goes to the chat as from the agent itself
 * (`droid later`), or, with [note], that notification is posted (`droid notify --at`).
 */
data class Wake(val conv: String, val at: Long, val text: String, val note: String? = null)

/**
 * One agent process per chat. Messages sent mid-run go to stdin. After a successful `result` with an app on its hidden
 * screen ([inUse]), the process and the screen stay up for [holdFor] (longer while watched): a message in that time goes
 * to the same process, on the same screen. Then, or at once when the screen is unused, stdin is closed and the agent
 * exits; later messages start a fresh `--resume` process.
 * [prewarm] starts the next process early, while the user is still talking; it waits on stdin until used.
 */
class Runner(
    private val store: Store, private val backend: Backend,
    private val model: (Engine) -> String = { "" },
    /** The engine a new chat starts on. */
    private val engine: () -> Engine = { Engine.CLAUDE },
    /** How long a run that answered waits for the next message (0: it ends at once). */
    private val holdFor: Long = HOLD_FOR,
    /** Where a chat keeps copies of what its answers show (see [Shown]). */
    private val shown: (String) -> File = { File("shown", it) },
    /** Whether an app is in front on the run's hidden screen (its port and token; see [screenInUse]). */
    private val inUse: (Int, String) -> Boolean = { _, _ -> true },
    /** The app in front on the run's hidden screen, which the chat keeps as the app Dash worked in (see [appInFront]). */
    private val inFront: (Int, String) -> String? = { _, _ -> null },
    /** Tells the run's hidden screen whether it's held for the owner: then it sleeps while no one views it (see [holdScreen]). */
    private val holdScreen: (Int, String, Boolean) -> Unit = { _, _, _ -> },
    /** How long an agent has to exit after its answer (see [EXIT_WITHIN]). */
    private val exitWithin: Long = EXIT_WITHIN,
    /** The engine's own commands, as its runs last listed them (see [Ev.Commands]), and where to keep a new list. */
    private val commands: (Engine) -> List<String> = { emptyList() },
    private val keepCommands: (Engine, List<String>) -> Unit = { _, _ -> },
) {
    /** Chats working on a request (conversation id -> its run). */
    val running = MutableStateFlow<Map<String, RunInfo>>(emptyMap())
    /**
     * Chats whose run is up: working, or answered and holding its hidden screen; and, with no port, one whose agent is
     * exiting after its answer, until it has. Every chat in [running] is here too.
     */
    val screens = MutableStateFlow<Map<String, RunInfo>>(emptyMap())
    /** (conversation id, text) for each successful result. */
    val results = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 8)
    /** Where each chat's agent taps its screen, as it does: (chat, x, y) in the screen's pixels. For Dash's eyes. */
    val taps = MutableSharedFlow<Triple<String, Int, Int>>(extraBufferCapacity = 16)
    /** What each chat in [running] is doing, as it does it (see [Doing]). */
    val doing = MutableStateFlow<Map<String, Doing>>(emptyMap())
    /** Pages the agent showed (`droid show`): (chat, page id), for the app to put where the page asked to be. */
    val pages = requests<Pair<String, String>>()
    /** Wake-ups the agent asked for (`droid later`), for the app to schedule. */
    val wakes = requests<Wake>()
    /** What the agent of a chat takes back that it set for later (`droid later --cancel ID`): the chat, and the id or its start. */
    val unwakes = requests<Pair<String, String>>()
    /** Notifications the agent posts, updates or takes away (`droid notify`): (chat, its spec), for the app. */
    val notes = requests<Pair<String, JSONObject>>()
    /** What the agent says out loud (`droid say`): (chat, text), for the app to speak. */
    val says = requests<Pair<String, String>>()
    /** Pages the agent asked to look at (`droid look`), to draw on its display; one with no html is done with. */
    val looks = requests<Look>()
    /** Chats whose agent took over (or silenced) their answer's notification this turn (`droid notify --id chat`). */
    val ownNote: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Notifications the agent's command waits on ("chat/id": `droid notify --wait`), until it's answered (see Notify). */
    val noteWaits: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private class Run {
        var proc: Proc? = null
        /** Its process's pid and live view, as the process reported them; null again once it has exited. */
        var pid: Int? = null
        var port: Int? = null
        var token: String? = null
        var session: String? = null
        var stdinOpen = false
        /** The process's latest turn has its result: nothing the chat asked is being worked on in it. */
        var gotResult = false
        var stopped = false
        var deleted = false
        val queue = ArrayList<String>()
        var engine = Engine.CLAUDE
        /** Answered: the process and its screen wait for the next message, until [closer] closes stdin. */
        var idle = false
        var closer: Job? = null
        /** Kills its process if it hasn't exited in time after its answer (see [letExit]). */
        var exitTimer: Job? = null
        /** Watch is open on it: a screen held after answering stays while the user looks. */
        var watched = false
        /** The user used the screen since the agent's last turn; the next message says so. */
        var touched = false
        /** When its held screen closes ([hold]); null while working or watched. */
        var closesAt: Long? = null
        /** Stop was tapped as its answer landed: its screen closes rather than wait for a reply (see [stop]). */
        var closeOnAnswer = false
        /** The owner has its screen in their hands while it works, and it was told so (see [touched]). */
        var handsOn = false
        /** Its screen was told it's held (see [tellHeld]). */
        var heldScreen = false
        /** Renews its process's lease while the run is wanted (see [lease]). */
        var leaser: Job? = null
    }

    // A bug in what the runner does in the background is logged, not the end of the app (a run's own fails its chat).
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.e("Droid", "runner", e) })
    private val lock = Any()
    private val runs = HashMap<String, Run>()

    /** A process started before its first message, for the chat with this Claude session (null: a new chat) and model. */
    private class Warm(val engine: Engine, val session: String?, val model: String, val proc: Proc, val expiry: Job) {
        private val at = System.currentTimeMillis()
        /** Still up, and not about to give up waiting for its first message. */
        val usable get() = proc.alive && System.currentTimeMillis() - at < WARM_USABLE
    }
    private var warm: Warm? = null
    /** Counts processes started for runs, and [dropWarm]s. A warm process that finished starting after a run began may
     *  have read an older transcript, and one still starting when it was dropped isn't wanted, so either is discarded. */
    private var starts = 0

    /**
     * Starts the process for the next message to [convId] (a new chat if null) ahead of time, saving its ~2 s
     * startup. Unused, it is dropped after [WARM_FOR] or by [dropWarm]. Skipped while the chat has a run.
     */
    fun prewarm(convId: String?) {
        val conv = convId?.let { store.get(it) }
        val session = convId?.let { conv?.sessionId ?: return }  // no session yet: its first run is still starting
        val e = conv?.engine ?: engine()
        val m = model(e)
        val gen = synchronized(lock) {
            if (convId != null && runs[convId] != null) return
            if (warm?.let { it.engine == e && it.session == session && it.model == m && it.usable } == true) return
            starts
        }
        scope.launch {
            val proc = try { backend.start(session, m, e) } catch (_: Exception) { return@launch }
            val expiry = scope.launch { delay(WARM_FOR); dropWarm(proc) }
            val old = synchronized(lock) {
                if (starts != gen) null.also { expiry.cancel(); discard(proc) }  // a run started, or it was dropped, meanwhile
                else warm.also { warm = Warm(e, session, m, proc, expiry) }
            }
            old?.let { it.expiry.cancel(); discard(it.proc) }
        }
    }

    /** Drops the warm process; with [only], just if it is that one. The returned job ends when the process has exited. */
    fun dropWarm(only: Proc? = null): Job? {
        val w = synchronized(lock) {
            if (only == null) starts++  // and one still starting
            warm?.takeIf { only == null || it.proc === only }?.also { warm = null }
        } ?: return null
        w.expiry.cancel()
        return discard(w.proc)
    }

    /** The warm process for [session], if it is still [Warm.usable]. One can exit on its own: phone-agent gives up
     *  after FIRST_WAIT without a message (e.g. while Android had this app frozen, so [WARM_FOR] never fired). */
    private fun takeWarm(engine: Engine, session: String?, model: String): Proc? = synchronized(lock) {
        val w = warm?.takeIf { it.engine == engine && it.session == session && it.model == model } ?: return null
        warm = null
        w.expiry.cancel()
        if (w.usable) w.proc else { discard(w.proc); null }
    }

    /** With stdin closed before any message the agent exits by itself, removing its display. */
    private fun discard(proc: Proc) = scope.launch {
        proc.closeStdin()
        try { proc.readLines {} } catch (_: IOException) {}
        proc.waitFor()
    }

    /**
     * Sends [text] and [files] to a chat (a new chat if [convId] is null), starting or feeding its process; [data]:
     * what a page sent with it (droid.send); [wake]: the agent's own wake-up (`droid later`), not the owner's message;
     * [via]: how the owner sent it, told to the agent with it (see [agentText]).
     * Returns the chat id, or null for a chat that was deleted (its page or notification can still send).
     */
    fun send(convId: String?, text: String, files: List<Attachment> = emptyList(), data: String? = null, wake: Boolean = false,
             via: String? = null): String? {
        val id = if (convId == null) store.create(text.ifBlank { files.firstOrNull()?.name.orEmpty() }, engine()).id
            else store.get(convId)?.id ?: return null
        if (!wake && data == null && files.isEmpty() && store.get(id)?.let { repeats(it, text) } == true) {
            Log.i("Droid", "dropped a repeat of chat=$id's request")
            return id
        }
        ownNote -= id  // a new turn: its answer gets its own notification again, unless the agent says otherwise
        // The engine's own command ("/compact") goes as it is: a note after it would be its arguments.
        val command = !wake && data == null && files.isEmpty() && isCommand(text, commands(store.get(id)?.engine ?: engine()))
        val line = if (command) text.trim()
            else pageDone(id) + if (wake) "[You woke yourself up, as you asked with droid later: $text]" else agentText(text, files, data, via)
        var start: Run? = null
        val fresh = synchronized(lock) {
            // Under the lock, so a run of this chat that just ended can't mark it stopped after this.
            store.update(id) { it.add(if (wake) Kind.WAKE else Kind.USER, text, files = files, data = data).copy(running = true) }
            val r = runs[id]
            when {
                r == null -> {
                    start = Run().also { runs[id] = it }
                    val info = RunInfo()
                    screens.update { it + (id to info) }
                    running.update { it + (id to info) }
                    true
                }
                // Under the lock that closes stdin: a message is either written or queued, in order.
                r.stdinOpen -> {
                    r.proc?.write(userLine(if (r.touched && !command) TOOK_OVER + line else line))
                    if (!command) r.touched = false
                    r.gotResult = false; r.idle = false  // after its answer: a new turn in the same process
                    busy(id, r)
                }
                else -> { r.queue.add(line); busy(id, r) }
            }
        }
        // a new request: the agent reads it first (a message mid-turn leaves it at what it was doing)
        if (fresh) doing.update { it + (id to Doing(Work.THINK)) }
        start?.let { r -> scope.launch(failed(id, r)) { loop(id, r, listOf(line)) } }
        return id
    }

    /**
     * Sends the chat's last request again (after it failed or was stopped), in place of that turn. Returns the index that
     * turn starts at, or null if there is none.
     */
    fun retry(id: String): Int? {
        if (id in running.value) return null
        val messages = store.get(id)?.messages ?: return null
        val i = messages.indexOfLast { it.kind.opensTurn }.takeIf { it >= 0 } ?: return null
        store.update(id) { it.copy(messages = it.messages.take(i)) }
        send(id, messages[i].text, messages[i].files, messages[i].data, wake = messages[i].kind == Kind.WAKE)
        return i
    }

    /**
     * Kills the chat's run. A run still setting up has no pid yet; it is killed as soon as it reports one. A run that
     * answered has nothing to stop: its screen is closed instead (the agent exits by itself), and a message waiting for
     * its next process is dropped.
     */
    fun stop(id: String) {
        val proc: Proc?
        val pid: Int?
        synchronized(lock) {
            val r = runs[id] ?: return
            if (r.gotResult) {
                r.closeOnAnswer = !r.idle  // its answer is landing: the screen isn't kept for a reply (see Ev.Result)
                release(id, r)?.let { letExit(r, it) }
                if (r.queue.isNotEmpty()) {
                    r.queue.clear()
                    // Said first: whoever sees the chat stop running reads why.
                    store.update(id) { it.add(Kind.STATUS, STATUS_STOPPED).copy(running = false) }
                    running.update { it - id }; doing.update { it - id }; closing(id)
                }
                return
            }
            // Said now, not once its process has exited: a message sent while it ends goes after this, and its turn
            // isn't the stopped one.
            // (stopped again with a message queued since: that turn is stopped too, and says so)
            if (!r.stopped || r.queue.isNotEmpty()) store.update(id) { it.add(Kind.STATUS, STATUS_STOPPED) }
            r.stopped = true; r.stdinOpen = false; r.queue.clear()
            proc = r.proc; pid = r.pid
        }
        Log.i("Droid", "stop chat=$id pid=$pid")
        if (proc != null && pid != null) scope.launch { proc.kill(pid) }
    }

    /** Closes every screen held by a run that answered; their agents exit, and they leave [screens]. */
    fun closeScreens() = synchronized(lock) { runs.forEach { (id, r) -> release(id, r)?.let { letExit(r, it) } } }

    /** Watch was opened ([on]) or closed on a chat. A screen held after answering stays while watched, then [holdFor]. */
    fun watching(id: String, on: Boolean) {
        synchronized(lock) {
            val r = runs[id] ?: return
            r.watched = on
            if (!on && r.handsOn) {
                r.handsOn = false
                if (!r.gotResult && r.stdinOpen) r.proc?.write(userLine(HANDS_OFF))
            }
            if (r.idle && r.stdinOpen) hold(id, r)
        }
    }

    /** The user used the chat's hidden screen (Watch's take over); the agent is told so with the next message. */
    /** What a process's first message ends with: where chat [id]'s app lives (see [appDir]). */
    private fun appNote(id: String) = backend.apps?.let { "\n\n[This chat's app is in ${appDir(it, id)}/]" }.orEmpty() + comingNote(id)

    /** What's set for later in chat [id] (see [Later.pending]), for the agent with a run's first message; empty for nothing. */
    private fun comingNote(id: String): String {
        val l = Later.pending.value.filter { it.conv == id }
        if (l.isEmpty()) return ""
        return l.joinToString("; ", "\n\n[Set for later in this chat: ", "]") {
            (if (it.note) "a notification " else "a wake-up ") + agentTime(it.at) + ", \u201c" + it.text.take(160) + "\u201d (id ${it.id.take(8)})"
        }
    }

    /** What the owner's taps on chat [id]'s pages did at once since its agent last heard (see [PageActions.did]). */
    private val pageDid = HashMap<String, MutableList<String>>()

    /** The owner's tap on [label] in chat [id]'s page did [what] at once: the agent hears it with their next message. */
    fun pageDid(id: String, label: String, what: String) = synchronized(lock) {
        val l = pageDid.getOrPut(id) { mutableListOf() }
        if (l.size < 12) l += (if (label.isNotBlank()) "\u201c${label.take(60)}\u201d " else "a tap ") + what
    }

    /** What the agent hears first of the taps on its page that acted at once, and forgets them; empty for none. */
    private fun pageDone(id: String): String = synchronized(lock) {
        val l = pageDid.remove(id) ?: return told(id)
        "[Since your last turn, on your page: " + l.joinToString("; ") + ".]\n\n" + told(id)
    }

    /**
     * Writes every chat as text for the agent ([Backend.chats], newest first): a few seconds after an answer, so a
     * burst of them writes once; at once with [now] (as the app starts).
     */
    fun keepChats(now: Boolean = false) {
        chatsJob?.cancel()
        chatsJob = scope.launch {
            if (!now) delay(5_000)
            val text = store.convs.value.sortedByDescending { it.updatedAt }.joinToString("\n\n---\n\n") { c ->
                "## " + c.title + " (" + java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(c.createdAt)) + ")\n\n" +
                    transcriptText(c).substringAfter("\n\n", "")
            }
            kotlinx.coroutines.withContext(Dispatchers.IO) { backend.chats(text) }
        }
    }
    @Volatile private var chatsJob: kotlinx.coroutines.Job? = null

    /** What the owner did outside the chat that its agent should know with their next message (see [tell]). */
    private val toTell = HashMap<String, MutableList<String>>()

    /** The agent of chat [id] hears [what] (one sentence, the owner's doing) with their next message. */
    fun tell(id: String, what: String) = synchronized(lock) {
        val l = toTell.getOrPut(id) { mutableListOf() }
        if (l.size < 12) l += what
    }

    private fun told(id: String): String = synchronized(lock) {
        toTell.remove(id)?.joinToString(" ", "[", "]\n\n").orEmpty()
    }

    fun touched(id: String) {
        synchronized(lock) {
            val r = runs[id] ?: return
            r.touched = true
            // at work: it hears at once, so it stops using the screen in the owner's hands (told again once they let go)
            if (!r.gotResult && r.stdinOpen && !r.handsOn) { r.handsOn = true; r.proc?.write(userLine(HANDS_ON)) }
        }
    }

    /** Deletes the chat, its attachments and its Claude Code transcript (once its run has exited, if it is running). */
    fun delete(id: String) {
        val conv = store.get(id)
        val session = conv?.sessionId
        val active = synchronized(lock) { runs[id]?.also { it.deleted = true } != null }
        stop(id)
        store.delete(id)
        if (!active && session != null) scope.launch { backend.forget(session, conv.engine) }
        val files = conv?.messages?.flatMap { it.files }.orEmpty()
        if (files.isNotEmpty()) scope.launch {
            // Attachments read by a run that is still stopping are only deleted after it has exited, with the transcript.
            if (active) delay(10_000)
            files.forEach { f -> java.io.File(f.path).let { it.delete(); it.parentFile?.delete() } }
        }
    }

    /**
     * How Dash looks ([feel]: a feeling's name, or a face as JSON) and what he says, as the agent or its page set it:
     * the chat's state from now on (needs_you: the owner's turn). The same again changes nothing.
     */
    fun dash(id: String, feel: String, words: String) {
        val f: Any = feel.trim().let { t -> if (t.startsWith("{")) try { JSONObject(t) } catch (_: JSONException) { t } else t }
        val text = JSONObject().put("feel", f).put("words", words.trim()).toString()
        if (moodOf(text) == null) return
        store.update(id) { c -> if (lastTurn(c.messages).lastOrNull { it.kind == Kind.DASH }?.text == text) c else c.add(Kind.DASH, text) }
    }

    /** The owner answered page [pageId], which the agent's command waits on (`droid show --wait`): it gets [text] and [data]. */
    fun answerPage(id: String, pageId: String, text: String, data: String?) {
        val reply = pageReply(text, data)
        store.update(id) { c ->
            c.copy(messages = c.messages.map { m -> if (m.kind != Kind.PAGE) m else PageInfo.of(m).let { p -> if (p.id == pageId && !p.past) m.copy(data = p.copy(reply = text).json()) else m } })
        }
        scope.launch { try { backend.reply(pageId, reply.toString()) } catch (e: IOException) { Log.w("Droid", "page reply: ${e.message}") } }
    }

    /** Whether chat [id]'s agent is working on a request now (not just holding its screen). */
    fun working(id: String) = id in running.value

    /** What the agent told the app with the `droid` command. */
    private fun droid(id: String, ev: Ev.Droid) {
        val o = ev.o
        when (ev.op) {
            "dash" -> dash(id, o.opt("feel")?.toString().orEmpty(), o.optString("words"))
            // On the run's own thread, so pages shown under one id land in the order shown (and never write one file at once).
            "show" -> showPage(id, o)
            "look" -> lookPage(id, o)
            "look_done" -> o.optString("id").takeIf { PAGE_ID.matches(it) }?.let { looks.tryEmit(Look(id, it, -1, null)) }
            "later" -> o.optLong("at").takeIf { it > 0 }?.let { wakes.tryEmit(Wake(id, it, o.optString("text"))) }
            "later_cancel" -> o.optString("id").takeIf { it.isNotEmpty() }?.let { unwakes.tryEmit(id to it) }
            "say" -> o.optString("text").takeIf { it.isNotBlank() }?.let { says.tryEmit(id to it) }
            "notify" -> {
                val note = o.optString("id")
                if (note == Notify.CHAT) ownNote += id
                // A wait ends with its answer, --cancel or the command giving up: not with an update (progress) under its id.
                if (o.optBoolean("wait")) noteWaits += "$id/$note" else if (o.optBoolean("cancel")) noteWaits -= "$id/$note"
                // the chat keeps a line of what was posted (one swiped away was gone without a trace); not an update
                // of one already there (progress), nor a take-away
                val title = o.optString("title").trim()
                if (title.isNotEmpty() && !o.optBoolean("cancel") && !o.has("progress") && !o.has("at"))
                    store.update(id) { it.add(Kind.STEP, str(R.string.chat_step_notified, title.take(80))) }
                notes.tryEmit(id to o)
            }
            // its command waits on a page or notification (n-ID) again (`droid wait`), or gave up waiting
            "wait", "gave_up" -> waiting(id, o.optString("id"), ev.op == "wait")
            else -> Log.w("Droid", "droid ${ev.op}: not known")
        }
    }

    /** The agent's command waits on [reply] (a page's id, or n- and a notification's), or no longer: an answer there is a message then. */
    private fun waiting(id: String, reply: String, on: Boolean) {
        if (reply.startsWith("n-")) reply.removePrefix("n-").let { if (on) noteWaits += "$id/$it" else noteWaits -= "$id/$it" }
        store.update(id) { it.waitingOn(reply, on) }
    }

    /**
     * A page the agent showed: read from its Linux into the chat (a PAGE message). One shown again under its id
     * replaces it in place, so the agent can keep a page up to date. A waiting command hears at once if it can't be read.
     */
    private fun showPage(id: String, o: JSONObject) {
        val pid = o.optString("id").takeIf { PAGE_ID.matches(it) } ?: UUID.randomUUID().toString().take(8)
        val wait = o.optBoolean("wait")
        val f = File(shown(id), "page-$pid.html")
        val html = try { if (backend.fetch(o.optString("path"), f)) f.readText().also { f.delete() } else null } catch (e: IOException) { null }
        if (html == null) {
            if (wait) try { backend.reply(pid, JSONObject().put("error", "Droid couldn't read ${o.optString("path")}").toString()) } catch (_: IOException) {}
            return
        }
        val path = o.optString("path")
        val base = appBase(backend.apps, path)
        putPage(id, PageInfo(pid, wait, o.optString("where", "chat").ifEmpty { "chat" }, pageTitle(html), base = base.orEmpty(),
            path = if (base != null) path else ""), html)
        pages.tryEmit(id to pid)
    }

    private fun lookPage(id: String, o: JSONObject) {
        val lid = o.optString("id").takeIf { PAGE_ID.matches(it) } ?: return
        val f = File(shown(id), "$lid.html")
        val html = try { if (backend.fetch(o.optString("path"), f)) f.readText().also { f.delete() } else null } catch (e: IOException) { null }
        if (html == null) {
            try { backend.reply(lid, JSONObject().put("error", "Droid couldn't read ${o.optString("path")}").toString()) } catch (_: IOException) {}
            return
        }
        looks.tryEmit(Look(id, lid, o.optInt("display", -1), html, appBase(backend.apps, o.optString("path"))))
    }

    /** Page [info] with [html] in chat [id]: a new PAGE message, or the one with its id shown again (see [withPage]). */
    fun putPage(id: String, info: PageInfo, html: String) = store.update(id) { it.withPage(info, html) }

    /**
     * Marks the chat as working on a request, if it wasn't: a message came after its answer, or its agent went on after
     * it (a message sent mid-turn started another turn). Returns whether it wasn't. Under [lock].
     */
    private fun busy(id: String, r: Run): Boolean {
        r.closer?.cancel(); r.closer = null; r.closesAt = null; r.closeOnAnswer = false
        if (r.heldScreen) tellHeld(r, false)
        if (id in running.value) return false
        // on its process's screen while that is up (a message queued for the next process shows it until that one starts)
        val info = RunInfo(r.pid, r.port, r.token)
        screens.update { it + (id to info) }
        running.update { it + (id to info) }
        return true
    }

    /** Work after an answer: a message sent mid-turn started another turn. Returns whether the chat works again for it. */
    private fun wentOn(id: String, run: Run): Boolean = synchronized(lock) {
        if (!run.gotResult) return false
        run.gotResult = false; run.idle = false
        busy(id, run)
    }

    /** (Re)starts the countdown that closes a screen held after answering; none while watched. Under [lock]. */
    private fun hold(id: String, r: Run) {
        r.closer?.cancel()
        r.closer = if (r.watched) null else scope.launch {
            delay(holdFor)
            synchronized(lock) { r.closer = null; release(id, r) }?.let { letExit(r, it) }
        }
        val closesAt = if (r.watched) null else System.currentTimeMillis() + holdFor
        r.closesAt = closesAt
        r.proc?.lease(leaseUntil(r) / 1000)  // now: if Android freezes the app after this, the run still ends on time
        if (!r.heldScreen) tellHeld(r, true)
        screens.update { m -> m[id]?.let { m + (id to it.copy(closesAt = closesAt)) } ?: m }
    }

    /** One at a time, so a screen hears held and working in the order they happened. */
    private val heldSignals = Dispatchers.IO.limitedParallelism(1)

    /**
     * Tells [r]'s hidden screen whether it's held after answering ([held]) or working again: held, it sleeps while no
     * one views it, so the phone can (a hidden display awake keeps it from suspending). Under [lock].
     */
    private fun tellHeld(r: Run, held: Boolean) {
        r.heldScreen = held
        val port = r.port ?: return; val token = r.token ?: return
        scope.launch(heldSignals) { holdScreen(port, token, held) }
    }

    /** Until when [r]'s process is wanted: a held screen until it closes (and a little), else another while. Under [lock]. */
    private fun leaseUntil(r: Run): Long = r.closesAt?.let { it + LEASE_SLACK } ?: (System.currentTimeMillis() + LEASE_FOR)

    /**
     * Leases [proc], [run]'s process in chat [id], for as long as the run wants it: renewed every [LEASE_EVERY] while
     * it's this chat's run, this is its process and its stdin is open. If the app can't renew it (frozen, killed) or
     * forgot the run, the lease runs out and the run ends by itself. Under [lock].
     */
    private fun lease(id: String, run: Run, proc: Proc) {
        run.leaser?.cancel()
        run.leaser = scope.launch {
            while (true) {
                val until = synchronized(lock) { if (runs[id] === run && run.proc === proc && run.stdinOpen) leaseUntil(run) else null } ?: break
                proc.lease(until / 1000)
                delay(LEASE_EVERY)
            }
        }
    }

    /** Ends the wait of a run that answered: returns its process, whose stdin the caller closes. Under [lock]. */
    private fun release(id: String, r: Run): Proc? {
        if (!r.idle || !r.stdinOpen) return null
        r.stdinOpen = false
        r.closer?.cancel(); r.closer = null
        closing(id)
        return r.proc
    }

    /** The chat's agent exits after its answer: it stays in [screens] until it has, without its screen, which goes. Under [lock]. */
    private fun closing(id: String) = screens.update { m -> m[id]?.let { m + (id to it.copy(port = null, token = null, closesAt = null)) } ?: m }

    /**
     * Closes the stdin of [proc], [run]'s process after its answer, so its agent exits; one still up [exitWithin] later,
     * and not working again (it may go on to a message sent mid-turn), is killed, so a cleanup that hangs can't keep its
     * screen up.
     */
    private fun letExit(run: Run, proc: Proc) {
        proc.closeStdin()
        val timer = scope.launch {
            delay(exitWithin)
            synchronized(lock) { run.pid?.takeIf { run.proc === proc && run.gotResult } }?.let { proc.kill(it) }
        }
        synchronized(lock) { run.exitTimer?.cancel(); run.exitTimer = timer }
    }

    /** Nothing waits on the owner in chat [id] any more (its process is gone): what they answer now is a message. */
    private fun endWaits(id: String) = noteWaits.removeIf { it.startsWith("$id/") }

    /**
     * A bug in handling chat [id]'s run must not take the app down: the chat says the run failed, and its process is
     * ended (it may hold a hidden screen).
     */
    private fun failed(id: String, run: Run) = CoroutineExceptionHandler { _, e ->
        Log.e("Droid", "run of $id", e)
        var forget: String? = null
        val (proc, pid) = synchronized(lock) {
            if (runs[id] !== run) return@CoroutineExceptionHandler  // it had ended
            // Said first: whoever sees the chat stop running reads why.
            endWaits(id)
            store.update(id) { it.add(Kind.STATUS, (if (e is HelperException) HELPER else FAILED) + (e.message ?: e)).copy(running = false).waitingOn(null, false) }
            runs.remove(id); running.update { it - id }; screens.update { it - id }; doing.update { it - id }
            run.closer?.cancel(); run.exitTimer?.cancel(); run.leaser?.cancel(); run.stdinOpen = false
            if (run.deleted) forget = run.session
            run.proc to run.pid
        }
        proc?.closeStdin()
        scope.launch {
            if (proc != null && pid != null) proc.kill(pid)
            // deleted while running: its session goes too, once its process has (as at the end of [loop])
            forget?.let { s -> proc?.waitFor(); backend.forget(s, run.engine) }
        }
    }

    private fun loop(id: String, run: Run, first: List<String>) {
        var batch: List<String>? = first
        while (batch != null) {
            val conv = store.get(id)
            val session = conv?.sessionId
            val e = conv?.engine ?: Engine.CLAUDE
            val m = model(e)
            // Known before the start, so a chat deleted meanwhile forgets its session even if the start fails.
            synchronized(lock) { if (conv != null) { run.engine = e; run.session = session } }
            val proc = try { takeWarm(e, session, m) ?: backend.start(session, m, e) } catch (e: Exception) {
                store.update(id) { it.add(Kind.STATUS, (if (e is HelperException) HELPER else FAILED) + e.message) }
                synchronized(lock) { run.queue.clear() }
                batch = next(id, run); continue
            }
            synchronized(lock) {
                starts++
                run.proc = proc; run.gotResult = false
                run.idle = false; run.touched = false  // a new process has a new screen
                // The request, then what was sent while it started, in order. A stopped run gets nothing (it is killed
                // once it reports its pid); what was sent after the Stop waits for the next.
                run.stdinOpen = !run.stopped
                // its first message says where the chat's app lives (a process may have started before the chat was known)
                if (run.stdinOpen) {
                    (batch + run.queue).forEachIndexed { i, l -> proc.write(userLine(if (i == 0) l + appNote(id) else l)) }
                    run.queue.clear()
                    lease(id, run, proc)
                }
            }
            try { proc.readLines { handle(id, run, proc, it) } } catch (_: IOException) {}
            val exit = proc.waitFor()
            val (gotResult, stopped) = synchronized(lock) {
                // Gone: a Stop from now on must not kill its pid, which may be another process's by then.
                run.proc = null; run.pid = null; run.port = null; run.token = null
                run.stdinOpen = false; run.idle = false; run.closer?.cancel(); run.closer = null; run.closesAt = null
                run.leaser?.cancel(); run.leaser = null
                run.exitTimer?.cancel(); run.exitTimer = null
                endWaits(id)  // what it waited on (a next process hasn't started)
                run.gotResult to run.stopped
            }
            store.update(id) { c ->
                when {
                    gotResult || stopped -> c  // its answer, or "Stopped" (see stop), is in already
                    // Clean exit without a result: the last narration is the answer. Anything else is a failure.
                    exit == 0 -> c.apply(Ev.Result(false, ""))
                    else -> c.add(Kind.STATUS, if (proc.error.isEmpty()) STATUS_FAILED else FAILED + proc.error)
                }.waitingOn(null, false)
            }
            batch = next(id, run)
        }
        // Unless it was sent a message meanwhile, which started another run.
        synchronized(lock) { if (runs[id] == null) store.update(id) { it.copy(running = false) } }
        if (synchronized(lock) { run.deleted }) run.session?.let { s -> backend.forget(s, run.engine) }  // deleted while running
    }

    /** The agent's path -> its copy, for each picture or file [text] shows that could be copied. */
    private fun fetchShown(id: String, text: String): Map<String, String> {
        val now = System.currentTimeMillis()
        return acts(text).filterIsInstance<Act.Show>().map { it.path }.distinct().withIndex().mapNotNull { (i, path) ->
            val to = File(shown(id), "$now$i-${File(path).name}")
            try { if (backend.fetch(path, to)) path to to.path else null } catch (e: IOException) { Log.w("Droid", "show $path: $e"); null }
        }.toMap()
    }

    private fun Conv.withCopies(copies: Map<String, String>): Conv {
        val i = messages.indexOfLast { it.kind == Kind.AGENT }
        if (copies.isEmpty() || i < 0) return this
        return copy(messages = messages.toMutableList().also { it[i] = it[i].copy(text = localize(it[i].text, copies)) })
    }

    /** Queued messages for a new process, or null (and the run is removed) if there are none. */
    private fun next(id: String, run: Run): List<String>? = synchronized(lock) {
        if (run.queue.isEmpty()) {
            runs.remove(id); running.update { it - id }; screens.update { it - id }; doing.update { it - id }; null
        } else run.queue.toList().also {
            run.queue.clear(); run.stopped = false
            // a request from now, on the screen its process will report
            val info = RunInfo()
            screens.update { m -> m + (id to info) }; running.update { m -> m + (id to info) }
            doing.update { m -> m + (id to Doing(Work.THINK)) }
        }
    }

    private fun handle(id: String, run: Run, proc: Proc, line: String) {
        for (ev in parseLine(line)) {
            var woke = false
            var applied = false  // the answer is in the transcript already
            when (ev) {
                is Ev.Agent -> {
                    val pid = ev.pid.takeIf { it > 0 }
                    val stopped = synchronized(lock) {
                        run.pid = pid; run.port = ev.port.takeIf { it > 0 }; run.token = ev.token
                        val reported = { r: RunInfo -> r.copy(pid = pid, port = run.port, token = run.token) }
                        screens.update { m -> m[id]?.let { m + (id to reported(it)) } ?: m }
                        running.update { m -> m[id]?.let { m + (id to reported(it)) } ?: m }
                        run.stopped
                    }
                    if (stopped && pid != null) scope.launch { proc.kill(pid) }  // Stop was pressed while it was starting
                    continue
                }
                is Ev.Tap -> { taps.tryEmit(Triple(id, ev.x, ev.y)); continue }
                is Ev.Commands -> { keepCommands(store.get(id)?.engine ?: engine(), ev.names); continue }
                is Ev.Compacted -> {}
                is Ev.Droid -> {
                    // its lease ran out on the phone (see Proc.lease): what's sent from now on goes to a new process
                    if (ev.op == "closed") synchronized(lock) { if (run.proc === proc) run.stdinOpen = false } else droid(id, ev)
                    continue
                }
                is Ev.Step -> {
                    woke = wentOn(id, run)
                    doing.update { m -> m + (id to Doing(ev.work, (m[id]?.n ?: 0) + 1)) }
                }
                is Ev.Text -> {
                    woke = wentOn(id, run)
                    doing.update { m -> m + (id to Doing(m[id]?.work ?: Work.THINK, (m[id]?.n ?: 0) + 1, said = true)) }
                }
                is Ev.Session -> { synchronized(lock) { run.session = ev.id }; woke = wentOn(id, run) }
                is Ev.Result -> {
                    // An answer keeps the process and its screen for the next message, if an app is there to continue
                    // in; an answer without one, or an error, ends the run.
                    // The answer shows at once: asking the helper takes a moment, and meanwhile its text would read as
                    // the turn's latest step. (One that shows files waits for their copies, so it never points at the
                    // agent's paths.) Applied now, it isn't again below: a message sent meanwhile has started a new
                    // turn, which would get it as its answer too.
                    applied = !ev.isError && ev.text.isNotBlank() && acts(ev.text).none { it is Act.Show }
                    if (applied) store.update(id) { it.apply(ev) }
                    // Answered, before asking the helper (a moment): a Stop from now closes the screen, rather than
                    // mark the turn that answered as stopped (whose Try again could do it twice).
                    synchronized(lock) { run.gotResult = true }
                    val keep = holdFor > 0 && !ev.isError && screens.value[id]?.let { r ->
                        val port = r.port; val token = r.token
                        port != null && token != null && inUse(port, token)
                    } == true
                    // the app he worked in, left in front at the answer: the chat's icon in the list
                    if (!ev.isError) screens.value[id]?.let { r -> val port = r.port; val token = r.token
                        if (port != null && token != null) inFront(port, token)?.let { pkg -> store.update(id) { it.copy(app = pkg) } } }
                    val held = synchronized(lock) {
                        // a message that came meanwhile started a new turn in this process: it stays up for that
                        if (!run.gotResult) true
                        else (keep && run.stdinOpen && !run.closeOnAnswer).also { if (it) run.idle = true else run.stdinOpen = false }
                    }
                    if (!held) letExit(run, proc)
                    doing.update { it - id }
                    if (!ev.isError && ev.text.isNotBlank()) results.tryEmit(id to ev.text)
                    keepChats()
                }
            }
            val answered = ev is Ev.Result
            // What an answer shows is copied out of Droid's Linux now, while it's there, and the answer points at the copies.
            val copies = if (ev is Ev.Result && !ev.isError) fetchShown(id, ev.text) else emptyMap()
            store.update(id) { c ->
                (if (applied) c else c.apply(ev).withCopies(copies)).let { if (answered) it.copy(running = false) else if (woke) it.copy(running = true) else it }
            }
            if (answered) store.saveNow()
            // Only with the answer in the transcript does the chat stop counting as running (its notification reads it),
            // unless a message came meanwhile: to this process (a new turn), or queued for the next one.
            if (answered) {
                val woken = synchronized(lock) {
                    val done = run.gotResult && run.queue.isEmpty()
                    if (done) {
                        // The countdown first: whoever sees the chat stop running sees when its screen closes.
                        if (run.idle && run.stdinOpen) hold(id, run) else closing(id)
                        running.update { it - id }
                    }
                    !done
                }
                if (woken) store.update(id) { it.copy(running = true) }
            }
        }
    }
}
