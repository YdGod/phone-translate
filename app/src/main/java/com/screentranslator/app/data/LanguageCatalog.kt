package com.screentranslator.app.data

/** Target language identity is independent of the scripts supported by local OCR. */
object LanguageCatalog {
    data class Language(val label: String, val tag: String)

    val sourceScripts = linkedMapOf(
        "auto" to "自动检测",
        "latin" to "英语等拉丁字母语言",
        "chinese" to "中文（简体／繁体）",
        "japanese" to "日语",
        "korean" to "韩语",
    )

    // Original labels remain stable across upgrades.
    val targets = listOf(
        Language("简体中文", "zh-Hans"), Language("繁體中文", "zh-Hant"),
        Language("English", "en"), Language("日本語", "ja"), Language("한국어", "ko"),
        Language("法语 · Français", "fr"), Language("德语 · Deutsch", "de"),
        Language("西班牙语 · Español", "es"), Language("意大利语 · Italiano", "it"),
        Language("葡萄牙语 · Português", "pt"), Language("荷兰语 · Nederlands", "nl"),
        Language("瑞典语 · Svenska", "sv"), Language("波兰语 · Polski", "pl"),
        Language("土耳其语 · Türkçe", "tr"), Language("越南语 · Tiếng Việt", "vi"),
        Language("印尼语 · Bahasa Indonesia", "id"), Language("泰语 · ไทย", "th"),
        Language("俄语 · Русский", "ru"), Language("乌克兰语 · Українська", "uk"),
        Language("希腊语 · Ελληνικά", "el"), Language("阿拉伯语 · العربية", "ar"),
        Language("波斯语 · فارسی", "fa"), Language("希伯来语 · עברית", "he"),
        Language("印地语 · हिन्दी", "hi"),
    )
    fun tagFor(label: String): String = targets.firstOrNull { it.label == label }?.tag.orEmpty()
    fun labelsIncluding(saved: String): List<String> = targets.map { it.label }.let { labels ->
        if (saved.isNotBlank() && saved !in labels) labels + saved else labels
    }
}
