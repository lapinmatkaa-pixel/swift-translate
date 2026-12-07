package com.swifttranslate

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.swifttranslate.core.settings.LanguageOptions
import com.swifttranslate.core.translate.TranslateEngine
import com.swifttranslate.service.FloatingBubbleService
import com.swifttranslate.service.SwiftTranslateAccessibilityService
import kotlin.math.roundToInt

/**
 * SwiftTranslate ana ekranı — sıfır sunucu, tamamen cihaz üzerinde.
 *
 * Bölümler:
 *  1. **Açık rıza** — ilk açılışta, hiçbir izin istenmeden önce gösterilir (Play
 *     "Prominent Disclosure"). Metnin cihazdan çıkmadığı açıkça yazılır.
 *  2. **İzin rozetleri** — erişilebilirlik ve ekran üstünde gösterme izinleri yeşil/kırmızı.
 *  3. **Dil paketleri** — Türkçe, Fince, İngilizce; tek dokunuşla indirilir, durumu yazılır.
 *  4. **Dil çifti** ve **Baloncuğu Başlat / Durdur** anahtarı.
 */
class MainActivity : Activity() {

    private lateinit var badgeAccessibility: TextView
    private lateinit var badgeOverlay: TextView
    private lateinit var serviceButton: Button
    private lateinit var overlayButton: Button
    private lateinit var bubbleButton: Button
    private lateinit var languageSpinner: Spinner
    private lateinit var downloadAllButton: Button
    private lateinit var modelHint: TextView

    private val languageButtons = mutableMapOf<String, Button>()

