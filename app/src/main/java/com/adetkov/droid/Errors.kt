package com.adetkov.droid

import androidx.annotation.StringRes
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.util.Locale

/**
 * A failed turn's status put for the owner: what happened and what to do, whether Setup is where to do it, and whether
 * it was Droid's helper not running (without root), which once it runs again makes the turn worth trying again.
 */
data class Plain(val text: String, val setup: Boolean = false, val helper: Boolean = false)

/** Why Droid's helper couldn't start, in the owner's language ([AdbHelper] throws these; a chat keeps it as [HELPER]). */
class HelperException(@StringRes words: Int, vararg args: Any) : IOException(str(words, *args))

/** A failed turn's stored status starts with one of these, then what was said. */
internal const val FAILED = "Failed: "
internal const val ERROR = "Error: "
/** A turn that failed for a [HelperException]. */
internal const val HELPER = "Helper: "

/** What a stored status said, without its kind. */
internal fun statusWords(status: String) = status.removePrefix(ERROR).removePrefix(FAILED).removePrefix(HELPER)

private val SIGNED_OUT = Regex("""please run /login|invalid api key|oauth token (?:has expired|revoked)|login expired|session (?:has )?expired|failed to authenticate|not logged in""", RegexOption.IGNORE_CASE)
private val CLAUDE_LIMIT = Regex("""Claude AI usage limit reached\|(\d{9,})""")
/** The model's service too busy, or down a moment, or the phone offline: as Claude Code, Codex and OpenCode say them. */
private val BUSY = Regex("""overloaded|\b529\b""", RegexOption.IGNORE_CASE)
private val SERVER = Regex("""API Error: 5\d\d|internal server error|bad gateway|service unavailable|\b50[234]\b""", RegexOption.IGNORE_CASE)
private val RATE = Regex("""\b429\b|rate[ _]limit""", RegexOption.IGNORE_CASE)
private val OFFLINE = Regex("""EAI_AGAIN|ENOTFOUND|ECONNRESET|ECONNREFUSED|ETIMEDOUT|connection (?:lost|error|refused)|can't reach the api|fetch failed|socket hang up|network (?:error|is unreachable)""", RegexOption.IGNORE_CASE)

/**
 * The plain version of a turn's [status] ("Error: …" or "Failed: …", as its agent said it) on [engine], when the
 * agent's words are meant for somewhere else (a terminal's /login, a link to a plan) or are just a code; null when
 * they already say it. The chat shows this and keeps the agent's words a tap away.
 */
internal fun plainStatus(status: String, engine: Engine, zone: ZoneId = ZoneId.systemDefault(), now: Instant = Instant.now()): Plain? {
    val said = statusWords(status)
    val who = if (engine == Engine.CLAUDE) "Claude" else engine.label  // the service, which Claude Code only calls
    return when {
        // the app was closed while it worked (by Android, or an update): nothing went wrong with the task itself
        said == "Interrupted" -> Plain(str(R.string.setup_err_interrupted))
        // the agent ended without a word (no error said)
        said == STATUS_FAILED || said.isBlank() -> Plain(str(R.string.setup_err_failed_silently))
        "Free usage limit reached" in said -> Plain(str(R.string.setup_err_free_limit), setup = true)
        "Credit balance is too low" in said -> Plain(str(R.string.setup_err_no_credit), setup = true)
        engine == Engine.CLAUDE && SIGNED_OUT.containsMatchIn(said) -> Plain(str(R.string.setup_err_claude_signed_out), setup = true)
        // Without root: Droid's own words about Wireless debugging and its helper (AdbHelper) already say what to do,
        // and Setup is where it's done (chats from before HELPER: by their English words)
        status.startsWith(HELPER) || "Wireless debugging" in said || "Droid's helper" in said -> Plain(said, setup = true, helper = true)
        // phone-agent couldn't start the task's hidden display (vd-start.sh): Setup checks it again and shows why
        said.startsWith("The hidden display did not start") -> Plain(str(R.string.setup_err_display_wont_open), setup = true)
        CLAUDE_LIMIT.containsMatchIn(said) -> CLAUDE_LIMIT.find(said)!!.let { m ->
            // (a time it can't be: no time said)
            val at = m.groupValues[1].toLongOrNull()?.takeIf { it in 0..253_402_300_799L }
            val t = at?.let { Instant.ofEpochSecond(it).atZone(zone) }
            val time = t?.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))
            when {
                t == null -> Plain(str(R.string.setup_err_claude_limit))
                t.toLocalDate() == now.atZone(zone).toLocalDate() -> Plain(str(R.string.setup_err_claude_limit_today, time!!))
                else -> Plain(str(R.string.setup_err_claude_limit_day, t.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault()), time!!))
            }
        }
        // the service, not the task: never its raw JSON on the owner's screen
        BUSY.containsMatchIn(said) -> Plain(str(R.string.setup_err_busy, who))
        OFFLINE.containsMatchIn(said) -> Plain(str(R.string.setup_err_offline))
        RATE.containsMatchIn(said) -> Plain(str(R.string.setup_err_too_many_requests, who))
        SERVER.containsMatchIn(said) -> Plain(str(R.string.setup_err_server, who))
        // anything else that's code rather than words (a JSON error): said plainly
        said.startsWith("API Error") || '{' in said -> Plain(str(R.string.setup_err_their_side, who))
        else -> null
    }
}
