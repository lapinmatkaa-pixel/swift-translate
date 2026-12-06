package com.swifttranslate.service

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.swifttranslate.BuildConfig
import com.swifttranslate.core.context.ConversationContext
import com.swifttranslate.core.privacy.PrivacyRedactor
import com.swifttranslate.network.SwiftTranslateSocket
import java.util.ArrayDeque
import java.util.concurrent.Executors

/**
 * SwiftTranslate erişilebilirlik servisi.
 *
 * Akış:
 *  1. Yalnızca beyaz listedeki paketlerden gelen olaylar dinlenir (WhatsApp, Instagram,
 *     Telegram, Messenger, Discord).
 *  2. Odaklanan düzenlenebilir alan takip edilir. `isPassword` (ve şifre/OTP/PIN izleri)
 *     taşıyan alanlar **hiç okunmaz**, kaynak olarak da kullanılmaz.
 *  3. Kullanıcı çeviri komutunu verdiğinde (uygulamadaki düğme, yüzen baloncuk veya
 *     bildirim/komut yayını) alandaki metin `PrivacyRedactor` ile RAM'de maskelenir.
 *  4. Aynı penceredeki görünür son 3 mesaj bağlam olarak toplanır; her biri ayrı bir
 *     `PrivacyRedactor` oturumuyla (`CTX_` ad alanı) maskelenir. Ham mesaj metni
 *     hiçbir zaman dışarı çıkmaz.
 *  5. Maskelenmiş metin + yer tutucu listesi + maskelenmiş bağlam WebSocket üzerinden
 *     buluta gönderilir.
 *  6. Dönen çeviri yerel olarak geri yüklenir (`restoreAndWipe`) ve `ACTION_SET_TEXT`
 *     ile aynı alana yazılır. Orijinal metin, sınırlı süreyle "geri al" için saklanır.
 *
 * Gizlilik sınırları:
 *  - Mesaj balonları yalnızca **bağlam** için okunur ve yalnızca maskelenmiş halleri
 *    buluta gider; baloncuklar hiçbir zaman değiştirilmez.
 *  - Düz metin hiçbir yere yazılmaz; ekran görüntüsü/OCR yapılmaz.
 *  - `onDestroy`/`onUnbind` sırasında kasa ve bağlam redaktörleri sıfırlanır.
 */
class SwiftTranslateAccessibilityService : AccessibilityService() {

    private data class FieldTarget(val packageName: String, val viewId: String?)

    private data class UndoRecord(
        val packageName: String,
        val viewId: String?,
        val original: CharArray
    ) {
        fun wipe() = original.fill('\u0000')
    }

    /** Seçili metin varsa yalnızca o aralık çevrilir; geri kalanı aynen korunur. */
    private data class TextRange(val prefix: String, val selected: String, val suffix: String) {
        fun compose(translated: String): String = prefix + translated + suffix
    }

    private val redactor = PrivacyRedactor()

    private val main = Handler(Looper.getMainLooper())

