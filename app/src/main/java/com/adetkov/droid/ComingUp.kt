package com.adetkov.droid

import androidx.compose.foundation.clickable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.text.format.DateFormat
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/*
 * What Dash set for later, where the owner can see it: a wake-up (`droid later`: he comes back to the chat by himself)
 * or a notification (`droid notify --at`). A chat shows its next one under Dash's words; home lists them all under
 * Coming up; either opens them, each with Cancel.
 */

/** When [at] is, the way a person says it, in Droid's language: "today 5:30 PM", "tomorrow 9:00", "Mon 9:00", "Dec 20, 10:00". */
fun whenText(at: Long, is24: Boolean, now: Long = System.currentTimeMillis()): String {
    val time = clock(at, is24)
    return when (-daysAgo(at, now)) {
        0 -> str(R.string.chat_later_today, time)
        1 -> str(R.string.chat_later_tomorrow, time)
        in 2..6 -> str(R.string.chat_later_weekday, dateText(at, "EEE", "EEE"), time)
        else -> str(R.string.chat_later_date,
            if (year(at) == year(now)) dateText(at, "MMMd", "MMM d") else dateText(at, "yMMMd", "MMM d, yyyy"), time)
    }
}

private fun year(t: Long) = java.time.Instant.ofEpochMilli(t).atZone(java.time.ZoneId.systemDefault()).year

/** What one thing set for later is, in a few words: "I'll check back Mon 9:00 AM", "A reminder today 5:30 PM". */
fun comingText(p: Later.Pending, is24: Boolean, now: Long = System.currentTimeMillis()): String =
    str(if (p.note) R.string.chat_coming_reminder else R.string.chat_coming_check_back, whenText(p.at, is24, now))

/** [at]'s time of day as the phone shows it, "5:30 PM" or "17:30". */
fun clock(at: Long, is24: Boolean) = if (is24) dateText(at, "Hmm", "H:mm") else dateText(at, "hmm", "h:mm a")

/** [at] by the date [skeleton], in Droid's language's own order ("20. Dez.", "12月20日"); [english] where Android has none (unit tests). */
fun dateText(at: Long, skeleton: String, english: String): String {
    val loc = Locale.getDefault()
    val pattern = patterns.getOrPut("$loc $skeleton") { DateFormat.getBestDateTimePattern(loc, skeleton) ?: english }
    return SimpleDateFormat(pattern, loc).format(at)
}
private val patterns = ConcurrentHashMap<String, String>()

/** A time for the agent, the same in any language: "Fri 2026-12-04 10:00". */
fun agentTime(at: Long): String = SimpleDateFormat("EEE yyyy-MM-dd HH:mm", Locale.US).format(at)

/** Under Dash's words in a chat: its next thing set for later (and how many more), which opens them all. */
@Composable
fun ComingUpLine(items: List<Later.Pending>, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val first = items.firstOrNull() ?: return
    val is24 = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    Row(modifier.clip(RoundedCornerShape(18.dp)).clickable(onClickLabel = stringResource(R.string.chat_coming_see), onClick = onClick)
        .padding(horizontal = 10.dp, vertical = 6.dp).testTag("coming_up"), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_s_alarm), null, Modifier.size(17.dp), tint = CallText)
        Spacer(Modifier.width(8.dp))
        Text(comingText(first, is24) +
            if (items.size > 1) "  ·  " + pluralStringResource(R.plurals.chat_coming_more, items.size - 1, items.size - 1) else "",
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold), color = CallText,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * Everything in [items], soonest first: when, and what Dash will do then (his note to himself, or the notification's
 * title), with the chat it's in ([chatName], on home), and Cancel. [onOpen]: go to that chat (null: already there).
 */
@Composable
fun ComingUpSheet(items: List<Later.Pending>, onCancel: (Later.Pending) -> Unit, onDismiss: () -> Unit,
                  chatName: ((String) -> String?)? = null, onOpen: ((String) -> Unit)? = null) {
    val is24 = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    ActionSheet(onDismiss, title = stringResource(R.string.chat_coming_up)) { close ->
        if (items.isEmpty()) Text(stringResource(R.string.chat_coming_nothing), Modifier.padding(horizontal = 24.dp, vertical = 12.dp), color = P.muted)
        items.forEachIndexed { i, p ->
            Column(Modifier.padding(horizontal = 20.dp)) {
                // when first (it's short, so the Cancel beside it never cuts it), then what, and on home which chat
                KitRow(whenText(p.at, is24 = is24).replaceFirstChar { it.uppercase() }, Modifier.testTag("coming_item"),
                    sub = listOfNotNull(p.text.trim().let { t ->
                        if (t.isEmpty()) stringResource(if (p.note) R.string.chat_coming_kind_reminder else R.string.chat_coming_kind_check_back)
                        else stringResource(if (p.note) R.string.chat_coming_kind_reminder_text else R.string.chat_coming_kind_check_back_text, t) },
                        chatName?.invoke(p.conv)).joinToString(" · "),
                    lead = { IconTile(R.drawable.ic_s_alarm) }, line = i > 0,
                    onClick = onOpen?.let { go -> { close(); go(p.conv) } }) {
                    KitChip(stringResource(R.string.chat_coming_cancel), { onCancel(p) }, Modifier.padding(start = 8.dp), tag = "coming_cancel")
                }
            }
        }
    }
}

/**
 * Under Dash's words after an answer, while his screen stays open for the owner's reply (it keeps the phone from
 * sleeping): how much longer, and Close. Minutes, not a ticking clock: it's calm.
 */
@Composable
fun HeldLine(closesAt: Long, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val now by androidx.compose.runtime.produceState(System.currentTimeMillis(), closesAt) {
        while (true) { value = System.currentTimeMillis(); kotlinx.coroutines.delay(15_000) }
    }
    val min = ((closesAt - now + 59_999) / 60_000).coerceAtLeast(1)
    // (as the line above it: an icon, then its words, so the two read as one list)
    Row(modifier.padding(horizontal = 10.dp, vertical = 4.dp).testTag("held_line"), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_screen), null, Modifier.size(17.dp), tint = P.muted)
        Spacer(Modifier.width(8.dp))
        Text(pluralStringResource(R.plurals.chat_held_open, min.toInt(), min.toInt()), Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp), color = P.muted,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("  ·  ", style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp), color = P.faint)
        Text(stringResource(R.string.chat_close), Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClickLabel = stringResource(R.string.chat_held_close_label), onClick = onClose)
            .padding(horizontal = 4.dp, vertical = 2.dp).testTag("held_close"),
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold), color = CallText)
    }
}
