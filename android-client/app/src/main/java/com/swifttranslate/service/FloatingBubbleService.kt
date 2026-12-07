package com.swifttranslate.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.swifttranslate.R
import com.swifttranslate.core.settings.LanguageOptions
import com.swifttranslate.core.translate.TranslateEngine
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Ekran üstünde duran büyüteçli çeviri baloncuğu.
 *
 * Etkileşim:
 *  - **Sürükle-bırak**: 🔍 baloncuğu bir mesajın veya metin kutusunun üzerine bırakılır.
 *    `ACTION_UP` anındaki koordinattaki metin okunur; düzenlenebilir kutuysa çeviri
 *    doğrudan kutunun içine yazılır, salt okunur metinse üstte sesli okuma ve kopyalama
 *    düğmeli çeviri kartı açılır.
 *  - **Tek dokunuş**: merkezde ✕, ortada `[ Türkçe ⇄ Fince ]` dil kapsülü ve çevresinde
 *    dairesel aksiyon düğmeleri olan radyal menü açılır.
 *
 * Gizlilik: baloncuk kendi başına metin okumaz; okuma ve yazma yalnızca
 * [SwiftTranslateAccessibilityService] üzerinden, kullanıcı eylemiyle yapılır. Çeviri
 * cihazda çalışır (ML Kit); metin hiçbir sunucuya gitmez.
 *
 * Yaşam döngüsü: öne çıkan servis (`specialUse`) olarak çalışır; bildirim düşük öncelikli.
 */
