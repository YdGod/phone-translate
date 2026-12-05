package com.screentranslator.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.EditText
import com.screentranslator.app.ui.AppAppearance
import java.io.File

/** Export the real native settings views with synthetic configuration, never a user's credentials. */
object AppearanceGalleryChecks {
    fun run(runner: Instrumentation, onlyGhibli: Boolean = false, onlyCorporate: Boolean = false) {
        val context = runner.targetContext
        val originalTheme = AppAppearance.load(context)
        val requestedIds = when {
            onlyCorporate -> setOf("corporate_clean")
            onlyGhibli -> setOf("ghibli")
            else -> setOf("neo_brutalist", "vaporwave")
        }
        val galleryThemes = AppAppearance.all.filter { it.id in requestedIds }
        val flow = context.getSharedPreferences("app_flow", Context.MODE_PRIVATE)
        val hadOnboarding = flow.contains("onboarding_seen")
        val originalOnboarding = flow.getBoolean("onboarding_seen", false)
        var activity: MainActivity? = null
        val images = mutableListOf<Bitmap>()
        val homeImages = mutableListOf<Bitmap>()
        val result = Bundle()
        var resultCode = Activity.RESULT_CANCELED
        try {
            check(galleryThemes.size == requestedIds.size) { "All requested StyleKit-inspired themes must be present" }
            flow.edit().putBoolean("onboarding_seen", true).commit()
            activity = runner.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            runner.waitForIdleSync()
            val current = activity
            runner.runOnMainSync {
                field<EditText>(current, "endpoint").setText("https://api.deepseek.com")
                field<EditText>(current, "secret").setText("")
                field<EditText>(current, "model").setText("deepseek-chat")
                MainActivity::class.java.getDeclaredMethod("refreshSessionState").apply { isAccessible = true }.invoke(current)
            }
            val output = File(context.getExternalFilesDir(null) ?: context.filesDir,
                when { onlyCorporate -> "appearance-corporate"; onlyGhibli -> "appearance-ghibli"; else -> "appearance-gallery" }).apply { mkdirs() }
            for (theme in galleryThemes) {
                runner.runOnMainSync {
                    invoke(current, "applyAppearance", String::class.java, theme.id)
                }
                for (page in 0..2) {
                    runner.runOnMainSync { invoke(current, "showPage", Int::class.javaPrimitiveType!!, page) }
                    runner.waitForIdleSync()
                    SystemClock.sleep(180)
                    lateinit var bitmap: Bitmap
                    runner.runOnMainSync {
                        val view = current.window.decorView
                        check(view.width > 0 && view.height > 0)
                        bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                        view.draw(Canvas(bitmap))
                    }
                    images += bitmap
                    if (page == 0) homeImages += bitmap
                    File(output, "${theme.id}-$page.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
            }
            val previewWidth = 420
            val previewHeight = (homeImages.first().height.toFloat() / homeImages.first().width * previewWidth).toInt()
            val gallery = Bitmap.createBitmap((previewWidth + 16) * galleryThemes.size + 16, previewHeight + 100, Bitmap.Config.ARGB_8888)
            try {
                gallery.eraseColor(Color.rgb(230, 233, 238))
                val canvas = Canvas(gallery)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(35, 45, 60); textSize = 25f }
                for ((index, source) in homeImages.withIndex()) {
                    val x = 16 + index * (previewWidth + 16)
                    canvas.drawText(galleryThemes[index].name, x.toFloat(), 38f, paint)
                    canvas.drawBitmap(source, null, android.graphics.Rect(x, 56, x + previewWidth, 56 + previewHeight),
                        Paint(Paint.FILTER_BITMAP_FLAG))
                }
                File(output, when { onlyCorporate -> "corporate-preview.png"; onlyGhibli -> "ghibli-preview.png"; else -> "two-styles.png" })
                    .outputStream().use { gallery.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } finally { gallery.recycle() }
            result.putString("gallery", output.absolutePath)
            result.putInt("screens", images.size)
            resultCode = Activity.RESULT_OK
        } catch (error: Throwable) {
            result.putString("error", error.stackTraceToString())
        } finally {
            runner.runOnMainSync { activity?.finish() }
            AppAppearance.save(context, originalTheme.id)
            flow.edit().apply {
                if (hadOnboarding) putBoolean("onboarding_seen", originalOnboarding) else remove("onboarding_seen")
            }.commit()
            images.forEach { it.recycle() }
        }
        runner.finish(resultCode, result)
    }

    private fun invoke(activity: MainActivity, method: String, type: Class<*>, argument: Any) =
        MainActivity::class.java.getDeclaredMethod(method, type).apply { isAccessible = true }.invoke(activity, argument)
    @Suppress("UNCHECKED_CAST") private fun <T> field(activity: MainActivity, name: String): T =
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T
}
