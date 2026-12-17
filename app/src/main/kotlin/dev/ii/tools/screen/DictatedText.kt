package dev.ii.tools.screen

import java.text.BreakIterator
import java.util.Locale

// Never let a recognizer submit a message or move focus with Return or Tab.
private val controls = Regex("[\\p{Cc}\\p{Zl}\\p{Zp}]+")

private fun sendFragment(text: String, send: (String) -> Unit) {
    var start = 0
    while (start < text.length) {
        // Reserve a leading NUL for the helper's paste path. Older helpers ignore it.
        var end = minOf(start + 1023, text.length)
        if (end < text.length && text[end - 1].isHighSurrogate()) end--
        send("\u0000" + text.substring(start, end))
        start = end
    }
}

/**
 * Both recognizers revise hypotheses. Commit up to the last word, keeping the
 * unfinished word local. Never backspace into a field whose contents we cannot read.
 */
internal class DictatedText(private val send: (String) -> Unit) {
    private data class Word(val key: String, val end: Int)
    private val committed = mutableListOf<String>()
    private val boundaries = BreakIterator.getWordInstance(Locale.getDefault())
    var inserted = ""
        private set

    private fun words(text: String): List<Word> = buildList {
        boundaries.setText(text)
        var start = boundaries.first()
        var end = boundaries.next()
        while (end != BreakIterator.DONE) {
            val part = text.substring(start, end)
            if (part.any(Char::isLetterOrDigit)) add(Word(part.lowercase(), end))
            start = end
            end = boundaries.next()
        }
    }

    // A rolling Whisper window can start midway through a word. Only append when
    // it overlaps unambiguously. Otherwise wait for the next cumulative result.
    private fun overlap(words: List<Word>): Int? {
        for (n in minOf(8, committed.size, words.size) downTo 2) {
            val matches = (n..words.size).filter { end ->
                (0 until n).all { words[end - n + it].key == committed[committed.size - n + it] }
            }
            if (matches.isNotEmpty()) return matches.singleOrNull()
        }
        return null
    }

    fun update(raw: String, final: Boolean, rolling: Boolean = false) {
        val text = raw.replace(controls, " ").trim()
        if (text.isEmpty()) return
        val words = words(text)
        val consumed = when {
            committed.isEmpty() && rolling -> return
            committed.isEmpty() -> 0
            rolling -> overlap(words) ?: return
            words.size >= committed.size && committed.indices.all { committed[it] == words[it].key } -> committed.size
            else -> overlap(words) ?: if (final) committed.size.coerceAtMost(words.size) else return
        }
        val stop = if (final) words.size else words.size - 1
        if (stop < consumed || (!final && stop == consumed)) return
        val start = if (consumed == 0) 0 else words[consumed - 1].end
        val end = if (final) text.length else words[stop - 1].end
        if (end <= start) return
        val fragment = text.substring(start, end)
        sendFragment(fragment, send)
        inserted += fragment
        for (i in consumed until stop) committed.add(words[i].key)
    }
}
