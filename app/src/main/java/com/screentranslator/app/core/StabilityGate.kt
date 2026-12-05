package com.screentranslator.app.core

/** Uses both adjacent and anchor frames so slow scrolling cannot look stationary. */
class StabilityGate {
    private var previous: IntArray? = null
    private var anchor: IntArray? = null
    private var changedAt = 0L
    private var submitted = false
    private var retryAt = 0L
    var generation: Long = 0L
        private set

    fun observe(sample: IntArray, now: Long): Boolean {
        val moved = previous == null || differs(previous!!, sample) || differs(anchor!!, sample)
        previous = sample
        if (moved) {
            anchor = sample
            changedAt = now
            submitted = false
            retryAt = 0L
            generation++
        }
        return moved
    }

    fun ready(now: Long, delayMs: Long): Boolean =
        previous != null && !submitted && now >= retryAt && now - changedAt >= delayMs

    fun markSubmitted() { submitted = true }
    fun retry(now: Long, backoffMs: Long) { submitted = false; retryAt = now + backoffMs }
    fun reset() {
        previous = null
        anchor = null
        submitted = false
        retryAt = 0L
        generation++
    }

    companion object {
        const val SAMPLE_COLUMNS = 48
        const val SAMPLE_ROWS = 72
        fun differs(a: IntArray, b: IntArray): Boolean {
            if (a.size != b.size || a.isEmpty()) return true
            var changed = 0
            var total = 0L
            val tiled = a.size == SAMPLE_COLUMNS * SAMPLE_ROWS
            val tileChanges = IntArray(54)
            val tileDelta = IntArray(54)
            for (i in a.indices) {
                val delta = kotlin.math.abs(a[i] - b[i])
                total += delta
                if (delta > 22) changed++
                if (tiled) {
                    val tile = (i / SAMPLE_COLUMNS / 8) * 6 + (i % SAMPLE_COLUMNS / 8)
                    tileDelta[tile] += delta
                    if (delta > 22) tileChanges[tile]++
                }
            }
            return changed.toDouble() / a.size > 0.035 || total.toDouble() / a.size > 5.0 ||
                (tiled && tileChanges.indices.any { tileChanges[it] >= 8 || tileDelta[it] > 12 * 64 })
        }
    }
}
