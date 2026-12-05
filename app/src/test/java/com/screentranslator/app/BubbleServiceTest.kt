package com.screentranslator.app

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Looper
import android.view.View
import android.view.WindowManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowWindowManagerImpl
import java.time.Duration

/** Runs the actual Service and WindowManager path; only Android permission state is simulated. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class BubbleServiceTest {
    private lateinit var app: Application
    private var controller: ServiceController<BubbleService>? = null

    @Before fun freshInstall() {
        app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(BubbleService.FLOW_PREFERENCES, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowSettings.setCanDrawOverlays(false)
    }

    @After fun releaseService() {
        controller?.destroy()
        controller = null
    }

    @Test fun authorizedStandbyStartsForegroundAndAttachesBubbleWithoutApiKeyOrProjection() {
        enableBubble()
        ShadowSettings.setCanDrawOverlays(true)
        val service = startBubble()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))

        assertTrue(BubbleService.isRunning)
        assertFalse(shadowOf(service).isStoppedBySelf)
        assertNotNull(shadowOf(service).lastForegroundNotification)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, service.foregroundServiceType)
        assertEquals(1, overlayViews().size)
        assertTrue(overlayViews().single().contentDescription.toString().contains("待机悬浮球"))
        assertTrue(app.getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE).all.isEmpty())
        assertFalse(TranslationService.isRunning)
        assertTrue(shadowOf(service).allStartedServices.isEmpty())
        assertTrue(shadowOf(service).nextStartedActivity == null)
    }

    @Test fun explicitCloseClearsPreferenceAndDestroysOverlayAndForegroundNotification() {
        enableBubble()
        ShadowSettings.setCanDrawOverlays(true)
        val service = startBubble()
        assertEquals(1, overlayViews().size)

        controller!!.withIntent(Intent(app, BubbleService::class.java).setAction(BubbleService.ACTION_CLOSE))
            .startCommand(0, 2)
        assertFalse(BubbleService.isEnabled(app))
        assertTrue(shadowOf(service).isStoppedBySelf)
        // Robolectric records stopSelf; explicitly deliver the system's subsequent destruction.
        controller!!.destroy()
        controller = null

        assertFalse(BubbleService.isRunning)
        assertTrue(overlayViews().isEmpty())
        assertTrue(shadowOf(service).isForegroundStopped)
        assertFalse(shadowOf(service).isLastForegroundNotificationAttached)
    }

    @Test fun missingOverlayPermissionNeverAttachesWindowOrStartsCapture() {
        enableBubble()
        val service = startBubble()

        assertFalse(BubbleService.isRunning)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(overlayViews().isEmpty())
        assertTrue(shadowOf(service).lastForegroundNotification == null)
        assertFalse(TranslationService.isRunning)
        assertTrue(BubbleService.isEnabled(app)) // Permission failure is not an explicit dismissal.
    }

    @Test fun temporaryHandoffStopsServiceWithoutDisablingUserPreference() {
        enableBubble()
        ShadowSettings.setCanDrawOverlays(true)
        val service = startBubble()

        controller!!.withIntent(Intent(app, BubbleService::class.java).setAction(BubbleService.ACTION_HIDE))
            .startCommand(0, 2)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(BubbleService.isEnabled(app))
        controller!!.destroy()
        controller = null
        assertFalse(BubbleService.isRunning)
        assertTrue(overlayViews().isEmpty())
    }

    private fun enableBubble() {
        app.getSharedPreferences(BubbleService.FLOW_PREFERENCES, Context.MODE_PRIVATE).edit()
            .putBoolean(BubbleService.ENABLED_KEY, true).commit()
    }

    private fun startBubble(): BubbleService {
        val intent = Intent(app, BubbleService::class.java).setAction(BubbleService.ACTION_SHOW)
        return Robolectric.buildService(BubbleService::class.java, intent).create().also {
            controller = it
            it.startCommand(0, 1)
        }.get()
    }

    private fun overlayViews(): List<View> {
        val windows = app.getSystemService(WindowManager::class.java)
        // The shadow tracks actual addView/removeView calls per display, including window contexts.
        return Shadow.extract<ShadowWindowManagerImpl>(windows).views.filter {
            (it.layoutParams as? WindowManager.LayoutParams)?.type == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
    }
}
