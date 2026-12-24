package com.adetkov.droid

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar
import java.util.Locale

class ComingUpTest {
    init { English.use() }

    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int) =
        Calendar.getInstance().apply { clear(); set(y, mo - 1, d, h, mi) }.timeInMillis

    @Test fun whenReadsAsAPersonSaysIt() {
        val was = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val now = at(2026, 11, 29, 13, 5)  // a Sunday
            assertEquals("today 5:30 PM", whenText(at(2026, 11, 29, 17, 30), false, now))
            assertEquals("tomorrow 9:00 AM", whenText(at(2026, 11, 30, 9, 0), false, now))
            assertEquals("Fri 10:00 AM", whenText(at(2026, 12, 4, 10, 0), false, now))
            assertEquals("Dec 20, 10:00 AM", whenText(at(2026, 12, 20, 10, 0), false, now))
            assertEquals("Jan 2, 2027, 8:15 AM", whenText(at(2027, 1, 2, 8, 15), false, now))
            assertEquals("tomorrow 0:30", whenText(at(2026, 11, 30, 0, 30), true, now))
            assertEquals("tomorrow 12:30 AM", whenText(at(2026, 11, 30, 0, 30), false, at(2026, 11, 29, 23, 50)))
            assertEquals("I'll check back Mon 9:00 AM", comingText(Later.Pending("i", "c", at(2026, 11, 30, 9, 0), "x", note = false), false, at(2026, 11, 28, 9, 0)))
            assertEquals("A reminder today 5:30 PM", comingText(Later.Pending("i", "c", at(2026, 11, 29, 17, 30), "x", note = true), false, now))
        } finally { Locale.setDefault(was) }
    }
}
