package com.screentranslator.app.ui

import android.content.Context

/** Stable preference values; display names may evolve without changing the saved selection. */
enum class AppearanceStyle(val id: String) {
    CORPORATE_CLEAN("corporate_clean"),
    NEO_BRUTALIST("neo_brutalist"),
    VAPORWAVE("vaporwave"),
    GHIBLI("ghibli"),
    AURORA("aurora"),
    PAPER("paper"),
    MIDNIGHT("midnight")
}

/** All dimensions are dp. Colors are opaque ARGB and apply only to app controls, never OCR text. */
data class AppearanceTheme(
    val style: AppearanceStyle,
    val name: String,
    val subtitle: String,
    val isDark: Boolean,
    val page: Int,
    val surface: Int,
    val surfaceAlt: Int,
    val foreground: Int,
    val secondary: Int,
    val accent: Int,
    val onAccent: Int,
    val border: Int,
    val danger: Int,
    val disabled: Int,
    val hero: Int,
    val onHero: Int,
    val heroSecondary: Int,
    val radius: Int,
    val buttonRadius: Int,
    val spacing: Int,
    val cardBorderWidth: Int,
) {
    val id: String get() = style.id
    val isCorporate: Boolean get() = style == AppearanceStyle.CORPORATE_CLEAN
    val isNeo: Boolean get() = style == AppearanceStyle.NEO_BRUTALIST
    val isVapor: Boolean get() = style == AppearanceStyle.VAPORWAVE
    val isGhibli: Boolean get() = style == AppearanceStyle.GHIBLI
    /** Bright accent fills are not necessarily legible as small text on a light surface. */
    val accentText: Int get() = when { isNeo -> 0xff000000.toInt(); isGhibli -> 0xff355b47.toInt(); else -> accent }
    val brandPink: Int get() = when { isNeo -> 0xffff006e.toInt(); isGhibli -> 0xffe8a87c.toInt(); else -> 0xffff71ce.toInt() }
    val brandCyan: Int get() = when { isNeo -> 0xff00d9ff.toInt(); isGhibli -> 0xff85cdca.toInt(); else -> 0xff01cdfe.toInt() }
    val brandPurple: Int get() = if (isGhibli) 0xffc38d94.toInt() else 0xffb967ff.toInt()
    val brandMint: Int get() = when { isNeo -> 0xffccff00.toInt(); isGhibli -> 0xff7cb9a8.toInt(); else -> 0xff05ffa1.toInt() }
    val bodyFont: String get() = if (isNeo || isVapor) "monospace" else "sans-serif"
    val titleFont: String get() = when {
        isNeo -> "sans-serif-black"
        isVapor -> "sans-serif-condensed"
        isGhibli -> "serif"
        else -> "sans-serif-medium"
    }
}

/** Appearance is independent of connection credentials and unsaved translation settings. */
object AppAppearance {
    private const val PREFERENCES = "screen_translation_appearance"
    private const val SELECTED_THEME = "selected_theme"
    private fun color(rgb: Int): Int = rgb or 0xff000000.toInt()

