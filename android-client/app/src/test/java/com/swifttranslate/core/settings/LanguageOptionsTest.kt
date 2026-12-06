package com.swifttranslate.core.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class LanguageOptionsTest {

    @Test
    fun `kayitli dil cifti spinner konumuna cevrilir`() {
        assertEquals(0, LanguageOptions.indexOf("fi", "tr"))
        assertEquals(1, LanguageOptions.indexOf("tr", "fi"))
        assertEquals(2, LanguageOptions.indexOf("en", "tr"))
    }

    @Test
    fun `eslesmeyen veya aralik disi degerler ilk cifti doner`() {
        assertEquals(0, LanguageOptions.indexOf(null, null))
        assertEquals(0, LanguageOptions.indexOf("de", "tr"))
        assertEquals(LanguageOptions.PRESETS.first(), LanguageOptions.resolve(-1))
        assertEquals(LanguageOptions.PRESETS.first(), LanguageOptions.resolve(99))
    }
}
