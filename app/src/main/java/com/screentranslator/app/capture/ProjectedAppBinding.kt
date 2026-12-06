package com.screentranslator.app.capture

/** The Android chooser launches the task itself. Wait for its app to settle in the foreground. */
internal class ProjectedAppBinding(private val excludedPackages: Set<String>) {
    var packageName: String? = null
        private set
    private var candidate: String? = null
    private var candidateSince = 0L

    fun observe(owner: String?, now: Long): String? {
        if (packageName != null) return null
        val eligible = owner?.takeIf { it.isNotBlank() && it !in excludedPackages }
        if (eligible != candidate) {
            candidate = eligible
            candidateSince = now
        } else if (eligible != null && now - candidateSince >= SETTLE_MILLIS) {
            packageName = eligible
            return eligible
        }
        return null
    }

    private companion object { const val SETTLE_MILLIS = 200L }
}