    private val networkExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "swift-translate-network").apply { isDaemon = true }
    }

    private val prefs by lazy { sharedPrefs(applicationContext) }

    private var socket: SwiftTranslateSocket? = null
    private var socketEndpoint: String? = null

    private var trackedField: FieldTarget? = null
    private var undoRecord: UndoRecord? = null
    private var translationInFlight = false

    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_TRANSLATE -> translateFocusedField()
                ACTION_UNDO -> undoLastTranslation()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        registerCommandReceiver()
        Log.i(TAG, "SwiftTranslate erişilebilirlik servisi hazır.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val current = event ?: return
        val packageName = current.packageName?.toString() ?: return
        if (packageName !in SUPPORTED_PACKAGES) return

        when (current.eventType) {
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> trackEditableField(packageName)
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "Erişilebilirlik geri bildirimi kesildi.")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        shutdown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ komutlar

    /**
     * Odaklı giriş alanındaki metni (veya seçili aralığı) maskeler, çevirir ve alana
     * geri yazar.
     *
     * @param sourceLangOverride yüzen baloncuktan gelen dil ipucu; `null` ise kayıtlı
     *   tercih (varsayılan `auto`) kullanılır.
     * @param targetLangOverride yüzen baloncuktan gelen hedef dil; `null` ise kayıtlı
     *   tercih kullanılır.
     */
    fun translateFocusedField(
        sourceLangOverride: String? = null,
        targetLangOverride: String? = null
    ) {
        if (translationInFlight) {
            toast("Çeviri zaten sürüyor.")
            return
        }

        val active = activeSupportedRoot() ?: run {
            toast("Desteklenen bir uygulama penceresi bulunamadı.")
            return
        }
        val root = active.first
        val packageName = active.second

        val node = findEditableField(root) ?: run {
            toast("Çevrilecek bir giriş alanı bulunamadı.")
            return
        }
        if (isSensitive(node)) {
            // Kesin kural: şifre/OTP/PIN alanları hiçbir koşulda okunmaz.
            toast("Güvenli alanlar çevrilmez.")
            return
        }

        val rawText = node.text?.toString()?.takeIf { it.isNotBlank() } ?: run {
            toast("Giriş alanı boş.")
            return
        }

        // Seçim varsa yalnızca seçili aralık çevrilir, çevresi korunur.
        val range = selectionOf(node, rawText)
        val target = FieldTarget(packageName, node.viewIdResourceName)
        trackedField = target

        // Bağlam: görünür son 3 mesaj, her biri ayrı ayrı maskelenir.
        val context = runCatching { collectConversationContext(root, rawText) }
            .getOrElse {
                Log.w(TAG, "Bağlam toplanamadı: ${it.javaClass.simpleName}")
                emptyList()
            }

        translationInFlight = true
        val redaction = runCatching { redactor.redact(range.selected) }.getOrElse {
            translationInFlight = false
            toast("Metin maskelenemedi.")
            return
        }

        val original = rawText.toCharArray()
        val request = SwiftTranslateSocket.TranslateRequest(
            text = redaction.maskedText,
            tokens = redaction.tags,
            sourceLang = sourceLangOverride
                ?: prefs.getString(KEY_SOURCE_LANG, "auto").orEmpty().ifBlank { "auto" },
            targetLang = targetLangOverride
                ?: prefs.getString(KEY_TARGET_LANG, null)
                ?: java.util.Locale.getDefault().language.ifBlank { "en" },
            mode = MODE_CHAT_OUTGOING,
            contextMessages = context
        )

        val client = runCatching { obtainSocket() }.getOrElse {
            redactor.wipe()
            original.fill('\u0000')
            translationInFlight = false
            toast("Sunucu adresi geçersiz.")
            return
        }

        networkExecutor.execute {
            client.translate(
                request,
                onOutcome = { outcome ->
                    main.post {
                        if (!translationInFlight) {
                            // Servis kapatıldı veya istek iptal edildi: bayat yanıtı yazma.
                            redactor.wipe()
                            return@post
                        }
                        try {
                            if (!outcome.tokenIntegrityOk) {
                                redactor.wipe()
                                toast("Yer tutucu bütünlüğü doğrulanamadı; metin değiştirilmedi.")
                                return@post
                            }
                            // Sırlar yalnızca cihazda geri konur, sonra kasa sıfırlanır.
                            val restored = redactor.restoreAndWipe(outcome.text)
                            applyTranslation(target, restored, original, range)
                        } catch (t: Throwable) {
                            redactor.wipe()
                            Log.w(TAG, "Çeviri uygulanamadı: ${t.javaClass.simpleName}")
                            toast("Çeviri uygulanamadı.")
                        } finally {
                            translationInFlight = false
                        }
                    }
                },
                onFailure = { failure ->
                    main.post {
                        redactor.wipe()
                        original.fill('\u0000')
                        translationInFlight = false
                        Log.w(TAG, "Çeviri hatası: ${failure.code}")
                        toast("Çeviri hatası: ${failure.message}")
                    }
                }
            )
        }
    }

    /** Son çeviriyi orijinal metne döndürür. */
    fun undoLastTranslation() {
        val record = undoRecord ?: run {
            toast("Geri alınacak çeviri yok.")
            return
        }
        undoRecord = null

        val active = activeSupportedRoot()
        val node = active?.first?.let { findEditableField(it) }
        val restored = String(record.original)
        record.wipe()

        if (node == null || active.second != record.packageName) {
            toast("Geri alınacak alan bulunamadı.")
            return
        }

        val applied = setText(node, restored)
        toast(if (applied) "Orijinal metin geri yüklendi." else "Geri alma başarısız.")
    }

    // ------------------------------------------------------------------ bağlam

    /**
     * Etkin penceredeki görünür, salt okunur metin düğümlerini (mesaj balonlarını)
     * toplar ve son 3 tanesini [ConversationContext] ile tek tek maskeler.
     *
     * Şifre/OTP izli düğümler, düzenlenebilir alanlar ve çevrilen metnin kendisi
     * bağlama alınmaz. Düğüm nesneleri tutulmaz; yalnızca metin kopyası kullanılır.
     */
    private fun collectConversationContext(
        root: AccessibilityNodeInfo,
        exclude: String
    ): List<String> {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val candidates = ArrayList<String>(16)
        var visited = 0

        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val node = queue.removeFirst()
            visited += 1

            val text = node.text?.toString()?.trim()
            if (text != null &&
                text.length >= MIN_CONTEXT_TEXT_LENGTH &&
                text != exclude &&
                node.isVisibleToUser &&
                !node.isEditable &&
                !isSensitive(node)
            ) {
                candidates.add(text)
                if (candidates.size > ConversationContext.MAX_CANDIDATES) {
                    candidates.removeAt(0)
                }
            }

            for (index in 0 until node.childCount) {
                node.getChild(index)?.let { queue.add(it) }
            }
        }

        return ConversationContext.collect(candidates)
    }

    // ------------------------------------------------------------------ alan takibi

    private fun trackEditableField(packageName: String) {
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != packageName) return

        val node = findEditableField(root) ?: return
        val viewId = node.viewIdResourceName
        trackedField = FieldTarget(packageName, viewId)
        // Node nesnesi havuzdan gelir; referans tutmuyoruz, yalnızca kimlik saklıyoruz.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            @Suppress("DEPRECATION")
            node.recycle()
        }
    }

    private fun findEditableField(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)

        // viewId eşleşmesini tercih et; yoksa odaklı düzenlenebilir alana düş.
        var focusedFallback: AccessibilityNodeInfo? = null
        var firstEditable: AccessibilityNodeInfo? = null
        var visited = 0

        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val node = queue.removeFirst()
            visited += 1

            if (isEditableField(node) && !isSensitive(node)) {
                if (trackedField?.viewId != null && node.viewIdResourceName == trackedField?.viewId) {
                    return node
                }
                if (node.isFocused && focusedFallback == null) focusedFallback = node
                if (firstEditable == null) firstEditable = node
            }

            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                queue.add(child)
            }
        }
        return focusedFallback ?: firstEditable
    }

    private fun isEditableField(node: AccessibilityNodeInfo): Boolean {
        // Bazı uygulamalar özel EditText sınıfları kullanır; düzenlenebilirlik yeterlidir.
        return node.isEditable
    }

    /**
     * Şifre/OTP/PIN alanı mı? Kendisi ve en fazla 8 atası kontrol edilir.
     * Bu kontrol hem okuma hem yazma öncesinde yapılır.
     */
    private fun isSensitive(node: AccessibilityNodeInfo): Boolean {
        var cursor: AccessibilityNodeInfo? = node
        var depth = 0

        while (cursor != null && depth < MAX_PARENT_DEPTH) {
            if (cursor.isPassword) return true

            val className = cursor.className?.toString().orEmpty()
            if (className.contains("Password", ignoreCase = true) ||
                className.contains("Secure", ignoreCase = true)
            ) return true

            val viewId = cursor.viewIdResourceName.orEmpty()
            if (SENSITIVE_ID_HINTS.any { viewId.contains(it, ignoreCase = true) }) return true

            val hint = cursor.hintText?.toString().orEmpty()
            if (SENSITIVE_TEXT_HINTS.any { hint.contains(it, ignoreCase = true) }) return true

            cursor = cursor.parent
            depth += 1
        }
        return false
    }

    /** iPhone ve bazı Android sürümlerinde etkin pencere bizim overlay'imiz olabilir. */
    private fun activeSupportedRoot(): Pair<AccessibilityNodeInfo, String>? {
        val active = rootInActiveWindow
        val activePackage = active?.packageName?.toString()
        if (active != null && activePackage != null && activePackage in SUPPORTED_PACKAGES) {
            return active to activePackage
        }

        for (window in windows) {
            val root = window.root ?: continue
            val packageName = root.packageName?.toString() ?: continue
            if (packageName in SUPPORTED_PACKAGES) return root to packageName
        }
        return null
    }

    /** Odaklı alandaki seçimi çözer; seçim yoksa tüm metin döner. */
    private fun selectionOf(node: AccessibilityNodeInfo, text: String): TextRange {
        val start = node.textSelectionStart
        val end = node.textSelectionEnd
        if (start < 0 || end <= start || end > text.length) return TextRange("", text, "")

        val selected = text.substring(start, end)
        if (selected.isBlank()) return TextRange("", text, "")
        return TextRange(text.substring(0, start), selected, text.substring(end))
    }

    // ------------------------------------------------------------------ yazma

    private fun applyTranslation(
        target: FieldTarget,
        translated: String,
        original: CharArray,
        range: TextRange
    ) {
        // Overlay penceremiz odaklanabilir hale gelse bile doğru sohbet penceresini bul.
        val active = activeSupportedRoot()
        if (active == null || active.second != target.packageName) {
            original.fill('\u0000')
            toast("Hedef pencere değişti; çeviri yazılmadı.")
            return
        }

        val node = findEditableField(active.first)
        if (node == null || isSensitive(node)) {
            original.fill('\u0000')
            toast("Hedef alan artık kullanılamıyor.")
            return
        }

        if (!setText(node, range.compose(translated))) {
            original.fill('\u0000')
            toast("Metin yazılamadı.")
            return
        }

        undoRecord?.wipe()
        undoRecord = UndoRecord(target.packageName, target.viewId, original)
        main.postDelayed({ clearUndoIfStale() }, UNDO_WINDOW_MS)
    }

    private fun setText(node: AccessibilityNodeInfo, value: String): Boolean {
        if (!node.refresh()) return false
        if (!node.isEditable || isSensitive(node)) return false

        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
    }

    private fun clearUndoIfStale() {
        val record = undoRecord ?: return
        record.wipe()
        undoRecord = null
    }

    // ------------------------------------------------------------------ altyapı

    private fun obtainSocket(): SwiftTranslateSocket {
        val endpoint = prefs.getString(KEY_ENDPOINT, null)?.takeIf { it.isNotBlank() }
            ?: BuildConfig.SWIFT_TRANSLATE_ENDPOINT
        val token = prefs.getString(KEY_CLIENT_TOKEN, null)

        val existing = socket
        if (existing != null && socketEndpoint == endpoint) return existing

        existing?.close()
        return SwiftTranslateSocket(endpoint, token).also {
            socket = it
            socketEndpoint = endpoint
        }
    }

    private fun registerCommandReceiver() {
        val filter = IntentFilter().apply {
            addAction(ACTION_TRANSLATE)
            addAction(ACTION_UNDO)
        }
        ContextCompat.registerReceiver(
            this,
            commandReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun shutdown() {
        if (activeInstance === this) activeInstance = null
        runCatching { unregisterReceiver(commandReceiver) }
        socket?.close()
        socket = null
        socketEndpoint = null
        trackedField = null
        translationInFlight = false
        undoRecord?.wipe()
        undoRecord = null
        redactor.wipe()
        networkExecutor.shutdownNow()
    }

    private fun toast(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val ACTION_TRANSLATE = "com.swifttranslate.action.TRANSLATE"
        const val ACTION_UNDO = "com.swifttranslate.action.UNDO"

        const val MODE_CHAT_OUTGOING = "chat_outgoing"

        private const val TAG = "SwiftTranslateA11y"
        private const val MAX_NODES = 400
        private const val MAX_PARENT_DEPTH = 8
        private const val MIN_CONTEXT_TEXT_LENGTH = 2
        private const val UNDO_WINDOW_MS = 120_000L

        const val PREFS = "swift_translate"
        const val KEY_ENDPOINT = "endpoint"
        const val KEY_CLIENT_TOKEN = "client_token"
        const val KEY_SOURCE_LANG = "source_lang"
        const val KEY_TARGET_LANG = "target_lang"

        @Volatile
        private var activeInstance: SwiftTranslateAccessibilityService? = null

        /** Yüzen baloncuk, servise doğrudan erişebilir; servis kapalıysa `null`. */
        fun active(): SwiftTranslateAccessibilityService? = activeInstance

        /** Ayar ekranı ve baloncuk aynı SharedPreferences dosyasını kullanır. */
        fun sharedPrefs(context: Context): SharedPreferences =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        /** Beyaz liste: yalnızca bu paketlerde çalışır. */
        val SUPPORTED_PACKAGES = setOf(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "com.instagram.android",
            "org.telegram.messenger",
            "org.telegram.plus",
            "com.facebook.orca",
            "com.discord"
        )

        private val SENSITIVE_ID_HINTS = listOf(
            "password", "passwd", "pwd", "secret", "otp", "pin", "token",
            "şifre", "sifre", "parola", "dogrulama", "doğrulama"
        )

        private val SENSITIVE_TEXT_HINTS = listOf(
            "password", "şifre", "sifre", "parola", "pin", "otp",
            "one-time", "doğrulama kodu", "dogrulama kodu"
        )
    }
}
