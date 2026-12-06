package com.screentranslator.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.widget.TextView
import com.screentranslator.app.voice.SpeechLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class VoiceSetupActivityTest {
    @Before fun rememberPlaybackSource() {
        RuntimeEnvironment.getApplication().getSharedPreferences("voice_setup", Context.MODE_PRIVATE)
            .edit().clear().putString("source", "PLAYBACK").commit()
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

            val status = VoiceSetupActivity::class.java.getDeclaredField("sessionStatus").apply { isAccessible = true }
                .get(activity) as TextView
            assertTrue("未能启动" in status.text.toString())
            assertFalse(activity.isFinishing)
        }
    }

    private fun playbackPicker(activity: VoiceSetupActivity): Intent {
        // Enter the real permission route without requiring installed speech-model assets.
        VoiceSetupActivity::class.java.getDeclaredMethod("requestProjectionOrStart").apply { isAccessible = true }
            .invoke(activity)
        return requireNotNull(shadowOf(activity).nextStartedActivityForResult).intent
    }
}
