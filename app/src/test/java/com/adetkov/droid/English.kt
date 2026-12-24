package com.adetkov.droid

import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * Unit tests' [Strings.lookup]: Droid's English from res/values, as Android would give it, so tests check the real
 * words. Call [English.use] before code that says something.
 */
object English {
    private val words: Map<String, String>
    private val plurals: Map<String, Map<String, String>>

    init {
        val strings = HashMap<String, String>()
        val quantities = HashMap<String, Map<String, String>>()
        for (f in File("src/main/res/values").listFiles { f -> f.name.startsWith("strings") }!!) {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(f).documentElement
            for (i in 0 until doc.childNodes.length) {
                val e = doc.childNodes.item(i) as? Element ?: continue
                when (e.tagName) {
                    "string" -> strings[e.getAttribute("name")] = unescape(e.textContent)
                    "plurals" -> quantities[e.getAttribute("name")] = (0 until e.childNodes.length).mapNotNull { e.childNodes.item(it) as? Element }
                        .associate { it.getAttribute("quantity") to unescape(it.textContent) }
                }
            }
        }
        words = strings
        plurals = quantities
    }

    private fun names(c: Class<*>) = c.fields.associate { it.getInt(null) to it.name }
    private val stringNames by lazy { names(R.string::class.java) }
    private val pluralNames by lazy { names(R.plurals::class.java) }

    fun use() {
        Strings.lookup = { id, count, args ->
            val text = if (count == null) words.getValue(stringNames.getValue(id))
            else plurals.getValue(pluralNames.getValue(id)).let { it[if (count == 1) "one" else "other"] ?: it.getValue("other") }
            if (args.isEmpty()) text else String.format(Locale.US, text, *args)
        }
    }

    /** A resource's text as Android reads it: quotes keep spaces, backslash escapes, other whitespace runs as one space. */
    private fun unescape(raw: String): String {
        val out = StringBuilder()
        var quoted = false
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            when {
                c == '"' -> quoted = !quoted
                c == '\\' && i + 1 < raw.length -> {
                    val n = raw[++i]
                    when (n) {
                        'n' -> out.append('\n'); 't' -> out.append('\t')
                        'u' -> { out.append(raw.substring(i + 1, i + 5).toInt(16).toChar()); i += 4 }
                        else -> out.append(n)
                    }
                }
                c.isWhitespace() && !quoted -> if (out.isEmpty() || !out.last().isWhitespace()) out.append(' ')
                else -> out.append(c)
            }
            i++
        }
        return if (raw.trimStart().startsWith('"')) out.toString() else out.toString().trim()
    }
}
