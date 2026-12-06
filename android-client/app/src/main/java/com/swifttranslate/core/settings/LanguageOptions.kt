package com.swifttranslate.core.settings

/**
 * Uygulama ayarlarında ve yüzen baloncuk menüsünde sunulan hazır dil çiftleri.
 * Aynı liste iki arayüzde de kullanılır; böylece seçenekler birbirinden ayrışmaz.
 */
object LanguageOptions {

    /** `source` = kaynak dil ipucu, `target` = hedef dil (protokolde `target_lang`). */
    data class Pair(val label: String, val source: String, val target: String)

    val PRESETS: List<Pair> = listOf(
        Pair("Fince → Türkçe", "fi", "tr"),
        Pair("Türkçe → Fince", "tr", "fi"),
        Pair("İngilizce → Türkçe", "en", "tr"),
        Pair("Türkçe → İngilizce", "tr", "en")
    )

    /** Spinner konumu; aralık dışındaki değerlerde ilk çift kullanılır. */
    fun resolve(index: Int): Pair = PRESETS.getOrElse(index) { PRESETS.first() }

    /** Kayıtlı dil çiftine karşılık gelen spinner konumu; eşleşme yoksa 0. */
    fun indexOf(source: String?, target: String?): Int =
        PRESETS.indexOfFirst { it.source == source && it.target == target }.coerceAtLeast(0)
}