    private val prefs by lazy { SwiftTranslateAccessibilityService.sharedPrefs(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        badgeAccessibility = findViewById(R.id.tv_badge_accessibility)
        badgeOverlay = findViewById(R.id.tv_badge_overlay)
        serviceButton = findViewById(R.id.btn_enable_service)
        overlayButton = findViewById(R.id.btn_grant_overlay)
        bubbleButton = findViewById(R.id.btn_toggle_bubble)
        languageSpinner = findViewById(R.id.spinner_language)
        downloadAllButton = findViewById(R.id.btn_download_all)
        modelHint = findViewById(R.id.tv_model_hint)

        languageButtons[TranslateEngine.TURKISH.code] = findViewById(R.id.btn_lang_tr)
        languageButtons[TranslateEngine.FINNISH.code] = findViewById(R.id.btn_lang_fi)
        languageButtons[TranslateEngine.ENGLISH.code] = findViewById(R.id.btn_lang_en)

        ensureDefaultPair()
        setupLanguageSpinner()

        serviceButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        overlayButton.setOnClickListener { requestOverlayPermission() }
        bubbleButton.setOnClickListener { toggleBubble() }
        downloadAllButton.setOnClickListener { downloadMissingModels() }

        TranslateEngine.ALL.forEach { language ->
            languageButtons[language.code]?.setOnClickListener { downloadModel(language) }
        }

        maybeShowDisclosure()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    // ------------------------------------------------------------------ açık rıza

    private fun maybeShowDisclosure() {
        if (prefs.getBoolean(KEY_DISCLOSURE_ACCEPTED, false)) return

        AlertDialog.Builder(this)
            .setTitle(R.string.disclosure_title)
            .setMessage(R.string.disclosure_body)
            .setCancelable(false)
            .setPositiveButton(R.string.disclosure_accept) { _, _ ->
                prefs.edit().putBoolean(KEY_DISCLOSURE_ACCEPTED, true).apply()
                refresh()
            }
            .setNegativeButton(R.string.disclosure_decline) { _, _ -> finishAffinity() }
            .show()
    }

    // ------------------------------------------------------------------ durum

    private fun refresh() {
        setBadge(
            badgeAccessibility,
            ok = isAccessibilityEnabled(),
            onRes = R.string.badge_accessibility_on,
            offRes = R.string.badge_accessibility_off
        )
        setBadge(
            badgeOverlay,
            ok = Settings.canDrawOverlays(this),
            onRes = R.string.badge_overlay_on,
            offRes = R.string.badge_overlay_off
        )

        bubbleButton.text = getString(
            if (FloatingBubbleService.isRunning) R.string.btn_stop_bubble
            else R.string.btn_start_bubble
        )
        bubbleButton.setBackgroundColor(
            getColor(if (FloatingBubbleService.isRunning) COLOR_STOP else COLOR_PRIMARY)
        )

        refreshModelStatuses()
    }

    private fun setBadge(view: TextView, ok: Boolean, onRes: Int, offRes: Int) {
        view.text = getString(if (ok) onRes else offRes)
        view.setTextColor(getColor(if (ok) COLOR_OK_TEXT else COLOR_BAD_TEXT))
        view.background = GradientDrawable().apply {
            cornerRadius = dp(999).toFloat()
            setColor(getColor(if (ok) COLOR_OK_BG else COLOR_BAD_BG))
            setStroke(dp(1), getColor(if (ok) COLOR_OK_STROKE else COLOR_BAD_STROKE))
        }
    }

    private fun refreshModelStatuses() {
        TranslateEngine.ALL.forEach { language ->
            val button = languageButtons[language.code] ?: return@forEach
            button.text = getString(R.string.language_checking, language.label)
            TranslateEngine.isModelDownloaded(language.code) { ready ->
                runOnUiThread {
                    button.text = languageLabel(language, ready)
                    downloadAllButton.isEnabled = true
                }
            }
        }
    }

    private fun languageLabel(language: TranslateEngine.Language, ready: Boolean): String =
        getString(if (ready) R.string.language_ready else R.string.language_download, language.label)

    private fun downloadModel(language: TranslateEngine.Language) {
        val button = languageButtons[language.code] ?: return
        button.isEnabled = false
        button.text = getString(R.string.language_downloading, language.label)
        TranslateEngine.downloadModel(language.code) { ok ->
            runOnUiThread {
                button.isEnabled = true
                button.text = languageLabel(language, ok)
                if (!ok) {
                    toast(getString(R.string.language_failed, language.label))
                }
            }
        }
    }

    /** Eksik tüm dil paketlerini tek dokunuşla indirir. */
    private fun downloadMissingModels() {
        downloadAllButton.isEnabled = false
        modelHint.setText(R.string.model_hint_downloading)

        var pending = TranslateEngine.ALL.size
        var failed = 0

        TranslateEngine.ALL.forEach { language ->
            val button = languageButtons[language.code]
            button?.isEnabled = false
            button?.text = getString(R.string.language_downloading, language.label)

            TranslateEngine.downloadModel(language.code) { ok ->
                runOnUiThread {
                    pending -= 1
                    if (!ok) failed += 1
                    button?.isEnabled = true
                    button?.text = languageLabel(language, ok)

                    if (pending == 0) {
                        downloadAllButton.isEnabled = true
                        modelHint.setText(
                            if (failed == 0) R.string.model_hint_ready else R.string.model_hint_incomplete
                        )
                    }
                }
            }
        }
    }

    private fun isAccessibilityEnabled(): Boolean {
        val globallyEnabled =
            Settings.Secure.getInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
        if (!globallyEnabled) return false

        val expected = ComponentName(this, SwiftTranslateAccessibilityService::class.java)
            .flattenToString()
        val services = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()

        return services.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    // ------------------------------------------------------------------ izinler

    private fun requestOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        runCatching { startActivity(intent) }.onFailure {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
        }
    }

    private fun toggleBubble() {
        if (!Settings.canDrawOverlays(this)) {
            toast(getString(R.string.overlay_required))
            requestOverlayPermission()
            return
        }
        if (!isAccessibilityEnabled()) {
            toast(getString(R.string.accessibility_required))
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }

        requestNotificationPermissionIfNeeded()

        if (FloatingBubbleService.isRunning) {
            FloatingBubbleService.stop(this)
        } else {
            FloatingBubbleService.start(this)
        }

        bubbleButton.postDelayed({ refresh() }, 300)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
    }

    // ------------------------------------------------------------------ dil çifti

    private fun ensureDefaultPair() {
        val pair = LanguageOptions.resolve(
            LanguageOptions.indexOf(
                prefs.getString(SwiftTranslateAccessibilityService.KEY_SOURCE_LANG, null),
                prefs.getString(SwiftTranslateAccessibilityService.KEY_TARGET_LANG, null)
            )
        )
        if (prefs.getString(SwiftTranslateAccessibilityService.KEY_TARGET_LANG, null) == null) {
            prefs.edit()
                .putString(SwiftTranslateAccessibilityService.KEY_SOURCE_LANG, pair.source)
                .putString(SwiftTranslateAccessibilityService.KEY_TARGET_LANG, pair.target)
                .apply()
        }
    }

    private fun setupLanguageSpinner() {
        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            LanguageOptions.PRESETS.map { it.label }
        )
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        languageSpinner.adapter = adapter

        val current = LanguageOptions.indexOf(
            prefs.getString(SwiftTranslateAccessibilityService.KEY_SOURCE_LANG, null),
            prefs.getString(SwiftTranslateAccessibilityService.KEY_TARGET_LANG, null)
        )
        languageSpinner.setSelection(current)

        languageSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: android.view.View?,
                position: Int,
                id: Long
            ) {
                val pair = LanguageOptions.resolve(position)
                prefs.edit()
                    .putString(SwiftTranslateAccessibilityService.KEY_SOURCE_LANG, pair.source)
                    .putString(SwiftTranslateAccessibilityService.KEY_TARGET_LANG, pair.target)
                    .apply()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    // ------------------------------------------------------------------ altyapı

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    companion object {
        private const val KEY_DISCLOSURE_ACCEPTED = "disclosure_accepted_v2"
        private const val REQUEST_NOTIFICATIONS = 1001

        private val COLOR_PRIMARY = 0xFF2F4BD8.toInt()
        private val COLOR_STOP = 0xFFB02A3F.toInt()
        private val COLOR_OK_BG = 0xFF123B2A.toInt()
        private val COLOR_OK_STROKE = 0xFF35D07F.toInt()
        private val COLOR_OK_TEXT = 0xFF7CF0B0.toInt()
        private val COLOR_BAD_BG = 0xFF3A1622.toInt()
        private val COLOR_BAD_STROKE = 0xFFFF6B8A.toInt()
        private val COLOR_BAD_TEXT = 0xFFFFB3C1.toInt()
    }
}
