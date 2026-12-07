package com.screentranslator.app

/** Main-thread handoff between the two foreground services, before opening a new capture source. */
internal class TranslationSessionOwner {
    private class Active(val service: Any, val stopForSwitch: () -> Unit)
    private var active: Active? = null

    fun takeOver(service: Any, stopForSwitch: () -> Unit) {
        val previous = active
        if (previous?.service === service) return
        active = Active(service, stopForSwitch)
        previous?.stopForSwitch?.invoke()
    }

    /** A late onDestroy from a previous service must not release the new owner's session. */
    fun release(service: Any): Boolean {
        if (active?.service !== service) return false
        active = null
        return true
    }
}

internal val translationSessionOwner = TranslationSessionOwner()
