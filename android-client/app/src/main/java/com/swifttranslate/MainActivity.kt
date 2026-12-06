package com.swifttranslate

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.swifttranslate.core.settings.LanguageOptions
import com.swifttranslate.service.FloatingBubbleService
import com.swifttranslate.service.SwiftTranslateAccessibilityService

/**
 * SwiftTranslate kontrol paneli.
 *
 * Bölümler:
 *  1. **Öne çıkan açık rıza** — ilk açılışta, hiçbir izin istenmeden önce gösterilir.
 *     Google Play "Prominent Disclosure" gerekliliklerine uyar: ne toplandığı, nereye
 *     gittiği ve nasıl kapatılacağı açıkça yazılır; reddedilirse uygulama kapanır.
 *  2. **Durum kartları** — erişilebilirlik servisi, ekran üstünde gösterme izni ve
 *     baloncuk durumu.
 *  3. **Ayarlar** — `wss://` sunucu adresi ve hedef dil çifti.
 */
class MainActivity : Activity() {

    private lateinit var statusAccessibility: TextView
    private lateinit var statusOverlay: TextView
    private lateinit var statusBubble: TextView
    private lateinit var endpointField: EditText
    private lateinit var languageSpinner: Spinner
    private lateinit var bubbleButton: Button

    private val prefs by lazy { SwiftTranslateAccessibilityService.sharedPrefs(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusAccessibility = findViewById(R.id.tv_status_accessibility)
        statusOverlay = findViewById(R.id.tv_status_overlay)
        statusBubble = findViewById(R.id.tv_status_bubble)
        endpointField = findViewById(R.id.et_endpoint)
        languageSpinner = findViewById(R.id.spinner_language)
        bubbleButton = findViewById(R.id.btn_toggle_bubble)

        setupLanguageSpinner()
        loadSettings()

        findViewById<Button>(R.id.btn_enable_service).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<Button>(R.id.btn_grant_overlay).setOnClickListener { requestOverlayPermission() }
        bubbleButton.setOnClickListener { toggleBubble() }
        findViewById<Button>(R.id.btn_save_settings).setOnClickListener { saveSettings() }
        findViewById<Button>(R.id.btn_translate).setOnClickListener {
            sendCommand(SwiftTranslateAccessibilityService.ACTION_TRANSLATE)
        }
        findViewById<Button>(R.id.btn_undo).setOnClickListener {
            sendCommand(SwiftTranslateAccessibilityService.ACTION_UNDO)
        }

        maybeShowDisclosure()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    // ------------------------------------------------------------------ açık rıza

    /**
     * Öne çıkan açık rıza ekranı. İptal edilemez; kullanıcı yalnızca kabul ederek
     * devam edebilir. Reddederse uygulama kapanır ve hiçbir izin istenmez.
     */
    private fun maybeShowDisclosure() {
        if (prefs.getBoolean(KEY_DISCLOSURE_ACCEPTED, false)) return

        AlertDialog.Builder(this)
            .setTitle(R.string.disclosure_title)
            .setMessage(R.string.disclosure_body)
            .setCancelable(false)
            .setPositiveButton(R.string.disclosure_accept) { _, _ ->
                prefs.edit().putBoolean(KEY_DISCLOSURE_ACCEPTED, true).apply()
                refreshStatus()
            }
            .setNegativeButton(R.string.disclosure_decline) { _, _ -> finishAffinity() }
            .show()
    }

    // ------------------------------------------------------------------ durum

    private fun refreshStatus() {
        statusAccessibility.text = getString(
            if (isAccessibilityEnabled()) R.string.status_accessibility_on
            else R.string.status_accessibility_off
        )
        statusOverlay.text = getString(
            if (Settings.canDrawOverlays(this)) R.string.status_overlay_on
            else R.string.status_overlay_off
        )
        statusBubble.text = getString(
            if (FloatingBubbleService.isRunning) R.string.status_bubble_on
            else R.string.status_bubble_off
        )
        bubbleButton.text = getString(
            if (FloatingBubbleService.isRunning) R.string.btn_stop_bubble
            else R.string.btn_start_bubble
        )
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

        requestNotificationPermissionIfNeeded()

        if (FloatingBubbleService.isRunning) {
            FloatingBubbleService.stop(this)
        } else {
            FloatingBubbleService.start(this)
        }

        // Servis durumu asenkron güncellenir; kartı kısa gecikmeyle tazele.
        window.decorView.postDelayed({ refreshStatus() }, 300)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
    }

    // ------------------------------------------------------------------ ayarlar

    private fun setupLanguageSpinner() {
        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            LanguageOptions.PRESETS.map { it.label }
        )
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        languageSpinner.adapter = adapter
    }

    private fun loadSettings() {
        endpointField.setText(
            prefs.getString(SwiftTranslateAccessibilityService.KEY_ENDPOINT, null)
                ?: BuildConfig.SWIFT_TRANSLATE_ENDPOINT
        )

        val source = prefs.getString(SwiftTranslateAccessibilityService.KEY_SOURCE_LANG, null)
        val target = prefs.getString(SwiftTranslateAccessibilityService.KEY_TARGET_LANG, null)
        languageSpinner.setSelection(LanguageOptions.indexOf(source, target))
    }

    private fun saveSettings() {
        val endpoint = endpointField.text.toString().trim()
        if (!isValidEndpoint(endpoint)) {
            toast(getString(R.string.settings_invalid_endpoint))
            return
        }

        val pair = LanguageOptions.resolve(languageSpinner.selectedItemPosition)
        prefs.edit()
            .putString(SwiftTranslateAccessibilityService.KEY_ENDPOINT, endpoint)
            .putString(SwiftTranslateAccessibilityService.KEY_SOURCE_LANG, pair.source)
            .putString(SwiftTranslateAccessibilityService.KEY_TARGET_LANG, pair.target)
            .apply()

        toast(getString(R.string.settings_saved))
    }

    /** `wss://` her zaman kabul; `ws://` yalnızca yerel geliştirme adreslerinde. */
    private fun isValidEndpoint(endpoint: String): Boolean {
        if (endpoint.startsWith("wss://")) return true
        if (!endpoint.startsWith("ws://")) return false

        val host = Uri.parse(endpoint).host.orEmpty()
        return host == "localhost" || host == "127.0.0.1" || host == "10.0.2.2"
    }

    // ------------------------------------------------------------------ komutlar

    private fun sendCommand(action: String) {
        sendBroadcast(Intent(action).setPackage(packageName))
        toast(getString(R.string.command_sent))
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val KEY_DISCLOSURE_ACCEPTED = "disclosure_accepted_v1"
        private const val REQUEST_NOTIFICATIONS = 1001
    }
}
