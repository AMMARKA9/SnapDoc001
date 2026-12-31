package com.example.processing

/** Proposes a document name from the first meaningful line of recognised text. */
object TitleFromText {
    fun suggest(text: String): String? = text.lineSequence()
        .map { line ->
            line.replace(Regex("[^\\p{L}\\p{M}\\p{N} _-]"), " ").replace(Regex("\\s+"), " ").trim()
        }
        // Skip page noise: a heading has at least 4 letters and mostly letters
        .firstOrNull { line ->
            val letters = line.count { it.isLetter() }
            letters >= 4 && letters * 2 >= line.length
        }
        ?.let { if (it.length <= 40) it else it.take(40).substringBeforeLast(' ').trim() }
}
