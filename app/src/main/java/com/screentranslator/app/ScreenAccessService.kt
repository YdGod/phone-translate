package com.screentranslator.app

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent

/** User-enabled visual translation support. Does not read accessibility text or perform input actions. */
class ScreenAccessService : AccessibilityService() {
    interface Listener {
        fun onWindowEvent(windowId: Int, eventType: Int)
        fun onDisconnected()
    }

    private val listeners = linkedSetOf<Listener>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    fun addListener(listener: Listener) { listeners.add(listener) }
    fun removeListener(listener: Listener) { listeners.remove(listener) }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // Deliberately do not read event.text, event.source or window.root.
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            listeners.toList().forEach { it.onWindowEvent(event.windowId, event.eventType) }
        }
    }

    override fun onInterrupt() = Unit

    private fun disconnected() {
        if (instance === this) instance = null
        val active = listeners.toList()
        listeners.clear()
        active.forEach { it.onDisconnected() }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        disconnected()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnected()
        super.onDestroy()
    }

    companion object {
        @Volatile var instance: ScreenAccessService? = null
            private set
        val isConnected: Boolean get() = instance != null

        /** The system's saved grant is independent of the process's asynchronous service binding. */
        internal fun isEnabled(context: Context): Boolean {
            val component = ComponentName(context, ScreenAccessService::class.java)
            return Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                ?.split(':')?.any { ComponentName.unflattenFromString(it) == component } == true
        }
    }
}
