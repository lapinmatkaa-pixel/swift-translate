package com.swifttranslate.core.privacy

import java.util.EnumMap
import java.util.Locale

/**
 * SwiftTranslate gizlilik çekirdeği.
 *
 * Sorumluluklar:
 *  - Kullanıcı metnindeki hassas değerleri (API anahtarı, IBAN, kredi kartı, URL, e-posta,
 *    @mention ve 4-8 haneli OTP) bulmak.
 *  - Bulunan her değeri RAM'de tutulan bir kasaya (vault) yazıp metinde `{{TAG_N}}`
 *    yer tutucusuyla değiştirmek.
 *  - Çeviri döndükten sonra `restore()` / `restoreAndWipe()` ile yer tutucuları gerçek
 *    değerlerle geri koymak.
 *
 * Güvenlik notları:
 *  - Düz metin asla diske yazılmaz, log'a basılmaz, Analytics/Bundle ile dışarı çıkmaz.
 *  - Kasada `String` değil `CharArray` tutulur; `wipe()` dizileri `\u0000` ile doldurup
 *    referansları bırakır. JVM'de ara `String` kopyaları GC'ye bırakılır; bu yüzden
 *    `redact()` çıktısı dışında metni uzun süre elde tutmayın.
 *  - Aynı anda tek oturum desteklenir: her `redact()` çağrısı önceki oturumun kasasını
 *    temizler ve numaralandırmayı sıfırlar. Böylece `{{IBAN_1}}` her zaman kararlı kalır.
 *  - Metnin içinde zaten `{{...}}` biçiminde bir dize varsa (saldırgan enjeksiyonu), o da
 *    `{{LITERAL_N}}` olarak maskelenir; çeviriden sonra birebir geri konur. Böylece modelin
 *    ürettiği sahte bir yer tutucu, kasadaki bir sırrı yanlış yere taşıyamaz.
 */
