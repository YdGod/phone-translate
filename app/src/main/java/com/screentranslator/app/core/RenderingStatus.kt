package com.screentranslator.app.core

/** Display decisions are distinct from OCR success and from receiving a translation. */
enum class RenderingStatus {
    DISPLAYED,
    DISPLAYED_ADAPTED,
    UNCHANGED,
    NO_TRANSLATION,
    INVALID_GEOMETRY,
    PANEL_NOT_PLACED,
    PENDING_LAYOUT;

    /** Adapted text is on screen, even when it uses a smaller font or a local expanded box. */
    val isDisplayed: Boolean get() = this == DISPLAYED || this == DISPLAYED_ADAPTED
}

/** Contains counts only; no screen contents or credentials are exposed to diagnostics. */
data class RenderingSummary(
    val total: Int = 0,
    val displayed: Int = 0,
    val adapted: Int = 0,
    val unchanged: Int = 0,
    val noTranslation: Int = 0,
    val invalidGeometry: Int = 0,
    val pending: Int = 0,
    val panelNotPlaced: Int = 0,
) {
    val unshown: Int get() = invalidGeometry + panelNotPlaced

    val statusSuffix: String get() = buildString {
        if (adapted > 0) append(" · 已适配显示 $adapted 处")
        if (invalidGeometry > 0) append(" · ${invalidGeometry}处坐标无效，请重新识别")
        if (panelNotPlaced > 0) append(" · ${panelNotPlaced}处黑框空间不足，点小球查看完整译文")
    }

    companion object {
        fun from(statuses: List<RenderingStatus>) = RenderingSummary(
            total = statuses.size,
            displayed = statuses.count { it.isDisplayed },
            adapted = statuses.count { it == RenderingStatus.DISPLAYED_ADAPTED },
            unchanged = statuses.count { it == RenderingStatus.UNCHANGED },
            noTranslation = statuses.count { it == RenderingStatus.NO_TRANSLATION },
            invalidGeometry = statuses.count { it == RenderingStatus.INVALID_GEOMETRY },
            pending = statuses.count { it == RenderingStatus.PENDING_LAYOUT },
            panelNotPlaced = statuses.count { it == RenderingStatus.PANEL_NOT_PLACED },
        )
    }
}
