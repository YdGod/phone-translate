package com.screentranslator.app.data

import android.text.Html
import java.util.Locale

/** Converts model output to plain text before it reaches the transcript or overlay. */
internal object AiTranslationText {
    private val entities = Regex("&(#(?:[xX][0-9a-fA-F]{1,6}|[0-9]{1,7})|[a-zA-Z][a-zA-Z0-9]{1,31});")
    private val markup = Regex("<!--[\\s\\S]*?(?:-->|$)|<!doctype\\s+[^<>]*>|</?([a-z][a-z0-9-]*)(?=[\\s/>])(?:[^<>\"']|\"[^\"]*+\"|'[^']*+')*+>",
        RegexOption.IGNORE_CASE)
    private val paragraphs = setOf("p", "blockquote", "pre", "h1", "h2", "h3", "h4", "h5", "h6")
    private val rows = setOf("address", "article", "aside", "caption", "dd", "details", "dialog", "div", "dl", "dt", "fieldset",
        "figcaption", "figure", "footer", "form", "header", "hr", "li", "main", "menu", "nav", "ol", "section",
        "summary", "table", "tbody", "tfoot", "thead", "tr", "ul")
    private val inline = setOf("a", "abbr", "area", "audio", "b", "base", "bdi", "bdo", "big", "body", "button", "canvas",
        "cite", "code", "col", "colgroup", "data", "datalist", "del", "dfn", "em", "embed", "font", "html", "i", "iframe",
        "img", "input", "ins", "kbd", "label", "legend", "link", "map", "mark", "meta", "meter", "noscript", "object",
        "optgroup", "option", "output", "picture", "progress", "q", "rp", "rt", "ruby", "s", "samp", "select", "slot",
        "small", "source", "span", "strike", "strong", "sub", "sup", "textarea", "time", "track", "translation", "tt", "u", "var", "video", "wbr")
    private val hidden = setOf("head", "script", "style", "template", "think", "title")

    fun plainText(raw: String): String {
        val text = entities.replace(raw) { entity -> decode(entity.groupValues[1], entity.value) }
        if ('<' !in text) return text
        return buildString {
            var end = 0
            var pendingBreaks = 0
            var hiddenTag: String? = null
            fun appendPart(part: String) {
                if (pendingBreaks == 0) {
                    append(part)
                } else if (part.isNotBlank()) {
                    while (isNotEmpty() && last() in " \t") deleteCharAt(lastIndex)
                    val trailingBreaks = length - indexOfLast { it != '\n' } - 1
                    if (isNotEmpty()) repeat((pendingBreaks - trailingBreaks).coerceAtLeast(0)) { append('\n') }
                    append(part.trimStart())
                    pendingBreaks = 0
                }
            }
            for (tag in markup.findAll(text)) {
                if (hiddenTag == null) appendPart(text.substring(end, tag.range.first))
                end = tag.range.last + 1
                val name = tag.groupValues[1].lowercase(Locale.ROOT)
                val closing = tag.value.startsWith("</")
                when {
                    hiddenTag != null -> if (closing && name == hiddenTag) hiddenTag = null
                    name in hidden -> if (!closing && !tag.value.endsWith("/>")) hiddenTag = name
                    name in paragraphs -> pendingBreaks = maxOf(pendingBreaks, 2)
                    name in rows -> pendingBreaks = maxOf(pendingBreaks, 1)
                    name == "br" -> { append('\n'); pendingBreaks = 0 }
                    name == "td" || name == "th" -> if (closing) append(' ')
                    name.isEmpty() || name in inline -> Unit
                    else -> appendPart(tag.value)
                }
            }
            if (hiddenTag == null) appendPart(text.substring(end))
        }
    }

    private fun decode(name: String, original: String): String {
        if (name.startsWith('#')) {
            val hex = name.startsWith("#x", ignoreCase = true)
            val codePoint = name.substring(if (hex) 2 else 1).toIntOrNull(if (hex) 16 else 10)
            return if (codePoint != null && codePoint in 1..Character.MAX_CODE_POINT && codePoint !in 0xd800..0xdfff)
                String(Character.toChars(codePoint)).replace('\u00a0', ' ') else original
        }
        return when (name.lowercase(Locale.ROOT)) {
            "amp" -> "&"
            "apos" -> "'"
            "gt" -> ">"
            "lt" -> "<"
            "nbsp" -> " "
            "newline" -> "\n"
            "quot" -> "\""
            "tab" -> "\t"
            else -> Html.fromHtml("[$original]", Html.FROM_HTML_MODE_COMPACT).toString().removeSurrounding("[", "]")
        }
    }
}
