package com.screentranslator.app.data

import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class LanguageCatalogTest {
    @Test fun originalSettingsKeepTheSameLanguageIdentityAfterUpgrade() {
        assertEquals(listOf("简体中文", "繁體中文", "English", "日本語", "한국어"),
            LanguageCatalog.targets.take(5).map { it.label })
        assertEquals("zh-Hans", LanguageCatalog.tagFor("简体中文"))
        assertEquals("zh-Hant", LanguageCatalog.tagFor("繁體中文"))
    }
    @Test fun everySelectableTargetHasAUniqueUsableLocale() {
        assertEquals(24, LanguageCatalog.targets.size)
        assertEquals(24, LanguageCatalog.targets.map { it.label }.distinct().size)
        assertEquals(24, LanguageCatalog.targets.map { it.tag }.distinct().size)
        LanguageCatalog.targets.forEach {
            assertTrue(it.label.length <= 80)
            assertTrue(Locale.forLanguageTag(it.tag).language.isNotBlank())
        }
    }
    @Test fun unrecognizedSavedLanguageIsPreservedInsteadOfSilentlyChangingToChinese() {
        val custom = "Dansk"
        val labels = LanguageCatalog.labelsIncluding(custom)
        assertTrue(custom in labels)
        assertEquals(custom, labels[labels.indexOf(custom)])
        assertEquals("", LanguageCatalog.tagFor(custom))
        assertEquals(24, LanguageCatalog.labelsIncluding("English").size)
        assertEquals(24, LanguageCatalog.labelsIncluding("").size)
    }
}
