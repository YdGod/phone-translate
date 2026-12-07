package com.screentranslator.app.voice

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.media.AudioAttributes
import android.media.projection.MediaProjection
import android.os.Process
import java.lang.reflect.Proxy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoiceAudioCaptureTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val packageId = "example.playback"
    private val uid = 10211

    @Test fun resolvesAVisibleLauncherPackageToItsInstalledUid() {
        installPackage(packageId, uid)
        assertEquals(VoicePlaybackTarget(packageId, uid, "Playback App"),
            resolveVoicePlaybackTarget(context, packageId, hasConsent = true))
    }

    @Test fun absentTargetRetainsMicrophoneOrFullPlayback() {
        assertNull(resolveVoicePlaybackTarget(context, null, hasConsent = false))
        assertNull(resolveVoicePlaybackTarget(context, null, hasConsent = true))
        assertNull(voicePlaybackConfiguration(null, null))
    }

    @Test fun specifiedTargetNeverFallsBackWhenInvalid() {
        installPackage(packageId, uid)
        installPackage("example.hidden", 10212, launcher = false)
        installPackage("example.shared", 10213, sharedUser = "example.shared.user")
        installPackage("example.ownuid", Process.myUid())
        assertThrows(IllegalStateException::class.java) { resolveVoicePlaybackTarget(context, packageId, false) }
        for (invalid in listOf("", "example.missing", "example.hidden", "example.shared", "example.ownuid", context.packageName)) {
            assertThrows(invalid, IllegalStateException::class.java) { resolveVoicePlaybackTarget(context, invalid, true) }
        }
        assertThrows(IllegalArgumentException::class.java) { voicePlaybackConfiguration(null, uid) }
    }

    @Test fun theAndroidConfigurationUsesOnlyMatchingUidForSingleAppMode() {
        val projection = audioProjection()
        val single = checkNotNull(voicePlaybackConfiguration(projection, uid))
        val full = checkNotNull(voicePlaybackConfiguration(projection, null))
        assertArrayEquals(intArrayOf(uid), single.matchingUids)
        assertArrayEquals(intArrayOf(), single.excludeUids)
        assertArrayEquals(intArrayOf(), full.matchingUids)
        assertArrayEquals(intArrayOf(Process.myUid()), full.excludeUids)
        val usages = setOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN)
        assertEquals(usages, single.matchingUsages.toSet())
        assertEquals(usages, full.matchingUsages.toSet())
        assertThrows(IllegalArgumentException::class.java) { voicePlaybackConfiguration(projection, Process.myUid()) }
    }

    @Suppress("DEPRECATION")
    private fun installPackage(name: String, uid: Int, launcher: Boolean = true, sharedUser: String? = null) {
        val app = ApplicationInfo().apply {
            packageName = name
            this.uid = uid
            enabled = true
            nonLocalizedLabel = "Playback App"
        }
        val activity = ActivityInfo().apply {
            packageName = name
            this.name = "$name.MainActivity"
            applicationInfo = app
            enabled = true
            exported = true
        }
        val manager = shadowOf(context.packageManager)
        manager.installPackage(PackageInfo().apply {
            packageName = name
            applicationInfo = app
            sharedUserId = sharedUser
            activities = arrayOf(activity)
        })
        if (launcher) manager.addResolveInfoForIntent(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(name),
            ResolveInfo().apply { activityInfo = activity },
        )
    }

    // The real Android builder checks its projection's binder for audio support. The rest of the
    // policy construction is exercised as-is, without a device, system consent UI, or audio input.
    private fun audioProjection(): MediaProjection {
        val projection = Shadow.newInstanceOf(MediaProjection::class.java)
        val field = MediaProjection::class.java.getDeclaredField("mImpl").apply { isAccessible = true }
        val binder = Proxy.newProxyInstance(field.type.classLoader, arrayOf(field.type)) { _, method, _ ->
            if (method.name == "canProjectAudio") true else null
        }
        field.set(projection, binder)
        return projection
    }
}