class FloatingBubbleService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var prefs: android.content.SharedPreferences

    private var bubbleView: TextView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null

    private var radialView: View? = null
    private var cardView: View? = null

    private var lastTranslated: String? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private val main = Handler(Looper.getMainLooper())
    private val touchSlop by lazy { ViewConfiguration.get(this).scaledTouchSlop }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = SwiftTranslateAccessibilityService.sharedPrefs(this)
        tts = TextToSpeech(this) { status -> ttsReady = status == TextToSpeech.SUCCESS }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 14: startForegroundService ile başlatılan servis hemen startForeground çağırmalı.
        startForegroundWithNotification()

        if (!Settings.canDrawOverlays(this)) {
            toast(getString(R.string.bubble_permission_missing))
            stopSelf()
            return START_NOT_STICKY
        }

        showBubble()
        isRunning = true
        return START_STICKY
    }

    override fun onDestroy() {
        hideRadial()
        hideCard()
        bubbleView?.let { view -> runCatching { windowManager.removeView(view) } }
        bubbleView = null
        bubbleParams = null
        runCatching { tts?.shutdown() }
        tts = null
        isRunning = false
        super.onDestroy()
    }

    // ------------------------------------------------------------------ baloncuk

    private fun showBubble() {
        if (bubbleView != null) return

        val size = dp(56)
        val view = TextView(this).apply {
            text = "🔍"
            setTextColor(Color.WHITE)
            textSize = 24f
            gravity = Gravity.CENTER
            contentDescription = getString(R.string.bubble_content_description)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(BUBBLE_COLOR)
                setStroke(dp(2), ACCENT)
            }
            elevation = dp(8).toFloat()
        }

        val metrics = resources.displayMetrics
        val params = overlayParams(size, size).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = (metrics.heightPixels * 0.35f).roundToInt()
        }

        view.setOnTouchListener(
            BubbleTouchListener(params) { dropX, dropY, wasDrag ->
                if (wasDrag) {
                    magnifyAt(dropX, dropY)
                } else {
                    toggleRadial()
                }
            }
        )

        if (runCatching { windowManager.addView(view, params) }.isFailure) {
            toast(getString(R.string.bubble_permission_missing))
            stopSelf()
            return
        }

        bubbleView = view
        bubbleParams = params
    }

    /** Büyüteci bırakılan noktadaki metni çevirir. */
    private fun magnifyAt(x: Int, y: Int) {
        hideRadial()

        val service = SwiftTranslateAccessibilityService.active()
        if (service == null) {
            toast(getString(R.string.bubble_accessibility_missing))
            return
        }

        hideCard()
        toast(getString(R.string.bubble_translating))

        service.translateAtPoint(x, y) { outcome ->
            main.post {
                when (outcome) {
                    is SwiftTranslateAccessibilityService.PointOutcome.Written -> {
                        lastTranslated = outcome.translated
                        toast(getString(R.string.bubble_written))
                    }

                    is SwiftTranslateAccessibilityService.PointOutcome.Translated -> {
                        lastTranslated = outcome.translated
                        showResultCard(outcome.original, outcome.translated)
                    }

                    is SwiftTranslateAccessibilityService.PointOutcome.Failed -> toast(outcome.message)
                }
            }
        }
    }

    // ------------------------------------------------------------------ radyal menü

    private fun toggleRadial() {
        if (radialView != null) {
            hideRadial()
            return
        }
        showRadial()
    }

    private fun showRadial() {
        val container = FrameLayout(this)
        container.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(RADIAL_COLOR)
            setStroke(dp(1), ACCENT_MUTED)
        }
        container.elevation = dp(12).toFloat()

        // Merkez: ✕
        container.addView(
            circleButton("✕", dp(52), CLOSE_COLOR) { hideRadial() },
            centered(dp(52))
        )

        // Ortada dil kapsülü (merkezin hemen üstünde)
        val capsule = capsuleView()
        container.addView(capsule, FrameLayout.LayoutParams(dp(196), dp(44), Gravity.CENTER))
        capsule.translationY = -dp(54).toFloat()

        // Çevresinde dairesel aksiyonlar
        val ring = dp(116).toFloat()
        addRing(container, circleButton("🌐", dp(56), ACCENT) { translateFocusedField() }, 0f, -ring)
        addRing(container, circleButton("🔊", dp(56), ACTION_BG) { speakLast() }, ring, 0f)
        addRing(container, circleButton("⧉", dp(56), ACTION_BG) { copyLast() }, 0f, ring)
        addRing(container, circleButton("↺", dp(56), ACTION_BG) { undoLast() }, -ring, 0f)

        val params = overlayParams(dp(320), dp(320)).apply {
            gravity = Gravity.CENTER
        }
        if (runCatching { windowManager.addView(container, params) }.isFailure) {
            toast(getString(R.string.bubble_permission_missing))
            stopSelf()
            return
        }
        radialView = container
    }

    private fun hideRadial() {
        val view = radialView ?: return
        radialView = null
        runCatching { windowManager.removeView(view) }
    }

    private fun capsuleView(): TextView = TextView(this).apply {
        setTextColor(Color.WHITE)
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            cornerRadius = dp(22).toFloat()
            setColor(ACTION_BG)
            setStroke(dp(1), ACCENT)
        }
        setPadding(dp(12), 0, dp(12), 0)
        text = pairLabel()
        isClickable = true
        setOnClickListener {
            swapPair()
            text = pairLabel()
        }
    }

    private fun circleButton(
        label: String,
        size: Int,
        background: Int,
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 20f
        gravity = Gravity.CENTER
        this.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(background)
        }
        isClickable = true
        setOnClickListener { onClick() }
        layoutParams = FrameLayout.LayoutParams(size, size)
    }

    private fun centered(size: Int): FrameLayout.LayoutParams =
        FrameLayout.LayoutParams(size, size, Gravity.CENTER)

    /** Dairesel menüde bir düğümü merkezden (dx, dy) kadar kaydırarak yerleştirir. */
    private fun addRing(
        container: FrameLayout,
        view: View,
        dx: Float,
        dy: Float
    ) {
        val size = view.layoutParams?.width ?: dp(56)
        container.addView(view, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        view.translationX = dx
        view.translationY = dy
    }

    private fun pairLabel(): String {
        val target = prefs.getString(SwiftTranslateAccessibilityService.KEY_TARGET_LANG, null)
            ?: LanguageOptions.resolve(0).target
        val source = prefs.getString(SwiftTranslateAccessibilityService.KEY_SOURCE_LANG, null)
            ?.takeIf { it.isNotBlank() }
            ?: LanguageOptions.resolve(0).source

        val sourceLabel = TranslateEngine.byCode(source)?.label ?: source.uppercase(Locale.ROOT)
        val targetLabel = TranslateEngine.byCode(target)?.label ?: target.uppercase(Locale.ROOT)
        return "$sourceLabel ⇄ $targetLabel"
    }

    private fun swapPair() {
        val source = prefs.getString(SwiftTranslateAccessibilityService.KEY_SOURCE_LANG, null)
            ?: LanguageOptions.resolve(0).source
        val target = prefs.getString(SwiftTranslateAccessibilityService.KEY_TARGET_LANG, null)
            ?: LanguageOptions.resolve(0).target

        prefs.edit()
            .putString(SwiftTranslateAccessibilityService.KEY_SOURCE_LANG, target)
            .putString(SwiftTranslateAccessibilityService.KEY_TARGET_LANG, source)
            .apply()
    }

    private fun translateFocusedField() {
        hideRadial()
        val service = SwiftTranslateAccessibilityService.active()
        if (service == null) {
            toast(getString(R.string.bubble_accessibility_missing))
            return
        }
        service.translateFocusedField()
    }

    private fun undoLast() {
        hideRadial()
        val service = SwiftTranslateAccessibilityService.active()
        if (service == null) {
            toast(getString(R.string.bubble_accessibility_missing))
            return
        }
        service.undoLastTranslation()
    }

    // ------------------------------------------------------------------ sonuç kartı

    private fun showResultCard(original: String, translated: String) {
        hideCard()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(CARD_COLOR)
                setStroke(dp(1), ACCENT_MUTED)
            }
            elevation = dp(10).toFloat()
        }

        card.addView(TextView(this).apply {
            text = original
            setTextColor(MUTED_TEXT)
            textSize = 12f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })

        card.addView(TextView(this).apply {
            text = translated
            setTextColor(Color.WHITE)
            textSize = 17f
            setPadding(0, dp(6), 0, dp(10))
            maxLines = 6
            ellipsize = TextUtils.TruncateAt.END
        })

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        row.addView(cardButton("🔊 Dinle") { speakLast() })
        row.addView(cardButton("⧉ Kopyala") { copyLast() })
        row.addView(cardButton("✕") { hideCard() })
        card.addView(row)

        val metrics = resources.displayMetrics
        val width = (metrics.widthPixels - 2 * dp(16)).coerceAtLeast(dp(200))
        val params = overlayParams(width, WindowManager.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(88)
        }

        if (runCatching { windowManager.addView(card, params) }.isFailure) {
            toast(getString(R.string.bubble_permission_missing))
            return
        }
        cardView = card
    }

    private fun cardButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(ACCENT)
        textSize = 13f
        setPadding(dp(10), dp(8), dp(10), dp(8))
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun hideCard() {
        val view = cardView ?: return
        cardView = null
        runCatching { windowManager.removeView(view) }
    }

    // ------------------------------------------------------------------ ses / kopya

    private fun speakLast() {
        val text = lastTranslated ?: run {
            toast(getString(R.string.bubble_nothing_to_speak))
            return
        }
        val engine = tts
        if (engine == null || !ttsReady) {
            toast(getString(R.string.bubble_tts_unavailable))
            return
        }
        val target = prefs.getString(SwiftTranslateAccessibilityService.KEY_TARGET_LANG, null)
            ?: LanguageOptions.resolve(0).target
        engine.language = when (target) {
            TranslateEngine.TURKISH.code -> Locale("tr", "TR")
            TranslateEngine.FINNISH.code -> Locale("fi", "FI")
            TranslateEngine.ENGLISH.code -> Locale.ENGLISH
            else -> Locale.getDefault()
        }
        runCatching {
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "swift-translate")
        }
    }

    private fun copyLast() {
        val text = lastTranslated ?: run {
            toast(getString(R.string.bubble_nothing_to_copy))
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("SwiftTranslate", text))
        toast(getString(R.string.bubble_copied))
    }

    // ------------------------------------------------------------------ altyapı

    private fun overlayParams(width: Int, height: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )

    private fun startForegroundWithNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.bubble_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
        )

        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.bubble_notification_title))
            .setContentText(getString(R.string.bubble_notification_text))
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setOngoing(true)
            .build()

        startForeground(NOTIFICATION_ID, notification)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun toast(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }

    /**
     * Sürükleme, bırakma ve dokunma ayrımı.
     *
     * Eşiğin üzerindeki hareket sürüklemedir; parmak kaldırıldığında bırakma noktası
     * (`rawX`,`rawY`) bildirilir. Hareket yoksa dokunma sayılır.
     */
    private inner class BubbleTouchListener(
        private val params: WindowManager.LayoutParams,
        private val onFinish: (dropX: Int, dropY: Int, wasDrag: Boolean) -> Unit
    ) : View.OnTouchListener {

        private var startX = 0
        private var startY = 0
        private var downRawX = 0f
        private var downRawY = 0f
        private var moved = false

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    moved = false
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) moved = true
                    if (moved) {
                        params.x = startX + dx
                        params.y = startY + dy
                        runCatching { windowManager.updateViewLayout(view, params) }
                    }
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    onFinish(event.rawX.roundToInt(), event.rawY.roundToInt(), moved)
                    return true
                }

                MotionEvent.ACTION_CANCEL -> return true
            }
            return false
        }
    }

    companion object {
        private const val CHANNEL_ID = "swift_translate_bubble"
        private const val NOTIFICATION_ID = 42

        private val BUBBLE_COLOR = 0xE61B2540.toInt()
        private val ACCENT = 0xFF7C9CFF.toInt()
        private val ACCENT_MUTED = 0x667C9CFF
        private val ACTION_BG = 0xFF26304D.toInt()
        private val CLOSE_COLOR = 0xFF7A2436.toInt()
        private val RADIAL_COLOR = 0xE60D1220.toInt()
        private val CARD_COLOR = 0xF2121828.toInt()
        private val MUTED_TEXT = 0xFF9FB0D0.toInt()

        /** MainActivity anahtarı bu bayrağı okur. */
        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, FloatingBubbleService::class.java)
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingBubbleService::class.java))
        }
    }
}
