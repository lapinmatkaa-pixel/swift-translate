package com.swifttranslate.core.context

import com.swifttranslate.core.privacy.PrivacyRedactor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `ConversationContext` birim testleri.
 *
 * Kapsam:
 *  - Son 3 mesajın seçilmesi, sıranın korunması.
 *  - Her mesajın ayrı ayrı maskelenmesi ve `CTX_` ad alanının kullanılması.
 *  - Bağlam yer tutucularının ana metin yer tutucularıyla çakışmaması.
 *  - Kırpma ve çok uzun/boş adayların elenmesi.
 */
class ConversationContextTest {

    @Test
    fun `son uc mesaj secilir ve sira korunur`() {
        val messages = ConversationContext.collect(listOf("bir", "iki", "uc", "dort", "bes"))

        assertEquals(listOf("uc", "dort", "bes"), messages)
    }

    @Test
    fun `bos ve tek karakterli adaylar atilir`() {
        val messages = ConversationContext.collect(listOf("", "   ", "a", "tamam", "\n"))

        assertEquals(listOf("tamam"), messages)
    }

    @Test
    fun `tekrarli mesajlar bir kez alinir`() {
        val messages = ConversationContext.collect(listOf("selam", "selam", "nasilsin"))

        assertEquals(listOf("selam", "nasilsin"), messages)
    }

    @Test
    fun `her mesaj ayri ayri maskelenir`() {
        val messages = ConversationContext.collectDetailed(
            listOf("Kart 4111111111111111", "Kod 482913")
        )

        assertEquals(2, messages.size)
        assertEquals("Kart {{CTX_CARD_1}}", messages[0].maskedText)
        assertEquals("Kod {{CTX_OTP_1}}", messages[1].maskedText)
        assertEquals(listOf("{{CTX_CARD_1}}"), messages[0].tags)
        assertTrue(messages.none { it.maskedText.contains("4111111111111111") })
        assertTrue(messages.none { it.maskedText.contains("482913") })
    }

    @Test
    fun `baglam yer tutuculari ana metinle cakismaz`() {
        val main = PrivacyRedactor().redact("Kart 4111111111111111")
        val context = ConversationContext.collect(listOf("Kart 4111111111111111"))

        assertEquals("Kart {{CARD_1}}", main.maskedText)
        assertEquals("Kart {{CTX_CARD_1}}", context.single())

        // Sunucu token doğrulaması yalnızca ana metni görür; kümeler kesişmez.
        val contextTokens = PrivacyRedactor.tokensIn(context.single())
        assertTrue(contextTokens.isNotEmpty())
        assertFalse(contextTokens.any { it in main.tags })
    }

    @Test
    fun `1000 karakteri asan mesaj kirpilir`() {
        val long = "a".repeat(1_500)

        val messages = ConversationContext.collect(listOf(long))

        assertEquals(1, messages.size)
        assertTrue(messages.single().length <= ConversationContext.MAX_MESSAGE_LENGTH)
    }

    @Test
    fun `cok uzun ham dugumler baglama alinmaz`() {
        val tooLong = "b".repeat(2_500)

        assertTrue(ConversationContext.collect(listOf(tooLong)).isEmpty())
    }

    @Test
    fun `kirpma yarim kalan yer tutucuyu birakmaz`() {
        // 900 karakter + kart numarası + dolgu: kesim yer tutucunun içine denk gelir.
        val text = "x".repeat(995) + " 4111111111111111 " + "y".repeat(200)

        val messages = ConversationContext.collect(listOf(text))

        assertEquals(1, messages.size)
        val masked = messages.single()
        assertTrue(masked.length <= ConversationContext.MAX_MESSAGE_LENGTH)
        // Maskelenmiş metinde yarım bir "{{" parçası kalmamalı.
        assertTrue(masked.lastIndexOf("{{") <= masked.lastIndexOf("}}"))
        assertFalse(masked.contains("4111111111111111"))
    }
}
