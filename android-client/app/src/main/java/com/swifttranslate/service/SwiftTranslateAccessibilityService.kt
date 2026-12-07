package com.swifttranslate.service

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.swifttranslate.core.settings.LanguageOptions
import com.swifttranslate.core.translate.TranslateEngine
import java.util.ArrayDeque

/**
 * SwiftTranslate erişilebilirlik servisi — tamamen cihaz üzerinde çalışır.
 *
 * İki giriş noktası vardır:
 *  1. **Odaklı alan** (`translateFocusedField`): yüzen baloncuğun "Çevir" düğmesi veya
 *     uygulamadaki düğme. Etkin giriş alanındaki metin maskelenir, ML Kit ile cihazda
 *     çevrilir ve `ACTION_SET_TEXT` ile aynı alana yazılır.
 *  2. **Büyüteç** (`translateAtPoint`): baloncuk bir metnin/kutunun üzerine
 *     sürüklendiğinde o koordinattaki düğüm bulunur. Düzenlenebilir kutuysa çeviri
 *     doğrudan kutunun içine yazılır; salt okunur bir mesajsa sonuç baloncuğa döner.
 *
 * Gizlilik sınırları:
 *  - Şifre/PIN/OTP alanları okunmaz, yazılmaz (`isSensitive`).
 *  - Metin cihazdan çıkmaz. Maskelenmiş metin ML Kit'e verilir, sırlar sonuç
 *    döndükten sonra `restoreAndWipe()` ile yerine konur.
 *  - Hiçbir metin diske yazılmaz veya log'lanmaz.
 */
class SwiftTranslateAccessibilityService : AccessibilityService() {

    /** Büyütecin bulduğu hedef düğüm. */
    private data class Target(
        val node: AccessibilityNodeInfo,
        val text: String,
        val editable: Boolean,
        val sensitive: Boolean,
        val packageName: String
    )

    private class UndoRecord(
        val packageName: String,
        val viewId: String?,
        val original: CharArray
    ) {
        fun wipe() = original.fill('\u0000')
    }

    /** Büyüteç sonucu. */
    sealed class PointOutcome {
        /** Düzenlenebilir alana yazıldı. */
        data class Written(val translated: String) : PointOutcome()

        /** Salt okunur metin çevrildi; baloncuk gösterecek. */
        data class Translated(val original: String, val translated: String) : PointOutcome()

        data class Failed(val message: String) : PointOutcome()
    }

    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { sharedPrefs(applicationContext) }

    private var undoRecord: UndoRecord? = null

    @Volatile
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
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Metin toplama yok: her okuma yalnızca kullanıcı eylemiyle başlar.
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        shutdown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ odaklı alan

    /** Odaklı giriş alanını maskeler, cihazda çevirir ve aynı alana yazar. */
    fun translateFocusedField() {
        if (translationInFlight) {
            toast("Çeviri zaten sürüyor.")
            return
        }

        val root = rootForTranslation() ?: run {
            toast("Çevrilecek bir pencere bulunamadı.")
            return
        }
        val node = findEditableField(root) ?: run {
            toast("Çevrilecek bir giriş alanı bulunamadı.")
            return
        }
        if (isSensitive(node)) {
            toast("Güvenli alanlar çevrilmez.")
            return
        }

        val rawText = node.text?.toString()?.trim().orEmpty()
        if (rawText.isBlank()) {
            toast("Giriş alanı boş.")
            return
        }

        val (source, target) = currentPair()
        val packageName = node.packageName?.toString().orEmpty()
        val viewId = node.viewIdResourceName

        translationInFlight = true
        TranslateEngine.translate(rawText, source, target) { result ->
            main.post {
                translationInFlight = false
                when (result) {
                    is TranslateEngine.Result.Success -> {
                        if (setText(node, result.text)) {
                            rememberUndo(packageName, viewId, rawText)
                            toast("Çevrildi.")
                        } else {
                            toast("Metin yazılamadı.")
                        }
                    }

                    is TranslateEngine.Result.Failure -> toast(result.message)
                }
            }
        }
    }

    // ------------------------------------------------------------------ büyüteç

    /**
     * Ekran koordinatındaki metni çevirir.
     *
     * Düzenlenebilir alan ise sonuç doğrudan kutunun içine yazılır ([PointOutcome.Written]);
     * salt okunur metinse çeviri baloncukta gösterilmek üzere döner
     * ([PointOutcome.Translated]).
     */
    fun translateAtPoint(x: Int, y: Int, onResult: (PointOutcome) -> Unit) {
        if (translationInFlight) {
            onResult(PointOutcome.Failed("Çeviri zaten sürüyor."))
            return
        }

        val target = findNodeAt(x, y) ?: run {
            onResult(PointOutcome.Failed("Bu noktada okunacak metin yok."))
            return
        }
        if (target.sensitive) {
            onResult(PointOutcome.Failed("Güvenli alanlar çevrilmez."))
            return
        }
        if (target.text.isBlank()) {
            onResult(PointOutcome.Failed("Bu noktada metin yok."))
            return
        }

        val (source, targetLang) = currentPair()
        translationInFlight = true
        TranslateEngine.translate(target.text, source, targetLang) { result ->
            main.post {
                translationInFlight = false
                when (result) {
                    is TranslateEngine.Result.Success -> {
                        if (target.editable) {
                            if (setText(target.node, result.text)) {
                                rememberUndo(
                                    target.packageName,
                                    target.node.viewIdResourceName,
                                    target.text
                                )
                                onResult(PointOutcome.Written(result.text))
                            } else {
                                onResult(PointOutcome.Failed("Kutuya yazılamadı."))
                            }
                        } else {
                            onResult(PointOutcome.Translated(target.text, result.text))
                        }
                    }

                    is TranslateEngine.Result.Failure -> onResult(PointOutcome.Failed(result.message))
                }
            }
        }
    }

