package com.screentranslator.app.overlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.text.Layout
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.TextAlignment
import com.screentranslator.app.core.TextGeometry
import com.screentranslator.app.core.TextSurface
import com.screentranslator.app.core.RenderingStatus
import com.screentranslator.app.data.LanguageCatalog
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.text.Normalizer

/** Tests supplied translation text using native Android shaping; no OCR or remote API is mocked as working. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MultiLanguageLayoutTest {
    private data class Target(val tag: String, val label: String, val paragraph: String)
    private val targets = listOf(
        Target("zh-Hans", "设置", "选择屏幕上显示的语言，并查看翻译结果。"),
        Target("zh-Hant", "設定", "選擇畫面上顯示的語言，並查看翻譯結果。"),
        Target("en", "Settings", "Choose the display language and review the translated results."),
        Target("ja", "設定", "画面の表示言語を選び、翻訳結果を確認してください。"),
        Target("ko", "설정", "화면에 표시할 언어를 선택하고 번역 결과를 확인하세요."),
        Target("fr", "Paramètres", "Choisissez la langue d’affichage et vérifiez les résultats traduits."),
        Target("de", "Einstellungen", "Wählen Sie die Anzeigesprache und prüfen Sie die übersetzten Ergebnisse."),
        Target("es", "Configuración", "Seleccione el idioma de la pantalla y revise los resultados traducidos."),
        Target("it", "Impostazioni", "Scegli la lingua dello schermo e controlla i risultati tradotti."),
        Target("pt", "Configurações", "Escolha o idioma da tela e confira os resultados traduzidos."),
        Target("nl", "Instellingen", "Kies de schermtaal en bekijk de vertaalde resultaten."),
        Target("sv", "Inställningar", "Välj skärmspråk och granska de översatta resultaten."),
        Target("tr", "Ayarlar", "Ekran dilini seçin ve çevrilmiş sonuçları gözden geçirin."),
        Target("pl", "Ustawienia", "Wybierz język ekranu i sprawdź przetłumaczone wyniki."),
        Target("vi", "Cài đặt", "Chọn ngôn ngữ hiển thị và kiểm tra kết quả đã dịch."),
        Target("id", "Pengaturan", "Pilih bahasa tampilan dan periksa hasil terjemahan."),
        Target("th", "การตั้งค่า", "เลือกภาษาที่แสดงบนหน้าจอและตรวจสอบผลการแปล"),
        Target("ru", "Настройки", "Выберите язык экрана и проверьте результаты перевода."),
        Target("uk", "Налаштування", "Виберіть мову екрана та перевірте результати перекладу."),
        Target("el", "Ρυθμίσεις", "Επιλέξτε τη γλώσσα οθόνης και ελέγξτε τα μεταφρασμένα αποτελέσματα."),
        Target("ar", "الإعدادات", "اختر لغة الشاشة وراجع نتائج الترجمة."),
        Target("fa", "تنظیمات", "زبان نمایش را انتخاب کنید و نتیجهٔ ترجمه را بررسی کنید."),
        Target("he", "הגדרות", "בחרו את שפת התצוגה ובדקו את תוצאות התרגום."),
        Target("hi", "सेटिंग", "स्क्रीन की भाषा चुनें और अनुवाद के परिणाम देखें।")
    )
    private val placement = CapturePlacement(1f, 0f, 0f)

    @Test fun everyListedTargetAcrossFourSourceScriptsKeepsNaturalGlyphDimensions() {
        assertEquals("every selectable target must be represented in the shaping matrix",
            LanguageCatalog.targets.map { it.tag }.toSet(), targets.map { it.tag }.toSet())
        data class Source(val text: String, val width: Int, val height: Int, val lines: Int)
        val sources = listOf(
            Source("Display settings", 300, 34, 1),
            Source("显示设置", 420, 34, 1),
            Source("画面の表示\n設定", 300, 72, 2),
            Source("화면 표시\n설정", 420, 72, 2)
        )
        for (target in targets) {
            var reference: Rect? = null
            for (source in sources) {
                val block = block(target.label, target.tag, source.width, source.height, 20f, source.lines, source.text)
                assertCompleteAndContained(block, target.label)
                val bitmap = render(block)
                try {
                    val ink = inkBounds(bitmap)
                    assertTrue("${target.tag}: label should remain visible and readable: $ink", ink.height() >= 8)
                    assertTrue("${target.tag}: short label must leave whitespace", ink.width() < block.width - 10)
                    reference?.let {
                        assertEquals("${source.text} -> ${target.tag}: wider/multiline source must not stretch width", it.width().toFloat(), ink.width().toFloat(), 3f)
                        assertEquals("${source.text} -> ${target.tag}: source block height must not inflate glyph height", it.height().toFloat(), ink.height().toFloat(), 3f)
                    }
                    reference = ink
                } finally { bitmap.recycle() }
            }
        }
    }

    @Test fun expandingTranslationsStayReadableOrPreserveTheOriginalUntilMoreSpaceIsAvailable() {
        var compactDisplayed = 0
        for (target in targets) {
            val original = source(target.paragraph, target.tag, 180, 64, 22f, 2)
            val compact = assertDisplayedComplete(original)
            if (compact != null) {
                compactDisplayed++
                assertTrue("${target.tag}: longer text should wrap", compact.layout.lineCount >= 2)
            }
            // A cramped original is no reason to permit microtext. A confirmed larger
            // safe bubble must still display every language completely and naturally.
            val expanded = original.copy(surface = TextSurface(Rect(20, 20, 380, 200), emptyList()))
            val prepared = requireNotNull(assertDisplayedComplete(expanded)) { "${target.tag}: expanded readable paragraph was rejected" }
            assertCompleteAndContained(prepared, target.paragraph)
            val bitmap = render(prepared)
            try { assertInkInside(inkBounds(bitmap), prepared) } finally { bitmap.recycle() }
        }
        assertTrue("The readability policy must not simply suppress every compact paragraph", compactDisplayed > 0)
    }

    @Test fun longGermanCompoundAndThaiWithoutSpacesWrapWithoutDroppingCodepoints() {
        val examples = listOf(
            "de" to "Donaudampfschifffahrtsgesellschaftskapitän",
            "th" to "เปลี่ยนภาษาที่แสดงบนหน้าจอและตรวจสอบผลการแปลทั้งหมด"
        )
        for ((tag, text) in examples) {
            val original = source(text, tag, 116, 72, 24f, 2)
            assertDisplayedComplete(original)?.let { compact ->
                assertTrue("$tag requires natural line breaking", compact.layout.lineCount >= 2)
            }
            val expanded = original.copy(surface = TextSurface(Rect(20, 20, 250, 190), emptyList()))
            val prepared = requireNotNull(assertDisplayedComplete(expanded)) { "$tag: readable safe region must fit the complete word/paragraph" }
            assertCompleteAndContained(prepared, text)
            assertTrue("$tag requires natural line breaking", prepared.layout.lineCount >= 2)
            val bitmap = render(prepared)
            try { assertInkInside(inkBounds(bitmap), prepared) } finally { bitmap.recycle() }
        }
    }

    @Test fun nfcAndNfdAccentsKeepTheirMeaningAndNearlyIdenticalVisualDimensions() {
        for ((tag, composed) in listOf("fr" to "Écran résumé", "vi" to "Tiếng Việt hiển thị")) {
            val decomposed = Normalizer.normalize(composed, Normalizer.Form.NFD)
            val a = block(composed, tag, 400, 70, 22f)
            val b = block(decomposed, tag, 400, 70, 22f)
            assertCompleteAndContained(a, composed)
            assertCompleteAndContained(b, decomposed)
            val first = render(a)
            val second = render(b)
            try {
                val left = inkBounds(first)
                val right = inkBounds(second)
                assertEquals("$tag: decomposed accents must not change the optical font size", left.height().toFloat(), right.height().toFloat(), 2f)
                assertEquals(left.width().toFloat(), right.width().toFloat(), 3f)
            } finally { first.recycle(); second.recycle() }
        }
    }

    @Test fun oneAccentOrEmojiDoesNotShrinkTheWholeLatinCaptionWhenThereIsVerticalSpace() {
        val plain = block("Settings", "en", 500, 80, 20f)
        val accented = block("Séttings", "fr", 500, 80, 20f)
        val emoji = block("Settings 😀", "en", 500, 80, 20f)
        for (candidate in listOf(accented, emoji)) {
            val ratio = candidate.layout.paint.textSize / plain.layout.paint.textSize
            assertTrue("extra tall fallback glyph must not reduce ordinary baseline size: $ratio", ratio in .92f..1.08f)
            assertCompleteAndContained(candidate, candidate.layout.text.toString())
        }
    }

    @Test fun latinLabelsUseAStableFontSizeRegardlessOfDescendersOrTargetLanguage() {
        val examples = listOf(
            "en" to "Settings", "pl" to "Ustawienia", "vi" to "Cài đặt",
            "en" to "Menu", "en" to "gyp", "fr" to "ÉTÉ"
        )
        val prepared = examples.map { (tag, text) ->
            block(text, tag, 800, 80, 24f).also { assertCompleteAndContained(it, text) }
        }
        val reference = prepared.first().layout.paint.textSize
        prepared.zip(examples).forEach { (candidate, example) ->
            assertEquals("${example.first}: ${example.second} must not change the baseline font size merely because its letters lack descenders",
                reference, candidate.layout.paint.textSize, .25f)
        }
    }

    @Test fun cyrillicAndGreekLabelsHaveStableFontSizeWithinTheirScript() {
        val groups = listOf(
            listOf("ru" to "Настройки", "ru" to "МЕНЮ", "ru" to "рду", "uk" to "Меню"),
            listOf("el" to "Ρυθμίσεις", "el" to "ΜΕΝΟΥ", "el" to "γρφ")
        )
        for (examples in groups) {
            val prepared = examples.map { (tag, text) ->
                block(text, tag, 800, 80, 24f).also { assertCompleteAndContained(it, text) }
            }
            val reference = prepared.first().layout.paint.textSize
            prepared.zip(examples).forEach { (candidate, example) ->
                assertEquals("${example.second}: equal source line heights need a stable script baseline",
                    reference, candidate.layout.paint.textSize, .25f)
            }
        }
    }

    @Test fun ordinaryThaiLabelsDoNotInheritAnOversizedCalibrationStack() {
        // The container deliberately leaves room for Thai vowel/tone marks. A reference
        // combining rare ascenders and descenders must not unnecessarily shrink the body.
        for (text in listOf("การตั้งค่า", "ภาษา", "หน้าจอ")) {
            val prepared = block(text, "th", 800, 80, 24f)
            assertTrue("$text: ordinary Thai baseline must not collapse to the old 18px size for a 24px source line",
                prepared.layout.paint.textSize >= 24f * .85f)
            assertCompleteAndContained(prepared, text)
            val bitmap = render(prepared)
            try { assertInkInside(inkBounds(bitmap), prepared) } finally { bitmap.recycle() }
        }
    }

    @Test fun explicitParagraphsListsAndUrlsRetainTheirCharactersAndBoundaries() {
        val texts = listOf(
            "ja" to "画面の設定\n表示言語\n\n次の段落です。",
            "en" to "Display settings\n\n• Choose a language\n• Open https://example.com/a_b?q=1",
            "zh-Hans" to "界面设置\n显示语言\n\n1. 保存\n2. 返回",
            "ar" to "إعدادات الشاشة\n\n1. OpenAI 2026\n2. اللغة"
        )
        for ((tag, text) in texts) {
            val prepared = block(text, tag, 420, 220, 22f, 4)
            assertCompleteAndContained(prepared, text)
            assertTrue(prepared.layout.lineCount >= text.count { it == '\n' } + 1)
        }
    }

    @Test fun cjkLineBreaksDoNotBecomeExtraSpacesOrLoseExplicitParagraphs() {
        for ((tag, text) in listOf("ja" to "画面の\n設定", "zh-Hant" to "顯示\n語言")) {
            val prepared = block(text, tag, 180, 90, 25f, 2)
            assertEquals(text, prepared.layout.text.toString())
            assertFalse(prepared.layout.text.contains(' '))
            assertCompleteAndContained(prepared, text)
        }
    }

    @Test fun japaneseWrappingAvoidsOpeningMarksAtLineEndsAndClosingMarksAtLineStarts() {
        val text = "「画面の設定」を確認し、表示言語を選んでください。『翻訳結果』も確認できます。"
        val original = source(text, "ja", 120, 160, 23f, 4)
        val layouts = mutableListOf<TranslatedTextBlock>()
        assertDisplayedComplete(original)?.let { layouts += it }
        // Keep the narrow width so line-boundary punctuation is still exercised.
        // More proven safe height must allow the same text without lowering its floor.
        val expanded = original.copy(surface = TextSurface(Rect(20, 20, 140, 340), emptyList()))
        val readable = requireNotNull(assertDisplayedComplete(expanded)) { "A sufficiently tall safe paragraph must retain the complete Japanese text" }
        assertTrue("This fixture must still wrap through several punctuation boundaries", readable.layout.lineCount >= 4)
        layouts += readable
        val opening = "（［｛「『【〈《"
        val closing = "、。，．）］｝」』】〉》！？"
        for (prepared in layouts) {
            assertCompleteAndContained(prepared, text)
            for (line in 0 until prepared.layout.lineCount) {
                val value = prepared.layout.text.subSequence(prepared.layout.getLineStart(line), prepared.layout.getLineEnd(line)).toString().trim()
                if (value.isEmpty()) continue
                assertFalse("Japanese closing punctuation cannot start a wrapped line: $value", value.first() in closing)
                assertFalse("Japanese opening punctuation cannot end a wrapped line: $value", value.last() in opening)
            }
        }
    }

    @Test fun rtlTargetLocaleControlsParagraphDirectionEvenWhenABrandOrNumberComesFirst() {
        for ((tag, text) in listOf(
            "ar" to "OpenAI 2026 — إعدادات الشاشة",
            "fa" to "OpenAI 2026 — تنظیمات نمایش",
            "he" to "OpenAI 2026 — הגדרות מסך"
        )) {
            val prepared = block(text, tag, 460, 74, 24f)
            assertCompleteAndContained(prepared, text)
            assertEquals("$tag should choose RTL base direction rather than the initial Latin brand", Layout.DIR_RIGHT_TO_LEFT, prepared.layout.getParagraphDirection(0))
            assertFalse(prepared.layout.isRtlCharAt(1))
            assertFalse(prepared.layout.isRtlCharAt(text.indexOf("2026") + 1))
            assertTrue(prepared.layout.isRtlCharAt(text.lastIndex))
            val bitmap = render(prepared)
            try { assertInkInside(inkBounds(bitmap), prepared) } finally { bitmap.recycle() }
        }
    }

    @Test fun unknownLocaleFallsBackToTheActualTextDirectionAndNeverCrashes() {
        for ((text, direction) in listOf("مرحبا بالعالم" to Layout.DIR_RIGHT_TO_LEFT, "Display settings" to Layout.DIR_LEFT_TO_RIGHT)) {
            val prepared = block(text, "zz-ZZ", 300, 50, 22f)
            assertCompleteAndContained(prepared, text)
            assertEquals(direction, prepared.layout.getParagraphDirection(0))
        }
    }

    @Test fun scriptSpecificFontFallbackAndPhysicalSourceAlignmentWorkTogether() {
        for ((tag, text) in listOf("ar" to "إعدادات", "he" to "הגדרות", "hi" to "भाषा", "th" to "ภาษา")) {
            val inks = TextAlignment.entries.associateWith { align ->
                val prepared = block(text, tag, 300, 60, 24f, alignment = align)
                val bitmap = render(prepared)
                try { inkBounds(bitmap) } finally { bitmap.recycle() }
            }
            assertEquals("$tag left alignment", 20f, inks.getValue(TextAlignment.START).left.toFloat(), 2f)
            assertEquals("$tag right alignment", 320f, inks.getValue(TextAlignment.END).right.toFloat(), 2f)
            assertEquals("$tag centered alignment", 170f, inks.getValue(TextAlignment.CENTER).exactCenterX(), 2f)
        }
    }

    @Test fun complexScriptsKeepTheirNativeAspectWhenRotated() {
        for ((tag, text) in listOf("ar" to "إعدادات", "hi" to "भाषा", "th" to "ภาษา", "ko" to "화면 설정")) {
            val source = source(text, tag, 280, 54, 24f).copy(geometry = TextGeometry(200f, 200f, 280f, 54f, 0f))
            val normal = TranslatedTextBlock.prepare(source, placement)!!
            val rotated = TranslatedTextBlock.prepare(source.copy(geometry = source.geometry.copy(rotationDegrees = 90f)), placement)!!
            val first = render(normal, 440, 440)
            val second = render(rotated, 440, 440)
            try {
                val a = inkBounds(first)
                val b = inkBounds(second)
                assertEquals("$tag rotated width", a.width().toFloat(), b.height().toFloat(), 3f)
                assertEquals("$tag rotated height", a.height().toFloat(), b.width().toFloat(), 3f)
            } finally { first.recycle(); second.recycle() }
        }
    }

    @Test fun writesActualMultilingualRendererPreview() {
        val width = 1400
        val rowHeight = 172
        val columns = 4
        val rows = (targets.size + columns - 1) / columns
        val bitmap = Bitmap.createBitmap(width, 82 + rows * rowHeight, Bitmap.Config.ARGB_8888)
        try {
            val surface = Color.rgb(245, 248, 250)
            bitmap.eraseColor(surface)
            val canvas = Canvas(bitmap)
            val heading = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(35, 55, 65); textSize = 27f }
            canvas.drawText("MULTILINGUAL NATURAL LAYOUT / LOCAL ANDROID RENDER", 25f, 39f, heading)
            val caption = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(90, 110, 120); textSize = 17f }
            canvas.drawText("Shared source geometry: 24px label, 17px body. Native proportions; no X/Y stretch.", 25f, 66f, caption)
            targets.forEachIndexed { index, target ->
                val x = 24 + index % columns * 345
                val y = 98 + index / columns * rowHeight
                canvas.drawText(target.tag.uppercase(), x.toFloat(), y.toFloat(), caption)
                val label = source(target.label, target.tag, 304, 35, 24f).copy(
                    bounds = Rect(x, y + 12, x + 304, y + 47),
                    geometry = TextGeometry(x + 152f, y + 29.5f, 304f, 35f, 0f), background = surface)
                val body = source(target.paragraph, target.tag, 304, 73, 17f, 3).copy(
                    bounds = Rect(x, y + 56, x + 304, y + 129),
                    geometry = TextGeometry(x + 152f, y + 92.5f, 304f, 73f, 0f), background = surface)
                val border = Paint().apply { color = Color.rgb(216, 225, 231); style = Paint.Style.STROKE }
                canvas.drawRect(RectF(label.bounds), border)
                canvas.drawRect(RectF(body.bounds), border)
                TranslatedTextBlock.prepare(label, placement)!!.draw(canvas, Paint(Paint.ANTI_ALIAS_FLAG))
                TranslatedTextBlock.prepare(body, placement)!!.draw(canvas, Paint(Paint.ANTI_ALIAS_FLAG))
            }
            val output = File("build/reports/multilingual-layout-preview.png")
            output.parentFile?.mkdirs()
            output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { bitmap.recycle() }
    }

    private fun source(text: String, tag: String, width: Int, height: Int, lineHeight: Float,
                       lines: Int = 1, original: String = "Source paragraph", alignment: TextAlignment = TextAlignment.START) =
        ScreenText(original, Rect(20, 20, 20 + width, 20 + height), Color.rgb(24, 45, 61), Color.WHITE,
            lineHeight, text, alignment = alignment, lineCount = lines, targetLanguageTag = tag)

    private fun block(text: String, tag: String, width: Int, height: Int, lineHeight: Float,
                      lines: Int = 1, original: String = "Source paragraph", alignment: TextAlignment = TextAlignment.START) =
        TranslatedTextBlock.prepare(source(text, tag, width, height, lineHeight, lines, original, alignment), placement)!!

    private fun assertDisplayedComplete(source: ScreenText): TranslatedTextBlock? {
        val originalText = source.translated
        val decision = TranslatedTextBlock.prepareWithStatus(source, placement)
        if (decision.status.isDisplayed) {
            val prepared = requireNotNull(decision.prepared)
            assertCompleteAndContained(prepared, originalText)
            val probe = android.text.TextPaint(prepared.layout.paint).apply { textSize = 64f }
            val reference = TextLayoutPolicy.profile(originalText, source.targetLanguageTag).calibrationText
            val bounds = Rect().also { probe.getTextBounds(reference, 0, reference.length, it) }
            val minimumSize = 64f * decision.minimumGlyphHeightPx / bounds.height().coerceAtLeast(1)
            assertTrue("${source.targetLanguageTag}: the complete paragraph must stay above its reading floor",
                prepared.layout.paint.textSize + .01f >= minimumSize)
            val bitmap = render(prepared)
            try { assertInkInside(inkBounds(bitmap), prepared) } finally { bitmap.recycle() }
            return prepared
        }
        fail("Every valid ${source.targetLanguageTag} translation must be displayed; got ${decision.status}")
        return null
    }

    private fun render(block: TranslatedTextBlock, width: Int = (block.centerX + block.width / 2 + 24).toInt(),
                       height: Int = (block.centerY + block.height / 2 + 24).toInt()): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        block.draw(Canvas(bitmap), Paint(Paint.ANTI_ALIAS_FLAG))
        return bitmap
    }

    private fun assertCompleteAndContained(block: TranslatedTextBlock, text: String) {
        assertEquals(text, block.layout.text.toString())
        assertEquals(text.length, block.layout.getLineEnd(block.layout.lineCount - 1))
        for (line in 0 until block.layout.lineCount) assertEquals(0, block.layout.getEllipsisCount(line))
        val ink = RectF(block.inkBounds).apply { offset(block.textOffsetX, block.textOffsetY) }
        assertTrue("unclipped glyph geometry $ink must fit ${block.width} x ${block.height}",
            ink.left >= -.1f && ink.top >= -.1f && ink.right <= block.width + .1f && ink.bottom <= block.height + .1f)
        assertEquals(1f, block.layout.paint.textScaleX, 0f)
        assertEquals(0f, block.layout.paint.letterSpacing, 0f)
    }

    private fun assertInkInside(ink: Rect, block: TranslatedTextBlock) {
        val left = block.centerX - block.width / 2
        val top = block.centerY - block.height / 2
        assertTrue("actual pixels $ink must remain in the paragraph", ink.left >= left && ink.top >= top &&
            ink.right <= left + block.width && ink.bottom <= top + block.height)
    }

    private fun inkBounds(bitmap: Bitmap): Rect {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val ink = Rect(bitmap.width, bitmap.height, -1, -1)
        pixels.forEachIndexed { index, pixel ->
            if (Color.red(pixel) < 210 && Color.green(pixel) < 210 && Color.blue(pixel) < 210) {
                val x = index % bitmap.width
                val y = index / bitmap.width
                ink.left = minOf(ink.left, x); ink.top = minOf(ink.top, y)
                ink.right = maxOf(ink.right, x + 1); ink.bottom = maxOf(ink.bottom, y + 1)
            }
        }
        assertFalse("native font shaping must produce visible glyphs", ink.isEmpty)
        return ink
    }
}