class PrivacyRedactor(
    private val maxInputLength: Int = MAX_INPUT_LENGTH,
    /**
     * Yer tutucu ad alanı. Boş bırakılırsa kanonik `{{TAG_N}}` biçimi kullanılır.
     *
     * Bağlam mesajları `CTX_` önekiyle maskelenir (`{{CTX_OTP_1}}`): böylece bağlam
     * yer tutucuları ana metnin `{{OTP_1}}` gibi yer tutucularıyla asla çakışmaz,
     * model bunları çıktıya kopyalarsa sunucunun `tokenIntegrityCheck` kontrolüne
     * takılır ve istemci tarafında gerçek bir sırla değiştirilmez.
     */
    private val tagPrefix: String = ""
) {

    init {
        require(tagPrefix.isEmpty() || TAG_PREFIX.matches(tagPrefix)) {
            "tagPrefix büyük harflerle yazılmalı ve alt çizgiyle bitmelidir (ör. CTX_)."
        }
    }

    /** Maskeleme etiketleri. Etiket metni protokolde sabittir: `{{TAG_N}}`. */
    enum class TagType { LITERAL, API_KEY, IBAN, CARD, URL, EMAIL, MENTION, OTP }

    /** `redact()` sonucu. `tags`, buluta gönderilen yer tutucu listesidir. */
    data class RedactionResult(
        val maskedText: String,
        val tags: List<String>,
        val counts: Map<TagType, Int>,
        val truncated: Boolean
    ) {
        val hasTokens: Boolean get() = tags.isNotEmpty()
    }

    /** `restore()` sonucu; `unresolved` bu oturumda karşılığı olmayan yer tutuculardır. */
    data class RestoreReport(val text: String, val unresolved: List<String>)

    private class Rule(
        val type: TagType,
        val priority: Int,
        val pattern: Regex,
        val group: Int = 0,
        val accept: (raw: String, text: String, range: IntRange) -> Boolean = { _, _, _ -> true }
    )

    private data class Hit(val start: Int, val end: Int, val type: TagType, val raw: String, val priority: Int)

    private val lock = Any()
    private val vault = LinkedHashMap<String, CharArray>(16)
    private val counters = EnumMap<TagType, Int>(TagType::class.java)
    private var sessionId: Long = 0L
    private var sessionOpen = false

    private val rules: List<Rule> = listOf(
        // 0) Metinde hazır bulunan yer tutucular: enjeksiyonu etkisizleştirmek için ilk sırada.
        Rule(TagType.LITERAL, 0, Regex("""\{\{[^{}\n]{1,64}\}\}""")),

        // 1) URL (şema zorunlu veya www. ile başlayan).
        Rule(TagType.URL, 10, Regex("""(?i)\b(?:https?://|wss?://|ftp://|www\.)[^\s<>"'`]+""")),

        // 2) E-posta.
        Rule(
            TagType.EMAIL, 20,
            Regex("""(?i)(?<![\w.%+\-])[A-Z0-9._%+\-]{1,64}@[A-Z0-9.\-]{1,190}\.[A-Z]{2,24}\b""")
        ),

        // 3) Bilinen API anahtarı biçimleri.
        Rule(TagType.API_KEY, 30, Regex("""\bsk-(?:live_|test_)?[A-Za-z0-9_\-]{16,}\b""")),
        Rule(TagType.API_KEY, 30, Regex("""\bAKIA[0-9A-Z]{16}\b""")),
        Rule(TagType.API_KEY, 30, Regex("""\bAIza[0-9A-Za-z_\-]{35}\b""")),
        Rule(TagType.API_KEY, 30, Regex("""\bgh[pousr]_[A-Za-z0-9]{20,}\b""")),
        Rule(TagType.API_KEY, 30, Regex("""\bxox[abprs]-[A-Za-z0-9\-]{10,}\b""")),
        Rule(TagType.API_KEY, 30, Regex("""\beyJ[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}\b""")),

        // 4) "api_key: xxx" / "Bearer xxx" gibi etiketli sırlar: yalnızca değer maskelenir.
        Rule(
            TagType.API_KEY, 32,
            Regex(
                """(?i)\b(?:api[_\- ]?key|access[_\- ]?token|auth[_\- ]?token|client[_\- ]?secret|secret[_\- ]?key|bearer)\b\s*[:=]?\s*["']?([A-Za-z0-9_\-.\/+=]{16,})"""
            ),
            group = 1
        ),

        // 5) IBAN (mod-97 doğrulamalı).
        Rule(
            TagType.IBAN, 40,
            Regex("""\b[A-Z]{2}\d{2}(?:[ ]?[A-Z0-9]{4}){2,7}(?:[ ]?[A-Z0-9]{1,4})?\b"""),
            accept = { raw, _, _ -> passesIban(raw) }
        ),

        // 6) Kredi kartı (Luhn doğrulamalı, 13-19 hane, boşluk/tire ayraçlı).
        Rule(
            TagType.CARD, 50,
            Regex("""\b\d(?:[ \-]?\d){12,18}\b"""),
            accept = { raw, _, _ -> passesLuhn(raw) }
        ),

        // 7) Discord/matrix tarzı açısal mention ve klasik @kullanici.
        Rule(TagType.MENTION, 55, Regex("""<@!?\d{15,25}>""")),
        Rule(TagType.MENTION, 60, Regex("""(?<![\w@.])@[A-Za-z0-9_](?:[A-Za-z0-9_.]{0,30}[A-Za-z0-9_])?""")),

        // 8) OTP: tek başına duran 4-8 haneli sayı (yıl/fiyat/oran/uzun sayı hariç).
        Rule(
            TagType.OTP, 70,
            // Cümle sonu virgül/nokta eşleşmeyi engellemez; ayırıcı kararı looksLikeOtp'ye aittir.
            Regex("""(?<![\dA-Za-z.,/:\-])\b\d{4,8}\b(?!\d|%|\-\d)"""),
            accept = { raw, text, range -> looksLikeOtp(raw, text, range) }
        )
    )

    /**
     * Metni maskeler. Dönen `maskedText` buluta gönderilebilir; `tags` alanı protokolde
     * `tokens` olarak taşınır ve sunucu bu listeyi doğrular.
     *
     * @throws IllegalArgumentException girdi boşsa.
     */
    fun redact(input: String): RedactionResult {
        require(input.isNotEmpty()) { "Maskelenecek metin boş olamaz." }
        val truncated = input.length > maxInputLength
        val text = if (truncated) input.substring(0, maxInputLength) else input

        synchronized(lock) {
            beginSessionLocked()
            val hits = collectHits(text)
            if (hits.isEmpty()) {
                return RedactionResult(text, emptyList(), emptyMap(), truncated)
            }

            val out = StringBuilder(text.length + hits.size * 8)
            val tags = ArrayList<String>(hits.size)
            val counts = LinkedHashMap<TagType, Int>()
            var cursor = 0

            for (hit in hits) {
                out.append(text, cursor, hit.start)
                val index = (counters[hit.type] ?: 0) + 1
                counters[hit.type] = index
                val tag = tagFor(hit.type, index)
                // Dizi kopyası kasaya girer; `hit.raw` geçici string'i GC'ye bırakılır.
                vault[tag] = hit.raw.toCharArray()
                tags.add(tag)
                counts[hit.type] = (counts[hit.type] ?: 0) + 1
                out.append(tag)
                cursor = hit.end + 1
            }
            out.append(text, cursor, text.length)

            return RedactionResult(out.toString(), tags, counts, truncated)
        }
    }

    /** Yer tutucuları geri koyar; kasa korunur (tekrar restore edilebilir). */
    fun restore(masked: String): String = restoreReport(masked).text

    /** Yer tutucuları geri koyar ve çözülemeyenleri raporlar. */
    fun restoreReport(masked: String): RestoreReport {
        synchronized(lock) {
            val out = StringBuilder(masked.length)
            val unresolved = ArrayList<String>(0)
            var cursor = 0

            for (match in TOKEN_REGEX.findAll(masked)) {
                out.append(masked, cursor, match.range.first)
                val tag = match.value
                val secret = vault[tag]
                if (secret == null) {
                    out.append(tag)
                    unresolved.add(tag)
                } else {
                    out.append(secret)
                }
                cursor = match.range.last + 1
            }
            out.append(masked, cursor, masked.length)
            return RestoreReport(out.toString(), unresolved)
        }
    }

    /**
     * Çevrilmiş metni geri yükler ve ardından kasayı sıfırlayarak siler.
     * Bu çağrıdan sonra aynı oturum için `restore()` yapılamaz (bilinçli tasarım).
     */
    fun restoreAndWipe(masked: String): String {
        return try {
            restore(masked)
        } finally {
            wipe()
        }
    }

    /** Kasadaki tüm sırları sıfırlar. Servis kapanırken / ekran kilitlenirken çağrılmalıdır. */
    fun wipe() {
        synchronized(lock) {
            for (secret in vault.values) {
                secret.fill('\u0000')
            }
            vault.clear()
            counters.clear()
            sessionOpen = false
        }
    }

    /** Kasadaki aktif yer tutucu sayısı (teşhis amaçlı; sır içermez). */
    fun vaultSize(): Int = synchronized(lock) { vault.size }

    /** Aktif oturum kimliği (yalnızca sayaç; sır içermez). */
    fun currentSessionId(): Long = synchronized(lock) { sessionId }

    /**
     * Yalnızca birim testleri için: kasadaki dizilerin canlı referansları.
     * Sır içeriği döndürdüğü için üretim kodunda ASLA çağrılmamalıdır.
     * Testler bu referanslar üzerinden `restoreAndWipe()` sonrası `\u0000`
     * sıfırlamasını doğrular.
     */
    internal fun vaultArraysForTest(): List<CharArray> = synchronized(lock) { vault.values.toList() }

    private fun beginSessionLocked() {
        for (secret in vault.values) {
            secret.fill('\u0000')
        }
        vault.clear()
        counters.clear()
        sessionOpen = true
        sessionId += 1
    }

    private fun collectHits(text: String): List<Hit> {
        val raw = ArrayList<Hit>(8)
        for (rule in rules) {
            for (match in rule.pattern.findAll(text)) {
                val group = match.groups[rule.group] ?: continue
                if (group.range.isEmpty()) continue

                var start = group.range.first
                var end = group.range.last
                if (rule.type == TagType.URL) {
                    // Cümle sonu noktalama işaretleri URL'ye dahil edilmez.
                    while (end > start && text[end] in URL_TRAILING) end--
                }
                if (end < start) continue

                val value = text.substring(start, end + 1)
                if (!rule.accept(value, text, start..end)) continue
                raw.add(Hit(start, end, rule.type, value, rule.priority))
            }
        }

        raw.sortWith(
            compareBy<Hit> { it.start }
                .thenBy { it.priority }
                .thenByDescending { it.end - it.start }
        )

        // Çakışan eşleşmeleri ele: öncelik sırasına göre ilk kabul edilen aralık kazanır.
        val accepted = ArrayList<Hit>(raw.size)
        var cursor = -1
        for (hit in raw) {
            if (hit.start <= cursor) continue
            accepted.add(hit)
            cursor = hit.end
        }
        return accepted
    }

    private fun tagFor(type: TagType, index: Int): String = "{{$tagPrefix${type.name}_$index}}"

    // ---------------------------------------------------------------- doğrulayıcılar

    private fun passesLuhn(raw: String): Boolean {
        val digits = raw.filter { it.isDigit() }
        if (digits.length !in 13..19) return false
        if (digits.all { it == digits[0] }) return false

        var sum = 0
        var double = false
        for (i in digits.length - 1 downTo 0) {
            var value = digits[i] - '0'
            if (double) {
                value *= 2
                if (value > 9) value -= 9
            }
            sum += value
            double = !double
        }
        return sum % 10 == 0
    }

    private fun passesIban(raw: String): Boolean {
        val compact = raw.filterNot { it == ' ' || it == '-' }.uppercase(Locale.ROOT)
        if (compact.length !in 15..34) return false
        if (!compact[0].isLetter() || !compact[1].isLetter()) return false
        if (!compact[2].isDigit() || !compact[3].isDigit()) return false
        if (!compact.all { it.isDigit() || it in 'A'..'Z' }) return false

        // ISO 13616: ilk 4 karakteri sona taşı, harfleri 10..35'e çevir, mod 97 == 1.
        val rearranged = compact.substring(4) + compact.substring(0, 4)
        var remainder = 0
        for (ch in rearranged) {
            val value = if (ch.isDigit()) ch - '0' else ch - 'A' + 10
            remainder = if (value >= 10) {
                (remainder * 100 + value) % 97
            } else {
                (remainder * 10 + value) % 97
            }
        }
        return remainder == 1
    }

    private fun looksLikeOtp(raw: String, text: String, range: IntRange): Boolean {
        if (raw.length !in OTP_MIN_DIGITS..OTP_MAX_DIGITS) return false
        val value = raw.toIntOrNull() ?: return false
        if (value in 1900..2099) return false // yıl

        // Öncesinde para birimi / ondalık / uzun rakam dizisi varsa OTP sayma.
        var index = range.first - 1
        var inspected = 0
        while (index >= 0 && inspected < 2) {
            val ch = text[index]
            if (ch.isDigit()) return false
            if (ch in CURRENCY_CHARS) return false
            index -= 1
            inspected += 1
        }

        val afterIndex = range.last + 1
        val after = if (afterIndex in text.indices) text[afterIndex] else null
        if (after != null) {
            if (after.isDigit()) return false
            if (after == '%') return false
            // Yalnızca ondalık/binlik ayırıcıyı ele: "1.234" / "1,5".
            // Cümle sonu virgül/nokta ("kod 482913, ...") OTP'yi engellemez.
            if (after == ',' || after == '.') {
                val nextIndex = afterIndex + 1
                val next = if (nextIndex in text.indices) text[nextIndex] else null
                if (next != null && next.isDigit()) return false
            }
        }
        return true
    }

    companion object {
        const val MAX_INPUT_LENGTH = 8_000
        const val OTP_MIN_DIGITS = 4
        const val OTP_MAX_DIGITS = 8

        /** Protokoldeki kanonik yer tutucu biçimi. Sunucu tarafı da aynı deseni kullanır. */
        val TOKEN_REGEX = Regex("""\{\{([A-Z][A-Z0-9_]*)_(\d{1,3})\}\}""")

        /** Ad alanı öneki: büyük harf/rakam/alt çizgi, alt çizgiyle biter. */
        private val TAG_PREFIX = Regex("[A-Z][A-Z0-9_]*_")

        private const val URL_TRAILING = ".,;:!?)]}\"'»”’"
        private val CURRENCY_CHARS = setOf('$', '€', '₺', '£', '¥', '%')

        /** Verilen metindeki tüm yer tutucuları döner (sıralı, tekrarsız). */
        fun tokensIn(text: String): List<String> =
            TOKEN_REGEX.findAll(text).map { it.value }.distinct().sorted().toList()

        /** Metin hâlâ çözülmemiş yer tutucu içeriyor mu? */
        fun containsToken(text: String): Boolean = TOKEN_REGEX.containsMatchIn(text)
    }
}
