package com.swifttranslate.core.context

import com.swifttranslate.core.privacy.PrivacyRedactor

/**
 * Görünür sohbet bağlamını (son 3 mesaj) hazırlar.
 *
 * Sorumluluklar:
 *  - Aday metinleri temizler (kırpma; boş, çok kısa, çok uzun ve tekrarlı olanları atma).
 *  - Son [MAX_MESSAGES] tanesini seçer ve her birini **ayrı bir** [PrivacyRedactor]
 *    oturumuyla maskeler; bir mesajın sırları diğerine karışmaz.
 *  - Bağlam yer tutucularını `CTX_` ad alanına taşır (`{{CTX_OTP_1}}`). Böylece bağlam
 *    yer tutucuları ana metnin `{{OTP_1}}` gibi yer tutucularıyla çakışmaz; model
 *    bunları çıktıya kopyalarsa sunucunun `tokenIntegrityCheck` kontrolü isteği reddeder
 *    ve istemci hiçbir zaman bağlam yer tutucusunu gerçek bir sırla değiştirmez.
 *  - Bağlam hiçbir zaman geri yüklenmez: her maskesinin kasası iş biter bitmez
 *    `wipe()` ile sıfırlanır.
 *
 * Android'e bağımlılığı yoktur; birim testleri JVM'de çalışır. Düğüm ağacından metin
 * toplama işi `SwiftTranslateAccessibilityService` içindedir.
 */
object ConversationContext {

    /** Protokolün izin verdiği en fazla bağlam mesajı (`MAX_CONTEXT_MESSAGES`). */
    const val MAX_MESSAGES = 3

    /** Protokolün mesaj başına izin verdiği üst sınır (`MAX_CONTEXT_MESSAGE_LENGTH`). */
    const val MAX_MESSAGE_LENGTH = 1_000

    /** Toplanan aday düğüm sayısı üst sınırı (bellek ve tarama maliyeti için). */
    const val MAX_CANDIDATES = 40

    /** Bağlam yer tutucularının ad alanı. */
    const val CONTEXT_TAG_PREFIX = "CTX_"

    private const val MIN_CANDIDATE_LENGTH = 2
    private const val MAX_CANDIDATE_LENGTH = 2_000

    /** Maskelenmiş bağlam mesajı; `tags` yalnızca teşhis ve testler içindir. */
    data class Message(val maskedText: String, val tags: List<String>)

    /** Protokole doğrudan konabilecek maskelenmiş bağlam metinleri. */
    fun collect(candidates: List<String>): List<String> =
        collectDetailed(candidates).map { it.maskedText }

    /** Maskelenmiş metin + yer tutucu listesi. */
    fun collectDetailed(candidates: List<String>): List<Message> {
        val selected = candidates
            .asSequence()
            .map { it.trim() }
            .filter { it.length in MIN_CANDIDATE_LENGTH..MAX_CANDIDATE_LENGTH }
            .distinct()
            .toList()
            .takeLast(MAX_MESSAGES)

        return selected.map { candidate ->
            // Her mesaj kendi oturumunda maskelenir; kasa paylaşılmaz.
            val redactor = PrivacyRedactor(tagPrefix = CONTEXT_TAG_PREFIX)
            try {
                val result = redactor.redact(candidate)
                Message(truncate(result.maskedText), result.tags)
            } finally {
                redactor.wipe()
            }
        }
    }

    /**
     * Kırpma yalnızca **maskelenmiş** metin üzerinde yapılır: ham metin asla kesilmez,
     * böylece bir sır ikiye bölünüp düz metin olarak sızmaz. Kesim yarım kalan bir
     * `{{...}}` yer tutucusunun ortasına denk gelirse o parça atılır.
     */
    private fun truncate(masked: String): String {
        if (masked.length <= MAX_MESSAGE_LENGTH) return masked
        val cut = masked.take(MAX_MESSAGE_LENGTH)
        val lastOpen = cut.lastIndexOf("{{")
        val lastClose = cut.lastIndexOf("}}")
        val safe = if (lastOpen > lastClose) cut.substring(0, lastOpen) else cut
        return safe.trimEnd().ifEmpty { masked.take(MAX_MESSAGE_LENGTH) }
    }
}
