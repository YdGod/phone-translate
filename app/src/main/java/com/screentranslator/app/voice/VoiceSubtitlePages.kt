package com.screentranslator.app.voice

private val subtitleGrapheme = Regex("\\X")
private const val MAX_PAGE_WIDTH = 84
private const val MIN_BREAK_WIDTH = 52
private const val SENTENCE_ENDS = "。！？.!?…"
private const val CLAUSE_ENDS = "，、；：,;:"
private const val CLOSING_MARKS = "”’»」』》〉】〕〗）)]}\"'"
private const val OPENING_MARKS = "“‘«「『《〈【〔〖（([{"
private const val TRAILING_MARKS = SENTENCE_ENDS + CLAUSE_ENDS + CLOSING_MARKS

internal fun voiceSubtitlePages(text: String): List<String> {
    val graphemes = subtitleGrapheme.findAll(text.trim()).map { it.value }.toList()
    val pages = mutableListOf<String>()
    var start = 0
    while (start < graphemes.size) {
        val end = voiceSubtitlePageEnd(graphemes, start)
        pages.add(graphemes.subList(start, end).joinToString("").trimEnd())
        start = end
        while (start < graphemes.size && graphemes[start].isBlank()) start++
    }
    return pages
}

private fun voiceSubtitlePageEnd(graphemes: List<String>, start: Int): Int {
    var end = start
    var width = 0
    var bestCut = start
    var bestPriority = 0
    var priority = 0
    while (end < graphemes.size) {
        val item = graphemes[end]
        val itemWidth = subtitleWidth(item.codePointAt(0))
        if (width + itemWidth > MAX_PAGE_WIDTH) break
        width += itemWidth
        end++

        val next = graphemes.getOrNull(end)?.first()
        val previous = if (end > start + 1) graphemes[end - 2].first() else null
        val mark = item.first()
        priority = when {
            item.contains('\n') || item.contains('\r') -> 4
            mark in SENTENCE_ENDS && (mark != '.' || next?.isLetterOrDigit() != true) -> 3
            mark in CLAUSE_ENDS && !(previous?.isDigit() == true && next?.isDigit() == true) -> 2
            item.isBlank() -> maxOf(1, priority)
            mark in CLOSING_MARKS && !isOpeningMark(mark, previous) -> priority
            else -> 0
        }
        if (width >= MIN_BREAK_WIDTH && priority > 0 && priority >= bestPriority &&
            (next == null || !isTrailingMark(next, mark))
        ) {
            bestCut = end
            bestPriority = priority
        }
    }
    if (end == graphemes.size) return end
    if (bestCut > start) return bestCut

    // Nudge a hard cut away from detached punctuation or a stranded opening quote.
    for (cut in end downTo maxOf(start + 1, end - 4)) {
        val next = graphemes[cut].first()
        val last = graphemes[cut - 1].first()
        val beforeLast = if (cut > start + 1) graphemes[cut - 2].first() else null
        if (!isOpeningMark(last, beforeLast) && !isTrailingMark(next, last)) return cut
    }
    return end
}

private fun isOpeningMark(mark: Char, previous: Char?): Boolean =
    mark in OPENING_MARKS || (mark == '"' || mark == '\'') &&
        (previous == null || previous.isWhitespace() || previous in OPENING_MARKS)

private fun isTrailingMark(mark: Char, previous: Char): Boolean =
    mark in TRAILING_MARKS && !isOpeningMark(mark, previous)

internal fun voiceSubtitleReadingMillis(page: String): Long {
    val readableUnits = subtitleGrapheme.findAll(page).sumOf { match ->
        val point = match.value.codePointAt(0)
        when {
            Character.isLetterOrDigit(point) -> subtitleWidth(point)
            Character.getType(point) in Character.MATH_SYMBOL.toInt()..Character.OTHER_SYMBOL.toInt() ->
                subtitleWidth(point)
            else -> 0
        }
    }
    return (750L + readableUnits * 24L).coerceIn(1_000L, 2_600L)
}

private fun subtitleWidth(point: Int): Int = when {
    point in 0xFF61..0xFFDC -> 1 // Halfwidth punctuation, kana and hangul.
    point in 0x3000..0x303F || point in 0xFF01..0xFF60 || point in 0xFFE0..0xFFE6 -> 2
    point in 0x2600..0x27BF || point in 0x1F000..0x1FAFF -> 2 // Emoji and pictographs.
    Character.UnicodeScript.of(point) in wideSubtitleScripts -> 2
    else -> 1
}

private val wideSubtitleScripts = setOf(
    Character.UnicodeScript.HAN,
    Character.UnicodeScript.HIRAGANA,
    Character.UnicodeScript.KATAKANA,
    Character.UnicodeScript.HANGUL,
)
