package com.screentranslator.app.overlay

/** Removes only plausible visual wrapping inside a paragraph. Callers must additionally
 * establish a safe closed bubble and try the original translation layout first.
 */
internal object SoftLineReflow {
    private val breaks = Regex("\\r\\n|\\n|\\r")
    private val listStart = Regex("^(?:[-+*•●▪‣]\\s+|[（(]?[0-9一二三四五六七八九十]+[.)）、:]\\s*)")
    private val functionCall = Regex("^[A-Za-z_][A-Za-z0-9_.]*\\s*\\(")
    private val codeStart = Regex("^(?:class|fun|def|val|var|const|import|package|return|function)\\b")
    private val terminal = setOf('.', '!', '?', '。', '！', '？', ':', '：', '-', '—')

    fun reflow(text: String): String {
        val delimiters = breaks.findAll(text).map { it.value }.toList()
        if (delimiters.isEmpty()) return text
        val lines = breaks.split(text)
        val protected = BooleanArray(lines.size)
        var fenced = false
        lines.forEachIndexed { index, line ->
            if (line.trimStart().startsWith("```")) { protected[index] = true; fenced = !fenced }
            else if (fenced) protected[index] = true
        }
        var start = 0
        while (start < lines.size) {
            if (lines[start].isBlank()) { protected[start] = true; start++; continue }
            var end = start + 1
            while (end < lines.size && lines[end].isNotBlank()) end++
            if ((start until end).any { protected[it] || structured(lines[it]) }) for (index in start until end) protected[index] = true
            start = end
        }
        return buildString {
            append(lines.first())
            for (index in 1 until lines.size) {
                val upper = lines[index - 1]
                val lower = lines[index]
                val canJoin = !protected[index - 1] && !protected[index] &&
                    upper.isNotBlank() && lower.isNotBlank() && upper.trimEnd().last() !in terminal
                if (canJoin) {
                    while (isNotEmpty() && last().isWhitespace() && last() != '\n' && last() != '\r') deleteCharAt(length - 1)
                    val next = lower.trimStart()
                    if (!cjkBoundary(upper.trimEnd(), next) && next.firstOrNull() !in setOf(',', '.', ';', ':', '!', '?', ')', ']', '}')) append(' ')
                    append(next)
                } else {
                    append(delimiters[index - 1])
                    append(lower)
                }
            }
        }
    }

    private fun structured(line: String): Boolean {
        val value = line.trim()
        return line.firstOrNull()?.let { it == ' ' || it == '\t' } == true ||
            listStart.containsMatchIn(value) || codeStart.containsMatchIn(value) || functionCall.containsMatchIn(value) ||
            value.startsWith('#') || value.startsWith('>') ||
            value.contains('`') || value.contains("http://") || value.contains("https://") || value.contains("www.") ||
            value.any { it in "={}\t|" }
    }

    private fun cjkBoundary(upper: String, lower: String): Boolean {
        fun cjk(codePoint: Int): Boolean = Character.UnicodeScript.of(codePoint) in setOf(
            Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA,
            Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL)
        return cjk(upper.codePointBefore(upper.length)) || cjk(lower.codePointAt(0))
    }
}
