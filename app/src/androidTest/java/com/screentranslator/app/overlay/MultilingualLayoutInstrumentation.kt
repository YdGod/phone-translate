package com.screentranslator.app.overlay

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Bundle
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.data.LanguageCatalog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Uses the installed emulator's real font fallback/shaping and the production renderer. */
object MultilingualLayoutChecks {
    fun run(runner: Instrumentation) {
        val result = Bundle()
        try {
            val examples = mapOf(
                "zh-Hans" to "屏幕翻译设置", "zh-Hant" to "螢幕翻譯設定", "en" to "Screen translation settings",
                "ja" to "画面翻訳の設定", "ko" to "화면 번역 설정", "fr" to "Réglages de traduction à l’écran",
                "de" to "Bildschirmübersetzungseinstellungen", "es" to "Configuración de traducción",
                "it" to "Impostazioni di traduzione", "pt" to "Configurações de tradução", "nl" to "Instellingen voor schermvertaling",
                "sv" to "Inställningar för skärmöversättning", "pl" to "Ustawienia tłumaczenia ekranu",
                "tr" to "Ekran çevirisi ayarları", "vi" to "Cài đặt bản dịch màn hình", "id" to "Pengaturan terjemahan layar",
                "th" to "การตั้งค่าการแปลหน้าจอ", "ru" to "Настройки перевода экрана", "uk" to "Налаштування перекладу екрана",
                "el" to "Ρυθμίσεις μετάφρασης οθόνης", "ar" to "OpenAI 2026 إعدادات ترجمة الشاشة",
                "fa" to "تنظیمات ترجمه صفحه ۲۰۲۶", "he" to "הגדרות תרגום המסך 2026", "hi" to "स्क्रीन अनुवाद की सेटिंग"
            )
            val bitmap = Bitmap.createBitmap(1200, 1320, Bitmap.Config.ARGB_8888)
            val report = JSONArray()
            try {
                bitmap.eraseColor(Color.rgb(245, 248, 249))
                val canvas = Canvas(bitmap)
                val title = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.DKGRAY; textSize = 22f }
                canvas.drawText("Android device fonts / production paragraph renderer", 24f, 30f, title)
                LanguageCatalog.targets.forEachIndexed { index, language ->
                    val x = 24 + (index % 2) * 600
                    val y = 60 + (index / 2) * 104
                    val target = examples.getValue(language.tag)
                    val block = ScreenText("Source screen translation heading", Rect(x, y + 22, x + 548, y + 78),
                        Color.BLACK, Color.WHITE, 24f, target, targetLanguageTag = language.tag)
                    val prepared = TranslatedTextBlock.prepare(block, CapturePlacement(1f, 0f, 0f))!!
                    check(prepared.layout.text.toString() == target) { "Changed content: ${language.tag}" }
                    check(prepared.layout.paint.textScaleX == 1f && prepared.layout.paint.letterSpacing == 0f)
                    check(prepared.inkBounds.width() <= prepared.width + .1f && prepared.inkBounds.height() <= prepared.height + .1f)
                    val missing = target.codePoints().toArray().filter(Character::isLetter).distinct().filter {
                        !prepared.layout.paint.hasGlyph(String(Character.toChars(it)))
                    }
                    check(missing.isEmpty()) { "Missing letters for ${language.tag}: $missing" }
                    canvas.drawText(language.tag, x.toFloat(), y + 13f, title)
                    prepared.draw(canvas, Paint(Paint.ANTI_ALIAS_FLAG))
                    report.put(JSONObject().put("language", language.tag).put("textSize", prepared.layout.paint.textSize)
                        .put("lines", prepared.layout.lineCount).put("inkWidth", prepared.inkBounds.width())
                        .put("inkHeight", prepared.inkBounds.height()).put("missingLetters", missing.size))
                }
                val dir = runner.targetContext.getExternalFilesDir(null) ?: runner.targetContext.filesDir
                File(dir, "multilingual-device-preview.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                File(dir, "multilingual-device-report.json").writeText(report.toString(2))
                result.putInt("languages", report.length())
                result.putString("artifacts", dir.absolutePath)
            } finally { bitmap.recycle() }
            runner.finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("error", error.stackTraceToString())
            runner.finish(Activity.RESULT_CANCELED, result)
        }
    }
}