    /** Verilen ekran noktasını kapsayan en küçük (en derin) metin düğümü. */
    private fun findNodeAt(x: Int, y: Int): Target? {
        val roots = ArrayList<AccessibilityNodeInfo>(4)
        runCatching { windows }.getOrNull()?.forEach { window ->
            window.root?.let { roots.add(it) }
        }
        rootInActiveWindow?.let { roots.add(it) }

        val rect = Rect()
        var best: AccessibilityNodeInfo? = null
        var bestArea = Int.MAX_VALUE
        var bestPackage = ""

        for (root in roots) {
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.add(root)
            var visited = 0

            while (stack.isNotEmpty() && visited < MAX_NODES) {
                val node = stack.removeFirst()
                visited += 1

                node.getBoundsInScreen(rect)
                if (!rect.contains(x, y) || !node.isVisibleToUser) continue

                val text = node.text?.toString()?.trim().orEmpty()
                if (text.isNotEmpty() || node.isEditable) {
                    val area = rect.width() * rect.height()
                    if (area > 0 && area < bestArea) {
                        bestArea = area
                        best = node
                        bestPackage = node.packageName?.toString().orEmpty()
                    }
                }

                for (index in 0 until node.childCount) {
                    node.getChild(index)?.let { stack.add(it) }
                }
            }
        }

        val node = best ?: return null
        if (bestPackage == packageName) return null // kendi baloncuğumuzu okuma
        return Target(
            node = node,
            text = node.text?.toString()?.trim().orEmpty(),
            editable = node.isEditable,
            sensitive = isSensitive(node),
            packageName = bestPackage
        )
    }

    // ------------------------------------------------------------------ geri al

    /** Son çeviriyi orijinal metne döndürür. */
    fun undoLastTranslation() {
        val record = undoRecord ?: run {
            toast("Geri alınacak çeviri yok.")
            return
        }
        undoRecord = null

        val restored = String(record.original)
        record.wipe()

        val root = rootForTranslation() ?: run {
            toast("Geri alınacak alan bulunamadı.")
            return
        }
        val node = findEditableField(root, record.viewId) ?: run {
            toast("Geri alınacak alan bulunamadı.")
            return
        }

        toast(if (setText(node, restored)) "Orijinal metin geri yüklendi." else "Geri alma başarısız.")
    }

    private fun rememberUndo(packageName: String, viewId: String?, original: String) {
        undoRecord?.wipe()
        undoRecord = UndoRecord(packageName, viewId, original.toCharArray())
        main.postDelayed({ undoRecord?.wipe(); undoRecord = null }, UNDO_WINDOW_MS)
    }

    // ------------------------------------------------------------------ düğüm arama

    /** Etkin pencerenin kökü; kendi overlay penceremiz değil. */
    private fun rootForTranslation(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        val activePackage = active?.packageName?.toString()
        if (active != null && activePackage != null && activePackage != packageName) return active

        runCatching { windows }.getOrNull()?.forEach { window ->
            val root = window.root ?: return@forEach
            val pkg = root.packageName?.toString() ?: return@forEach
            if (pkg != packageName) return root
        }
        return null
    }

    private fun findEditableField(
        root: AccessibilityNodeInfo,
        preferredViewId: String? = null
    ): AccessibilityNodeInfo? {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)

        var focused: AccessibilityNodeInfo? = null
        var first: AccessibilityNodeInfo? = null
        var visited = 0

        while (stack.isNotEmpty() && visited < MAX_NODES) {
            val node = stack.removeFirst()
            visited += 1

            if (node.isEditable && !isSensitive(node)) {
                if (preferredViewId != null && node.viewIdResourceName == preferredViewId) return node
                if (node.isFocused && focused == null) focused = node
                if (first == null) first = node
            }

            for (index in 0 until node.childCount) {
                node.getChild(index)?.let { stack.add(it) }
            }
        }
        return focused ?: first
    }

    /**
     * Şifre/OTP/PIN alanı mı? Kendisi ve en fazla 8 atası kontrol edilir.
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

    private fun setText(node: AccessibilityNodeInfo, value: String): Boolean {
        if (!runCatching { node.refresh() }.getOrDefault(false)) return false
        if (!node.isEditable || isSensitive(node)) return false

        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
    }

    // ------------------------------------------------------------------ altyapı

    private fun currentPair(): Pair<String?, String> {
        val source = prefs.getString(KEY_SOURCE_LANG, null)?.takeIf { it.isNotBlank() }
        val target = prefs.getString(KEY_TARGET_LANG, null)
            ?: LanguageOptions.resolve(0).target
        return source to target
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
        translationInFlight = false
        undoRecord?.wipe()
        undoRecord = null
    }

    private fun toast(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val ACTION_TRANSLATE = "com.swifttranslate.action.TRANSLATE"
        const val ACTION_UNDO = "com.swifttranslate.action.UNDO"

        private const val MAX_NODES = 600
        private const val MAX_PARENT_DEPTH = 8
        private const val UNDO_WINDOW_MS = 120_000L

        const val PREFS = "swift_translate"
        const val KEY_SOURCE_LANG = "source_lang"
        const val KEY_TARGET_LANG = "target_lang"

        @Volatile
        private var activeInstance: SwiftTranslateAccessibilityService? = null

        /** Yüzen baloncuk, servise doğrudan erişir; servis kapalıysa `null`. */
        fun active(): SwiftTranslateAccessibilityService? = activeInstance

        /** Ayar ekranı, servis ve baloncuk aynı SharedPreferences dosyasını kullanır. */
        fun sharedPrefs(context: Context): SharedPreferences =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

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
