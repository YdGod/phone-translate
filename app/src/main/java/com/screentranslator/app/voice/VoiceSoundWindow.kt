package com.screentranslator.app.voice

internal const val VoiceSubtitleSilenceMillis = 3_500L
private const val VoiceSessionIdleMillis = 10 * 60_000L

/** Tracks audible input for caption expiry and the session idle timeout. */
internal class VoiceSoundWindow {
    private data class Signal(val window: Long, val lastAudibleAt: Long)

    // The audio thread writes this snapshot. The caption and translation workers only read it.
    @Volatile private var signal: Signal? = null

    fun observe(samples: ShortArray, length: Int, now: Long) {
        if (length <= 0) return
        val required = (length + 19) / 20
        var audible = 0
        for (index in 0 until length) {
            val sample = samples[index].toInt()
            if (sample in -99..99) continue
            audible++
            if (audible < required) continue
            val previous = signal
            val window = when {
                previous == null -> 1L
                now - previous.lastAudibleAt >= VoiceSubtitleSilenceMillis -> previous.window + 1
                else -> previous.window
            }
            signal = Signal(window, now)
            return
        }
    }

    fun activeAt(now: Long): Long? = signal?.takeIf { now - it.lastAudibleAt < VoiceSubtitleSilenceMillis }?.window

    fun shouldStopSession(now: Long, recordingStartedAt: Long): Boolean =
        now - (signal?.lastAudibleAt ?: recordingStartedAt) >= VoiceSessionIdleMillis
}
