package com.screentranslator.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import com.screentranslator.app.voice.SpeechLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class VoiceSetupActivityTest {
    @Before fun rememberPlaybackSource() {
        preferences().edit().clear().putString("source", "PLAYBACK").commit()
    }

    @Test fun launcherPickerExcludesIneligibleAppsAndRemembersSelectionAcrossSourceChangesAndReopen() {
        val app = RuntimeEnvironment.getApplication()
        val otherPackage = "example.other"
        installLauncher(TARGET_PACKAGE, "Voice Playback Fixture")
        installLauncher(otherPackage, "Other", uid = 19226)
        installLauncher("example.shared", "Shared", sharedUserId = "example.shared.uid")
        installLauncher("example.sameuid", "Same UID", uid = app.applicationInfo.uid)
        Robolectric.buildActivity(VoiceSetupActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            assertTrue(button(activity, "应用播放声音").isSelected)
            assertEquals(View.GONE, button(activity, "选择应用").visibility)

            button(activity, "仅听取单个应用").performClick()
            assertTrue(button(activity, "仅听取单个应用").isSelected)
            assertFalse(button(activity, "应用播放声音").isSelected)
            button(activity, "选择应用").performClick()
            val picker = ShadowAlertDialog.getLatestAlertDialog()
            val entries = shadowOf(picker).items.map { it.toString().substringAfterLast('\n') }
            assertEquals(setOf(TARGET_PACKAGE, otherPackage), entries.toSet())
            shadowOf(picker).clickOnItem(entries.indexOf(TARGET_PACKAGE))
            assertEquals(TARGET_PACKAGE, preferences().getString("playback_package", null))
            assertEquals(setOf("source", "playback_package"), preferences().all.keys)

            button(activity, "已选：Voice Playback Fixture（更换）").performClick()
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            assertEquals(TARGET_PACKAGE, preferences().getString("playback_package", null))
            assertNull(shadowOf(activity).nextStartedActivityForResult)

            button(activity, "麦克风").performClick()
            assertTrue(button(activity, "麦克风").isSelected)
            assertEquals(View.GONE, button(activity, "选择应用").visibility)
            button(activity, "仅听取单个应用").performClick()
            assertEquals(View.VISIBLE, button(activity, "已选：Voice Playback Fixture（更换）").visibility)
        }

        Robolectric.buildActivity(VoiceSetupActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            assertTrue(button(activity, "仅听取单个应用").isSelected)
            assertEquals(View.VISIBLE, button(activity, "已选：Voice Playback Fixture（更换）").visibility)
        }
    }

    @Test fun singleAppAuthorizationRoutesExplicitPackageAndDoesNotLaunchBeforeListening() {
        installLauncher(TARGET_PACKAGE, "Voice Playback Fixture")
        rememberSingleApp()
        Robolectric.buildActivity(VoiceSetupActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            val authorization = playbackPicker(activity)
            val expected = activity.getSystemService(MediaProjectionManager::class.java)
                .createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            assertEquals(expected.component, authorization.component)
            val configKey = requireNotNull(expected.extras).keySet().single()
            val config = authorization.getParcelableExtra(configKey, MediaProjectionConfig::class.java)
            assertNotNull(config)
            assertEquals(MediaProjectionConfig.createConfigForDefaultDisplay(), config)
            controller.pause().stop()
            val grant = Intent("example.playback.authorization").setPackage("example.not.selected")
                .putExtra("voice_playback_package", "example.not.selected")

            shadowOf(activity).receiveResult(authorization, Activity.RESULT_OK, grant)

            val started = shadowOf(activity).allStartedServices.single()
            assertEquals(VoiceTranslationService::class.java.name, started.component?.className)
            assertEquals(TARGET_PACKAGE, started.getStringExtra("voice_playback_package"))
            assertEquals(grant.action, started.getParcelableExtra("voice_projection", Intent::class.java)?.action)
            assertNull(shadowOf(activity).nextStartedActivity)
            assertFalse(activity.isFinishing)
        }
    }

    @Test fun cancellingSingleAppAuthorizationKeepsSelectionWithoutStartingOrLaunching() {
        installLauncher(TARGET_PACKAGE, "Voice Playback Fixture")
        rememberSingleApp()
        Robolectric.buildActivity(VoiceSetupActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            val authorization = playbackPicker(activity)
            shadowOf(activity).receiveResult(authorization, Activity.RESULT_CANCELED, null)

            assertTrue(shadowOf(activity).allStartedServices.isEmpty())
            assertNull(shadowOf(activity).nextStartedActivity)
            assertEquals(TARGET_PACKAGE, preferences().getString("playback_package", null))
            assertTrue("未授权" in sessionStatus(activity).text.toString())
        }
    }

    @Test fun removedSingleAppDoesNotFallBackToFullPlaybackAfterGrant() {
        installLauncher(TARGET_PACKAGE, "Voice Playback Fixture")
        rememberSingleApp()
        Robolectric.buildActivity(VoiceSetupActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            val authorization = playbackPicker(activity)
            shadowOf(activity.packageManager).deletePackage(TARGET_PACKAGE)

            shadowOf(activity).receiveResult(authorization, Activity.RESULT_OK, Intent("example.playback.authorization"))

            assertTrue(shadowOf(activity).allStartedServices.isEmpty())
            assertNull(shadowOf(activity).nextStartedActivity)
            assertTrue("不可用" in sessionStatus(activity).text.toString())
        }
    }

    @Test fun playbackAuthorizationStartsOnlyVoiceServiceEvenAfterSetupHasStopped() {
        Robolectric.buildActivity(VoiceSetupActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            val picker = playbackPicker(activity)
            controller.pause().stop()
            val grant = Intent("example.playback.authorization").putExtra("marker", "approved")

            shadowOf(activity).receiveResult(picker, Activity.RESULT_OK, grant)

            val started = shadowOf(activity).allStartedServices.single()
            assertEquals(VoiceTranslationService::class.java.name, started.component?.className)
            assertEquals(VoiceTranslationService.startIntent(activity, SpeechLanguage.EN, grant).action, started.action)
            val routedGrant = started.getParcelableExtra("voice_projection", Intent::class.java)
            assertEquals(grant.action, routedGrant?.action)
            assertEquals("approved", routedGrant?.getStringExtra("marker"))
            assertNull(started.getStringExtra("voice_playback_package"))
            assertFalse(activity.isFinishing)
        }
    }

    @Test fun cancellingPlaybackAuthorizationDoesNotStartAnyService() {
        Robolectric.buildActivity(VoiceSetupActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            val picker = playbackPicker(activity)
            controller.pause().stop()

            shadowOf(activity).receiveResult(picker, Activity.RESULT_CANCELED, null)

            assertTrue(shadowOf(activity).allStartedServices.isEmpty())
        }
    }

    @Test fun aStopBroadcastReturnsToSetupWhileWaitingForRealListening() {
        Robolectric.buildActivity(VoiceSetupActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            val picker = playbackPicker(activity)
            shadowOf(activity).receiveResult(picker, Activity.RESULT_OK, Intent("example.playback.authorization"))
            assertFalse(activity.isFinishing)
            assertEquals(1, shadowOf(activity).allStartedServices.size)

            activity.sendBroadcast(Intent(VoiceTranslationService.ACTION_STATUS_CHANGED).setPackage(activity.packageName))
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue("未能启动" in sessionStatus(activity).text.toString())
            assertFalse(activity.isFinishing)
        }
    }

    private fun preferences() = RuntimeEnvironment.getApplication()
        .getSharedPreferences("voice_setup", Context.MODE_PRIVATE)

    private fun rememberSingleApp() {
        preferences().edit().putString("source", "SINGLE_APP").putString("playback_package", TARGET_PACKAGE).commit()
    }

    private fun installLauncher(pkg: String, label: String, uid: Int = 19225, sharedUserId: String? = null) {
        val manager = shadowOf(RuntimeEnvironment.getApplication().packageManager)
        val app = ApplicationInfo().apply { packageName = pkg; nonLocalizedLabel = label; this.uid = uid }
        val activity = ActivityInfo().apply {
            packageName = pkg
            name = "$pkg.Home"
            applicationInfo = app
            exported = true
        }
        manager.installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = app
            activities = arrayOf(activity)
            this.sharedUserId = sharedUserId
        })
        val resolve = ResolveInfo().apply { activityInfo = activity }
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        manager.addResolveInfoForIntent(launcher, resolve)
        manager.addResolveInfoForIntent(Intent(launcher).setPackage(pkg), resolve)
    }

    private fun sessionStatus(activity: VoiceSetupActivity): TextView =
        VoiceSetupActivity::class.java.getDeclaredField("sessionStatus").apply { isAccessible = true }.get(activity) as TextView

    private fun button(activity: Activity, label: String): Button =
        descendants(activity.window.decorView).filterIsInstance<Button>().single { it.text.toString() == label }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun playbackPicker(activity: VoiceSetupActivity): Intent {
        // Enter the real permission route without requiring installed speech-model assets.
        VoiceSetupActivity::class.java.getDeclaredMethod("requestProjectionOrStart").apply { isAccessible = true }
            .invoke(activity)
        val shadow = shadowOf(activity)
        val picker = requireNotNull(shadow.nextStartedActivityForResult).intent
        // Robolectric records the same launch in its separate general activity queue.
        assertEquals(picker, shadow.nextStartedActivity)
        return picker
    }

    companion object {
        private const val TARGET_PACKAGE = "example.voice.fixture"
    }
}
