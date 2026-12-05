package com.screentranslator.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.Spinner
import com.screentranslator.app.data.TranslationMode
import java.io.File

/** Exports the three native settings pages on a test device with demo values. */
object AppearanceGalleryChecks {
    fun run(runner: Instrumentation) {
        val context = runner.targetContext
        val flow = context.getSharedPreferences("app_flow", Context.MODE_PRIVATE)
        val hadOnboarding = flow.contains("onboarding_seen")
        val originalOnboarding = flow.getBoolean("onboarding_seen", false)
        var activity: MainActivity? = null
        val result = Bundle()
        var resultCode = Activity.RESULT_CANCELED
        try {
            flow.edit().putBoolean("onboarding_seen", true).commit()
            val current = runner.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = current
            runner.runOnMainSync {
                field<EditText>(current, "endpoint").setText("https://api.deepseek.com")
                field<EditText>(current, "secret").setText("")
                field<EditText>(current, "model").setText("deepseek-chat")
                field<Spinner>(current, "translationMode").setSelection(TranslationMode.FIREFOX.ordinal)
            }
            val output = File(context.getExternalFilesDir(null) ?: context.filesDir, "appearance-corporate")
                .apply { mkdirs() }
            val showPage = MainActivity::class.java.getDeclaredMethod("showPage", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
            for (page in 0..2) {
                runner.runOnMainSync { showPage.invoke(current, page) }
                runner.waitForIdleSync()
                lateinit var bitmap: Bitmap
                runner.runOnMainSync {
                    val view: View = current.window.decorView
                    check(view.width > 0 && view.height > 0)
                    bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    view.draw(Canvas(bitmap))
                }
                try {
                    File(output, "corporate_clean-$page.png").outputStream().use {
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                } finally { bitmap.recycle() }
            }
            result.putString("gallery", output.absolutePath)
            result.putInt("screens", 3)
            resultCode = Activity.RESULT_OK
        } catch (error: Throwable) {
            result.putString("error", error.stackTraceToString())
        } finally {
            runner.runOnMainSync { activity?.finish() }
            flow.edit().apply {
                if (hadOnboarding) putBoolean("onboarding_seen", originalOnboarding) else remove("onboarding_seen")
            }.commit()
        }
        runner.finish(resultCode, result)
    }

    @Suppress("UNCHECKED_CAST") private fun <T> field(activity: MainActivity, name: String): T =
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T
}
