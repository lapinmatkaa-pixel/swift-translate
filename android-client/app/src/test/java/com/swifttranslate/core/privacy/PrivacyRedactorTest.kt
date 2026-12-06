package com.swifttranslate.core.privacy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `PrivacyRedactor` birim testleri.
 *
 * Kapsam:
 *  - IBAN (mod-97), kredi kartı (Luhn), API anahtarı, URL, @mention, OTP maskeleme.
 *  - Geçersiz checksum/Luhn değerlerinin maskelenmemesi (yanlış pozitif kontrolü).
 *  - Metinde hazır bulunan `{{...}}` dizelerinin `{{LITERAL_N}}` olarak kaçışlanması.
 *  - `restoreAndWipe()` sonrası kasadaki `CharArray`'lerin `\u0000` ile sıfırlanması.
 */
class PrivacyRedactorTest {

    private val redactor = PrivacyRedactor()

    // ------------------------------------------------------------------ IBAN

    @Test
    fun `gecerli IBAN maskelenir ve geri yuklenir`() {
        val original = "Hesap: DE89 3704 0044 0532 0130 00"
        val result = redactor.redact(original)

        assertEquals("Hesap: {{IBAN_1}}", result.maskedText)
        assertEquals(listOf("{{IBAN_1}}"), result.tags)
        assertEquals(1, result.counts[PrivacyRedactor.TagType.IBAN] ?: 0)
        assertEquals(original, redactor.restoreAndWipe(result.maskedText))
    }

    @Test
    fun `mod 97 dogrulamasini gecmeyen IBAN maskelenmez`() {
        val original = "Hesap: DE00 3704 0044 0532 0130 00"
        val result = redactor.redact(original)

        assertEquals(original, result.maskedText)
        assertTrue(result.tags.isEmpty())
    }

    // ------------------------------------------------------------------ kredi kartı

    @Test
    fun `Luhn gecen kredi karti maskelenir`() {
        val original = "Kart: 4111111111111111"
        val result = redactor.redact(original)

        assertEquals("Kart: {{CARD_1}}", result.maskedText)
        assertEquals(1, result.counts[PrivacyRedactor.TagType.CARD] ?: 0)
    }

    @Test
    fun `bosluklu kredi karti tek yer tutucuya donusur`() {
        val original = "Kart: 4111 1111 1111 1111"
        val result = redactor.redact(original)

        assertEquals("Kart: {{CARD_1}}", result.maskedText)
        assertEquals(original, redactor.restore(result.maskedText))
    }

    @Test
    fun `Luhn gecmeyen kart numarasi maskelenmez`() {
        val original = "Kart: 4111111111111112"
        val result = redactor.redact(original)

        assertEquals(original, result.maskedText)
    }

    // ------------------------------------------------------------------ API anahtarı

    @Test
    fun `sk onekli API anahtari maskelenir`() {
        val original = "Anahtar: sk-live-abcdefghijklmnop1234"
        val result = redactor.redact(original)

        assertTrue(result.maskedText.contains("{{API_KEY_1}}"))
        assertFalse(result.maskedText.contains("abcdefghijklmnop1234"))
    }

    @Test
    fun `AWS erisim anahtari maskelenir`() {
        val result = redactor.redact("Kimlik: AKIAIOSFODNN7EXAMPLE")

        assertTrue(result.maskedText.contains("{{API_KEY_1}}"))
        assertFalse(result.maskedText.contains("AKIAIOSFODNN7EXAMPLE"))
    }

    @Test
    fun `etiketli api key sadece degeri maskeler`() {
        val result = redactor.redact("ayar: api_key=abcdef0123456789abcdef")

        assertEquals("ayar: api_key={{API_KEY_1}}", result.maskedText)
    }

    // ------------------------------------------------------------------ URL

    @Test
    fun `URL maskelenir ve cumle sonu noktasi korunur`() {
        val original = "Bak: https://swifttranslate.example/yol?x=1."
        val result = redactor.redact(original)

        assertEquals("Bak: {{URL_1}}.", result.maskedText)
        assertEquals(original, redactor.restore(result.maskedText))
    }

    // ------------------------------------------------------------------ mention / e-posta

    @Test
    fun `mention maskelenir`() {
        val result = redactor.redact("Selam @ahmet_yilmaz, nasilsin?")

        assertEquals("Selam {{MENTION_1}}, nasilsin?", result.maskedText)
    }

    @Test
    fun `eposta mention olarak degil eposta olarak maskelenir`() {
        val result = redactor.redact("Bana ahmet@ornek.com yaz")

        assertEquals("Bana {{EMAIL_1}} yaz", result.maskedText)
        assertTrue(result.counts[PrivacyRedactor.TagType.MENTION] == null)
    }

    // ------------------------------------------------------------------ OTP

    @Test
    fun `4 ile 8 haneli OTP maskelenir`() {
        val result = redactor.redact("Dogrulama kodunuz: 482913")

        assertEquals("Dogrulama kodunuz: {{OTP_1}}", result.maskedText)
        assertEquals(1, result.counts[PrivacyRedactor.TagType.OTP] ?: 0)
    }

