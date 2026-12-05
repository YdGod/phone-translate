package com.screentranslator.app

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import com.screentranslator.app.data.AppSettings
import com.screentranslator.app.data.SettingsRepository
import com.screentranslator.app.data.TranslationMode
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import org.robolectric.shadows.ShadowSettings

/** Exercises real Android widget construction and the complete Activity startup lifecycle. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34, 35])
@LooperMode(LooperMode.Mode.PAUSED)
class MainActivityStartupTest {
    @Before fun cleanInstall() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("app_flow", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowSettings.setCanDrawOverlays(false)
    }

    @Test fun freshInstallOpensSettingsWithoutCredentialsOrPermissions() {
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            val views = descendants(activity.window.decorView).toList()
            assertTrue(views.filterIsInstance<TextView>().any { it.text.toString() == "随屏翻" })
            assertTrue(views.filterIsInstance<EditText>().any { it.text.toString() == "https://api.deepseek.com" })
            assertTrue(views.filterIsInstance<TextView>().any { it.text.toString().contains("API Key") })
        }
    }

    @Test fun returningToSettingsAfterBackgroundDoesNotCrash() {
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            controller.setup().pause().stop().start().resume().visible()
            assertTrue(MainActivity.isSettingsVisible)
        }
    }

    @Test fun offlineModeUsesItsOwnServiceControlsAndPreservesAiSettings() {
        val app = RuntimeEnvironment.getApplication()
        ShadowSettings.setCanDrawOverlays(true)
        val repository = SettingsRepository(app)
        repository.save(AppSettings(model = "saved-ai-model", translationMode = TranslationMode.AI))
        repository.save(AppSettings(translationMode = TranslationMode.FIREFOX, ocrScript = "japanese"))
        val saved = repository.load()
        assertEquals(TranslationMode.FIREFOX, saved.translationMode)
        assertEquals("japanese", saved.ocrScript)
        assertEquals("saved-ai-model", saved.model)

        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            val views = descendants(activity.window.decorView).toList()
            assertTrue(views.filterIsInstance<TextView>().any { it.text.toString() == "开始时将引导开启随屏翻无障碍服务。" })
            val mode = views.filterIsInstance<Spinner>().single { it.adapter.getItem(0) == "AI 翻译" }
            assertEquals("轻量离线 · Firefox", mode.selectedItem)
            views.filterIsInstance<TextView>().single { it.contentDescription == "服务页面" }.performClick()
            assertTrue(views.filterIsInstance<TextView>().single { it.text.toString().contains("已内置日语") }.isShown)
            assertFalse(views.filterIsInstance<TextView>().single { it.text.toString() == "下载模型" }.isShown)
            assertFalse(views.filterIsInstance<EditText>().single { it.text.toString() == "saved-ai-model" }.isShown)
            val validate = MainActivity::class.java.getDeclaredMethod("validate", AppSettings::class.java,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            assertEquals(true, validate.invoke(activity, saved, true, true))
            assertEquals(false, validate.invoke(activity, saved.copy(translationMode = TranslationMode.AI), true, true))
            assertEquals(false, validate.invoke(activity, saved.copy(translationMode = TranslationMode.HUNYUAN), true, true))
        }
    }

    @Test fun skippingFirstPermissionGuideKeepsConfigurationAvailableAndDoesNotCapture() {
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            shadowOf(Looper.getMainLooper()).idle()
            val guide = ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull(guide)
            guide.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            assertFalse(activity.isFinishing)
            assertTrue(descendants(activity.window.decorView).filterIsInstance<EditText>().all { it.isEnabled })
            assertNull(shadowOf(activity).nextStartedActivity)
            assertTrue(shadowOf(activity).allStartedServices.isEmpty())
            invokeLeaveHint(activity)
            assertTrue(shadowOf(activity).allStartedServices.isEmpty())
        }
    }

    @Test fun permissionGuideNeedsNoApiKeyAndHomeStartsOnlyStandbyBubble() {
        ShadowSettings.setCanDrawOverlays(true)
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            shadowOf(Looper.getMainLooper()).idle()
            val permission = shadowOf(activity).lastRequestedPermission
            assertNotNull(permission)
            activity.onRequestPermissionsResult(permission.requestCode,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS), intArrayOf(PackageManager.PERMISSION_DENIED))
            assertTrue(BubbleService.isEnabled(activity))
            assertTrue(shadowOf(activity).allStartedServices.isEmpty())
            invokeLeaveHint(activity)
            val starts = shadowOf(activity).allStartedServices
            assertEquals(1, starts.size)
            assertEquals(BubbleService::class.java.name, starts.single().component?.className)
            assertEquals(BubbleService.ACTION_SHOW, starts.single().action)
        }
    }

    @Test fun explicitExitDisablesBubbleAndDoesNotRestartItOnLeave() {
        ShadowSettings.setCanDrawOverlays(true)
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("app_flow", Context.MODE_PRIVATE).edit()
            .putBoolean("onboarding_seen", true).putBoolean("bubble_enabled", true).commit()
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            val texts = descendants(activity.window.decorView).filterIsInstance<TextView>().toList()
            val exit = texts.firstOrNull { it.text.toString() == "关闭悬浮球并完全退出" }
            assertNotNull("Exit button must exist; visible labels: ${texts.map { it.text.toString() }}", exit)
            exit!!.performClick()
            assertTrue(activity.isFinishing)
            assertFalse(BubbleService.isEnabled(activity))
            invokeLeaveHint(activity)
            assertTrue(shadowOf(activity).allStartedServices.isEmpty())
        }
    }

    @Test fun translationAccessGuideRequiresUserActionAndOpensSystemAccessibilitySettings() {
        RuntimeEnvironment.getApplication().getSharedPreferences("app_flow", Context.MODE_PRIVATE)
            .edit().putBoolean("onboarding_seen", true).commit()
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            MainActivity::class.java.getDeclaredMethod("explainCapture").apply { isAccessible = true }.invoke(activity)
            val guide = ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(shadowOf(guide).message.toString().contains("不会自动点击"))
            assertTrue(shadowOf(activity).allStartedServices.isEmpty())
            assertNull(shadowOf(activity).nextStartedActivity)
            guide.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS, shadowOf(activity).nextStartedActivity.action)
            assertTrue(shadowOf(activity).allStartedServices.isEmpty())
        }
    }

    @Test fun cancellingAccessGuideDoesNotStartCapture() {
        RuntimeEnvironment.getApplication().getSharedPreferences("app_flow", Context.MODE_PRIVATE)
            .edit().putBoolean("onboarding_seen", true).commit()
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            MainActivity::class.java.getDeclaredMethod("explainCapture").apply { isAccessible = true }.invoke(activity)
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            assertTrue(shadowOf(activity).allStartedServices.isEmpty())
            assertNull(shadowOf(activity).nextStartedActivity)
        }
    }

    private fun invokeLeaveHint(activity: MainActivity) {
        MainActivity::class.java.getDeclaredMethod("onUserLeaveHint").apply { isAccessible = true }.invoke(activity)
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
}
