package com.screentranslator.app.data

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import com.screentranslator.app.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkBackgroundSettingsTest {
    @Test fun unicodeLimitDoesNotSplitSupplementaryEmojiOrJoinedEmoji() {
        val prefix = "界".repeat(499)
        assertEquals(prefix + "🙂", limitWorkBackground(prefix + "🙂余"))
        assertEquals(prefix, limitWorkBackground(prefix + "👨‍👩‍👧‍👦"))
        assertEquals("", limitWorkBackground("🙂", 0))
    }

    @Test fun savedBackgroundIsBoundedAndCanBeClearedIndependentlyOfOtherSettings() {
        val repository = SettingsRepository(RuntimeEnvironment.getApplication())
        val kept = "背景".repeat(250)
        repository.save(AppSettings(captureAppPackage = "com.example.reader", workBackground = " \n${kept}余 "))
        val saved = repository.load()
        assertEquals(kept, saved.workBackground)
        assertEquals("com.example.reader", saved.captureAppPackage)

        repository.save(saved.copy(workBackground = " \n\t"))
        assertEquals("", repository.load().workBackground)
        assertEquals("com.example.reader", repository.load().captureAppPackage)
    }

    @Test fun editorTruncatesPastedGraphemesAndClearRefreshesRemainingCount() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("app_flow", Context.MODE_PRIVATE).edit().putBoolean("onboarding_seen", true).commit()
        SettingsRepository(app).save(AppSettings(translationMode = TranslationMode.AI))
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            val field = getView<EditText>(activity, "workBackground")
            val clear = getView<Button>(activity, "clearWorkBackground")
            val prefix = "界".repeat(499)
            field.text.append(prefix + "👨‍👩‍👧‍👦")
            assertEquals(prefix, field.text.toString())
            assertTrue("还可填写 1 字" in labels(activity.window.decorView))

            assertTrue(clear.performClick())
            assertEquals("", field.text.toString())
            assertTrue("还可填写 500 字" in labels(activity.window.decorView))
        }
    }

    private fun labels(view: View): List<String> = when (view) {
        is TextView -> listOf(view.text.toString())
        is ViewGroup -> (0 until view.childCount).flatMap { labels(view.getChildAt(it)) }
        else -> emptyList()
    }

    private inline fun <reified T : View> getView(activity: MainActivity, name: String): T = MainActivity::class.java
        .getDeclaredField(name).apply { isAccessible = true }.get(activity) as T
}
