package com.adetkov.droid

import android.content.Context
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes

/**
 * Droid's words from its string resources (res/values*), in the language the owner picked for Droid ([Language]) or
 * else the phone's, for code with no Context at hand: state, errors. Composables use stringResource, and code that has a
 * Context its getString.
 */
object Strings {
    /** Set first thing in [DroidApp.onCreate]. */
    lateinit var app: Context

    /** How [str] and [plural] look words up: in [app]'s resources; unit tests, which have none, read res/values' English. */
    var lookup: (id: Int, count: Int?, args: Array<out Any>) -> String = { id, count, args ->
        if (count == null) app.getString(id, *args) else app.resources.getQuantityString(id, count, *args)
    }
}

fun str(@StringRes id: Int, vararg args: Any): String = Strings.lookup(id, null, args)

fun plural(@PluralsRes id: Int, count: Int, vararg args: Any): String = Strings.lookup(id, count, args)
