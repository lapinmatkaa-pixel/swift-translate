package com.swifttranslate.core.translate

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.swifttranslate.core.privacy.PrivacyRedactor

/**
 * Cihaz üzerinde çalışan çeviri motoru (Google ML Kit).
 *
 * Akış:
 *  1. Metin `PrivacyRedactor` ile RAM'de maskelenir (API anahtarı, IBAN, kart, URL,
 *     e-posta, @mention, OTP). Cihazdan hiçbir yere metin gitmez; yine de model
 *     girdisi maskelenmiş olur.
 *  2. Kaynak dil `auto` ise ML Kit `language-id` ile algılanır.
 *  3. Hedef dil paketi yoksa `downloadModelIfNeeded` ile sessizce indirilir.
 *  4. Çeviri döndüğünde yer tutucuların hepsi korunmuşsa `restoreAndWipe()` ile
 *     sırlar geri konur; korunmamışsa çeviri uygulanmaz ve kasa silinir.
 *
 * Tüm geri çağırmalar ana iş parçacığında gelir (ML Kit varsayılanı).
 */
object TranslateEngine {

    data class Language(val code: String, val label: String)

    val TURKISH = Language(TranslateLanguage.TURKISH, "Türkçe")
    val FINNISH = Language(TranslateLanguage.FINNISH, "Fince")
    val ENGLISH = Language(TranslateLanguage.ENGLISH, "İngilizce")

    /** Ana ekranda tek dokunuşla indirilebilen çevrimdışı paketler. */
    val ALL: List<Language> = listOf(TURKISH, FINNISH, ENGLISH)

    fun byCode(code: String?): Language? = ALL.firstOrNull { it.code == code }

    sealed class Result {
        data class Success(val text: String) : Result()
        data class Failure(val message: String) : Result()
    }

    private val modelManager by lazy { RemoteModelManager.getInstance() }

    /** Dil paketi cihazda hazır mı? */
    fun isModelDownloaded(code: String, onResult: (Boolean) -> Unit) {
        if (TranslateLanguage.fromLanguageTag(code) == null) {
            onResult(false)
            return
        }
        modelManager.getDownloadedModels(TranslateRemoteModel::class.java)
            .addOnSuccessListener { models -> onResult(models.any { it.language == code }) }
            .addOnFailureListener { onResult(false) }
    }

    /** Dil paketini indirir; zaten varsa hemen `true` döner. */
    fun downloadModel(code: String, onResult: (Boolean) -> Unit) {
        if (TranslateLanguage.fromLanguageTag(code) == null) {
            onResult(false)
            return
        }
        val model = TranslateRemoteModel.Builder(code).build()
        val conditions = DownloadConditions.Builder().build()
        modelManager.download(model, conditions)
            .addOnSuccessListener { onResult(true) }
            .addOnFailureListener { onResult(false) }
    }

    /**
     * Metni maskeler, dil paketini gerekiyorsa indirir ve cihazda çevirir.
     *
     * @param sourceCode iki harfli kaynak dil; `null`/`"auto"` ise otomatik algılanır.
     * @param targetCode iki harfli hedef dil (ör. `tr`, `fi`, `en`).
     */
    fun translate(
        text: String,
        sourceCode: String?,
        targetCode: String,
        onResult: (Result) -> Unit
    ) {
        if (text.isBlank()) {
            onResult(Result.Failure("Çevrilecek metin boş."))
            return
        }
        if (TranslateLanguage.fromLanguageTag(targetCode) == null) {
            onResult(Result.Failure("Desteklenmeyen hedef dil."))
            return
        }

        val redactor = PrivacyRedactor()
        val redaction = try {
            redactor.redact(text)
        } catch (t: Throwable) {
            redactor.wipe()
            onResult(Result.Failure("Metin maskelenemedi."))
            return
        }

        val masked = redaction.maskedText
        val explicitSource = sourceCode?.takeIf { it.isNotBlank() && it != AUTO }

        if (explicitSource == targetCode) {
            redactor.wipe()
            onResult(Result.Success(text))
            return
        }

        if (explicitSource != null) {
            translateMasked(masked, explicitSource, targetCode, redaction, redactor, onResult)
            return
        }

        detectLanguage(masked) { detected ->
            val source = detected ?: FALLBACK_SOURCE
            if (source == targetCode) {
                redactor.wipe()
                onResult(Result.Success(text))
            } else {
                translateMasked(masked, source, targetCode, redaction, redactor, onResult)
            }
        }
    }

    private fun detectLanguage(text: String, onDetected: (String?) -> Unit) {
        LanguageIdentification.getClient()
            .identifyLanguage(text)
            .addOnSuccessListener { code ->
                onDetected(if (code == UNDETERMINED) null else TranslateLanguage.fromLanguageTag(code))
            }
            .addOnFailureListener { onDetected(null) }
    }

    private fun translateMasked(
        masked: String,
        sourceCode: String,
        targetCode: String,
        redaction: PrivacyRedactor.RedactionResult,
        redactor: PrivacyRedactor,
        onResult: (Result) -> Unit
    ) {
        if (TranslateLanguage.fromLanguageTag(sourceCode) == null) {
            redactor.wipe()
            onResult(Result.Failure("Desteklenmeyen kaynak dil."))
            return
        }

        val options = TranslatorOptions.Builder()
            .setSourceLanguage(sourceCode)
            .setTargetLanguage(targetCode)
            .build()
        val translator = Translation.getClient(options)
        val conditions = DownloadConditions.Builder().build()

        translator.downloadModelIfNeeded(conditions)
            .addOnSuccessListener {
                translator.translate(masked)
                    .addOnSuccessListener { translated ->
                        finish(translated, redaction, redactor, translator, onResult)
                    }
                    .addOnFailureListener {
                        translator.close()
                        redactor.wipe()
                        onResult(Result.Failure("Çeviri başarısız."))
                    }
            }
            .addOnFailureListener {
                translator.close()
                redactor.wipe()
                onResult(Result.Failure("Dil paketi indirilemedi. İnternet bağlantısını kontrol edin."))
            }
    }

    private fun finish(
        translated: String,
        redaction: PrivacyRedactor.RedactionResult,
        redactor: PrivacyRedactor,
        translator: com.google.mlkit.nl.translate.Translator,
        onResult: (Result) -> Unit
    ) {
        translator.close()
        if (translated.isBlank()) {
            redactor.wipe()
            onResult(Result.Failure("Çeviri boş döndü."))
            return
        }
        // Model bir yer tutucuyu düşürdüyse sırlar yanlış yere yazılmasın.
        if (!redaction.tags.all { translated.contains(it) }) {
            redactor.wipe()
            onResult(Result.Failure("Yer tutucular korunamadı; metin değiştirilmedi."))
            return
        }
        onResult(Result.Success(redactor.restoreAndWipe(translated)))
    }

    private const val AUTO = "auto"
    private const val UNDETERMINED = "und"
    private const val FALLBACK_SOURCE = TranslateLanguage.ENGLISH
}