    val all: List<AppearanceTheme> = listOf(
        AppearanceTheme(
            style = AppearanceStyle.CORPORATE_CLEAN,
            name = "简洁商务",
            subtitle = "蓝白灰 · 清晰操作",
            isDark = false,
            page = color(0xF8FAFC),
            surface = color(0xFFFFFF),
            surfaceAlt = color(0xF1F5F9),
            foreground = color(0x0F172A),
            secondary = color(0x475569),
            accent = color(0x1E40AF),
            onAccent = color(0xFFFFFF),
            border = color(0xCBD5E1),
            danger = color(0xB91C1C),
            disabled = color(0x64748B),
            hero = color(0xEEF2FF),
            onHero = color(0x0F172A),
            heroSecondary = color(0x475569),
            radius = 12,
            buttonRadius = 8,
            spacing = 18,
            cardBorderWidth = 1,
        ),
        AppearanceTheme(
            style = AppearanceStyle.NEO_BRUTALIST,
            name = "新野兽派",
            subtitle = "粗黑边框 · 酸绿硬阴影",
            isDark = false,
            page = color(0xFFFFFF),
            surface = color(0xFFFFFF),
            surfaceAlt = color(0xF3F3F3),
            foreground = color(0x000000),
            secondary = color(0x424242),
            accent = color(0xCCFF00),
            onAccent = color(0x000000),
            border = color(0x000000),
            danger = color(0xB20032),
            disabled = color(0x666666),
            hero = color(0xCCFF00),
            onHero = color(0x000000),
            heroSecondary = color(0x303030),
            radius = 0,
            buttonRadius = 0,
            spacing = 20,
            cardBorderWidth = 3,
        ),
        AppearanceTheme(
            style = AppearanceStyle.VAPORWAVE,
            name = "霓虹复古",
            subtitle = "粉青霓虹 · 复古数字空间",
            isDark = true,
            page = color(0x0D0221),
            surface = color(0x170A2B),
            surfaceAlt = color(0x24113C),
            foreground = color(0xFFF4FF),
            secondary = color(0xCDBCE6),
            accent = color(0xFF71CE),
            onAccent = color(0x210A34),
            border = color(0xB967FF),
            danger = color(0xFF92AB),
            disabled = color(0xA797BF),
            hero = color(0x352064),
            onHero = color(0xFFF4FF),
            heroSecondary = color(0xF4DDFF),
            radius = 4,
            buttonRadius = 4,
            spacing = 20,
            cardBorderWidth = 1,
        ),
        AppearanceTheme(
            style = AppearanceStyle.GHIBLI,
            name = "森野手绘",
            subtitle = "柔和自然 · 吉卜力风格参考",
            isDark = false,
            page = color(0xF4E4BC),
            surface = color(0xFAF5EB),
            surfaceAlt = color(0xF0E8D5),
            foreground = color(0x3A3226),
            secondary = color(0x5A4A3A),
            accent = color(0x7CB9A8),
            onAccent = color(0x3A3226),
            border = color(0xB7C7AC),
            danger = color(0x9C3E36),
            disabled = color(0x817769),
            hero = color(0xDCEADD),
            onHero = color(0x3A3226),
            heroSecondary = color(0x5A4A3A),
            radius = 30,
            buttonRadius = 22,
            spacing = 20,
            cardBorderWidth = 1,
        ),
        AppearanceTheme(
            style = AppearanceStyle.AURORA,
            name = "流光蓝",
            subtitle = "清透蓝调 · 柔和大圆角",
            isDark = false,
            page = color(0xF5F7FF),
            surface = color(0xFFFFFF),
            surfaceAlt = color(0xEAF0FF),
            foreground = color(0x18233E),
            secondary = color(0x53617A),
            accent = color(0x2851C8),
            onAccent = color(0xFFFFFF),
            border = color(0xD4DCF0),
            danger = color(0xB32634),
            disabled = color(0x606B83),
            hero = color(0xDCE7FF),
            onHero = color(0x132F71),
            heroSecondary = color(0x3A547F),
            radius = 28,
            buttonRadius = 28,
            spacing = 20,
            cardBorderWidth = 0,
        ),
        AppearanceTheme(
            style = AppearanceStyle.PAPER,
            name = "纸感",
            subtitle = "暖白纸色 · 简洁细边框",
            isDark = false,
            page = color(0xF6F1E8),
            surface = color(0xFFFDF8),
            surfaceAlt = color(0xF0E9DF),
            foreground = color(0x302820),
            secondary = color(0x716050),
            accent = color(0xA44926),
            onAccent = color(0xFFFFFF),
            border = color(0xD7CBB9),
            danger = color(0xB22D30),
            disabled = color(0x746452),
            hero = color(0xF0E1CC),
            onHero = color(0x3F2F1D),
            heroSecondary = color(0x6B543E),
            radius = 14,
            buttonRadius = 10,
            spacing = 16,
            cardBorderWidth = 1,
        ),
        AppearanceTheme(
            style = AppearanceStyle.MIDNIGHT,
            name = "深空",
            subtitle = "深色界面 · 低亮紫调",
            isDark = true,
            page = color(0x10131E),
            surface = color(0x1B2133),
            surfaceAlt = color(0x272E45),
            foreground = color(0xF2F4FF),
            secondary = color(0xB7C0D8),
            accent = color(0xB9A6FF),
            onAccent = color(0x24184C),
            border = color(0x3B455D),
            danger = color(0xFFB4BC),
            disabled = color(0x8E98B2),
            hero = color(0x30294E),
            onHero = color(0xF2EFFF),
            heroSecondary = color(0xC4B9E8),
            radius = 24,
            buttonRadius = 16,
            spacing = 20,
            cardBorderWidth = 1,
        ),
    )

    val default: AppearanceTheme get() = all.first()

    fun resolve(id: String?): AppearanceTheme = all.firstOrNull { it.id == id } ?: default

    fun load(context: Context): AppearanceTheme = resolve(
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getString(SELECTED_THEME, null)
    )

    fun save(context: Context, id: String) {
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit().putString(SELECTED_THEME, resolve(id).id).apply()
    }
}