    @Test
    fun `dort haneli OTP maskelenir`() {
        val result = redactor.redact("Kod 7391")

        assertEquals("Kod {{OTP_1}}", result.maskedText)
    }

    @Test
    fun `dokuz haneli sayi OTP sayilmaz`() {
        val original = "Numara: 123456789"
        val result = redactor.redact(original)

        assertEquals(original, result.maskedText)
    }

    @Test
    fun `yil ve uc haneli sayi OTP sayilmaz`() {
        assertEquals("Yil 2024", redactor.redact("Yil 2024").maskedText)
        assertEquals("PIN 123", redactor.redact("PIN 123").maskedText)
    }

    // ------------------------------------------------------------------ LITERAL kaçışı

    @Test
    fun `metindeki hazir yer tutucu LITERAL olarak kacislanir`() {
        val original = "Sablon: {{URL_1}}"
        val result = redactor.redact(original)

        assertEquals("Sablon: {{LITERAL_1}}", result.maskedText)
        assertEquals(listOf("{{LITERAL_1}}"), result.tags)
        assertEquals(original, redactor.restore(result.maskedText))
    }

    @Test
    fun `LITERAL ile gercek OTP cakismaz`() {
        val original = "{{OTP_1}} ve 482913"
        val result = redactor.redact(original)

        assertEquals("{{LITERAL_1}} ve {{OTP_1}}", result.maskedText)
        assertEquals(original, redactor.restore(result.maskedText))
    }

    // ------------------------------------------------------------------ birden fazla sır

    @Test
    fun `tum turler birlikte maskelenir ve sayilir`() {
        val original =
            "Kart 4111111111111111, kod 482913, https://a.co, @ali, ahmet@ornek.com"
        val result = redactor.redact(original)

        assertEquals(1, result.counts[PrivacyRedactor.TagType.CARD] ?: 0)
        assertEquals(1, result.counts[PrivacyRedactor.TagType.OTP] ?: 0)
        assertEquals(1, result.counts[PrivacyRedactor.TagType.URL] ?: 0)
        assertEquals(1, result.counts[PrivacyRedactor.TagType.MENTION] ?: 0)
        assertEquals(1, result.counts[PrivacyRedactor.TagType.EMAIL] ?: 0)

        // Protokol doğrulaması: etiket listesi, metindeki yer tutucularla birebir aynı olmalı.
        assertEquals(
            PrivacyRedactor.tokensIn(result.maskedText).sorted(),
            result.tags.sorted()
        )
        assertEquals(original, redactor.restoreAndWipe(result.maskedText))
    }

    @Test
    fun `coklu sirlar birebir geri yuklenir`() {
        val original =
            "Merhaba @ali, kart 4111 1111 1111 1111, IBAN DE89 3704 0044 0532 0130 00, " +
                "kod 482913, https://ornek.com/a?b=1, e-posta ali@ornek.com"

        val restored = redactor.restoreAndWipe(redactor.redact(original).maskedText)

        assertEquals(original, restored)
    }

    // ------------------------------------------------------------------ bellek sıfırlama

    @Test
    fun `restoreAndWipe CharArray leri sifirlar`() {
        val original = "IBAN: DE89 3704 0044 0532 0130 00, kod 482913"
        val result = redactor.redact(original)

        // Sırlar henüz kasada: referansları alıp sıfırlanmayı bu diziler üzerinden doğruluyoruz.
        val arrays = redactor.vaultArraysForTest()
        assertEquals(2, arrays.size)
        assertTrue(arrays.all { it.isNotEmpty() })
        assertTrue(arrays.any { array -> array.any { ch -> ch != '\u0000' } })

        val restored = redactor.restoreAndWipe(result.maskedText)

        assertEquals(original, restored)
        assertEquals(0, redactor.vaultSize())
        assertTrue(arrays.all { array -> array.all { ch -> ch == '\u0000' } })
    }

    @Test
    fun `wipe sonrasi yer tutucular cozulemez`() {
        val result = redactor.redact("Kod 482913")
        redactor.wipe()

        assertEquals(result.maskedText, redactor.restore(result.maskedText))
        assertEquals(1, redactor.restoreReport(result.maskedText).unresolved.size)
        assertEquals(0, redactor.vaultSize())
    }

    @Test
    fun `yeni redact oturumu onceki kasayi gecersiz kilar`() {
        val first = redactor.redact("Kod 482913")
        redactor.redact("Yil 2024")

        assertEquals(first.maskedText, redactor.restore(first.maskedText))
    }

    // ------------------------------------------------------------------ sınırlar ve yardımcılar

    @Test
    fun `bos girdi reddedilir`() {
        try {
            redactor.redact("")
            throw AssertionError("Bos girdi istisna firlatmaliydi.")
        } catch (expected: IllegalArgumentException) {
            // beklenen davranış
        }
    }

    @Test
    fun `tokensIn yalnizca kanonik yer tutuculari doner`() {
        val tokens = PrivacyRedactor.tokensIn("{{OTP_1}} {{URL_2}} {{bozuk}} {{IBAN}}")

        assertEquals(listOf("{{OTP_1}}", "{{URL_2}}"), tokens)
    }
}
