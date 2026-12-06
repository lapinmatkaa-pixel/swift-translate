package com.swifttranslate.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.swifttranslate.R
import com.swifttranslate.core.settings.LanguageOptions
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Ekran üstünde duran, sürüklenebilir çeviri baloncuğu.
 *
 * Davranış:
 *  - `SYSTEM_ALERT_WINDOW` izni yoksa açılmaz (MainActivity izin kartından verilir).
 *  - Dokununca hedef dil çiftleri menüsü açılır; seçim anında odaklı giriş alanını
 *    (veya seçili metni) çevirir.
 *  - Sürükleyerek ekranda taşınabilir; "Kapat" ile menüden kapanır.
 *
 * Gizlilik: baloncuk metin okumaz. Çeviri tamamen
 * [SwiftTranslateAccessibilityService] üzerinden yürür; dolayısıyla maskeleme,
 * şifre/OTP alanı reddi ve "geri al" kuralları aynen geçerlidir.
 *
 * Yaşam döngüsü: kalıcılık için öne çıkan servis (foreground service, `specialUse`)
 * olarak çalışır; bildirim önemsiz (düşük öncelik) düzeydedir.
 */
class FloatingBubbleService : Service() {

    private lateinit var windowManager: WindowManager
    private var bubbleView: TextView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var panelView: LinearLayout? = null

    private val touchSlop by lazy { ViewConfiguration.get(this).scaledTouchSlop }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 14: startForegroundService ile başlatılan servis kısa sürede
        // startForeground çağırmalıdır; izin kontrolünden önce çağırıyoruz.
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
        hidePanel()
        bubbleView?.let { view -> runCatching { windowManager.removeView(view) } }
        bubbleView = null
        bubbleParams = null
        isRunning = false
        super.onDestroy()
    }

    // ------------------------------------------------------------------ baloncuk

    private fun showBubble() {
        if (bubbleView != null) return

        val size = dp(56)
        val view = TextView(this).apply {
            text = getString(R.string.bubble_short_label)
            setTextColor(Color.WHITE)
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            contentDescription = getString(R.string.bubble_content_description)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(BUBBLE_COLOR)
                setStroke(dp(2), BUBBLE_STROKE)
            }
            elevation = dp(6).toFloat()
        }

        val params = overlayParams(size, size).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(180)
        }

        view.setOnTouchListener(DragTouchListener(params) { togglePanel() })

        val added = runCatching { windowManager.addView(view, params) }.isSuccess
        if (!added) {
            toast(getString(R.string.bubble_permission_missing))
            stopSelf()
            return
        }

        bubbleView = view
        bubbleParams = params
    }

    private fun togglePanel() {
        if (panelView != null) {
            hidePanel()
            return
        }
        showPanel()
    }

    private fun showPanel() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(PANEL_COLOR)
                setStroke(dp(1), BUBBLE_STROKE)
            }
            elevation = dp(8).toFloat()
            addView(panelTitle())
            LanguageOptions.PRESETS.forEach { pair ->
                addView(actionRow(pair.label) { applyPair(pair) })
            }
            addView(actionRow(getString(R.string.bubble_undo)) { undoLastTranslation() })
            addView(actionRow(getString(R.string.bubble_close)) { hidePanel() })
        }

        val params = overlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(250)
        }

        val added = runCatching { windowManager.addView(panel, params) }.isSuccess
        if (!added) {
            toast(getString(R.string.bubble_permission_missing))
            stopSelf()
            return
        }
        panelView = panel
    }

    private fun hidePanel() {
        val panel = panelView ?: return
        panelView = null
        runCatching { windowManager.removeView(panel) }
    }

    private fun panelTitle(): TextView = TextView(this).apply {
        text = getString(R.string.bubble_title)
        setTextColor(PANEL_TITLE_COLOR)
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(8), 0, dp(8), dp(6))
    }

    private fun actionRow(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 15f
        setPadding(dp(8), dp(10), dp(8), dp(10))
        isClickable = true
        setOnClickListener { onClick() }
    }

    // ------------------------------------------------------------------ eylemler

    /** Dil çiftini kaydeder ve odaklı alanı hemen çevirir. */
    private fun applyPair(pair: LanguageOptions.Pair) {
        hidePanel()

        val service = SwiftTranslateAccessibilityService.active()
        if (service == null) {
            toast(getString(R.string.bubble_accessibility_missing))
            return
        }

        SwiftTranslateAccessibilityService.sharedPrefs(this).edit()
            .putString(SwiftTranslateAccessibilityService.KEY_SOURCE_LANG, pair.source)
            .putString(SwiftTranslateAccessibilityService.KEY_TARGET_LANG, pair.target)
            .apply()

        service.translateFocusedField(
            sourceLangOverride = pair.source,
            targetLangOverride = pair.target
        )
    }

    private fun undoLastTranslation() {
        hidePanel()
        val service = SwiftTranslateAccessibilityService.active()
        if (service == null) {
            toast(getString(R.string.bubble_accessibility_missing))
            return
        }
        service.undoLastTranslation()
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
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .build()

        startForeground(NOTIFICATION_ID, notification)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun toast(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }

    /** Sürükleme ve dokunma ayrımı: eşik altındaki hareket dokunma sayılır. */
    private inner class DragTouchListener(
        private val params: WindowManager.LayoutParams,
        private val onTap: () -> Unit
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
                    if (!moved) onTap()
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    moved = false
                    return true
                }
            }
            return false
        }
    }

    companion object {
        private const val CHANNEL_ID = "swift_translate_bubble"
        private const val NOTIFICATION_ID = 42

        private val BUBBLE_COLOR = 0xE6202A44.toInt()
        private val BUBBLE_STROKE = 0xFF7C9CFF.toInt()
        private val PANEL_COLOR = 0xF2141A2E.toInt()
        private val PANEL_TITLE_COLOR = 0xFF9FB4FF.toInt()

        /** MainActivity durum kartı bu bayrağı okur. */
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
