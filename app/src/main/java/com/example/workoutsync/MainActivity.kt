package com.example.workoutsync

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var logTextView: TextView
    private lateinit var scrollView: ScrollView
    private lateinit var inspectorSwitch: Switch
    private lateinit var enableServiceButton: Button
    private lateinit var clearLogButton: Button
    private lateinit var copyLogButton: Button
    private lateinit var shareLogButton: Button
    
    private val handler = Handler(Looper.getMainLooper())
    private var lastLogCount = -1

    // Обновляем лог раз в секунду, но только если появились новые записи
    private val updateLogRunnable = object : Runnable {
        override fun run() {
            val logs = LogRepository.getLogs()
            if (logs.size != lastLogCount) {
                lastLogCount = logs.size
                logTextView.text = logs.joinToString("\n")
                // Мягкая прокрутка вниз только при обновлении
                scrollView.post {
                    scrollView.fullScroll(ScrollView.FOCUS_DOWN)
                }
            }
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        logTextView = findViewById(R.id.logTextView)
        scrollView = findViewById(R.id.scrollView)
        inspectorSwitch = findViewById(R.id.inspectorSwitch)
        enableServiceButton = findViewById(R.id.enableServiceButton)
        clearLogButton = findViewById(R.id.clearLogButton)
        copyLogButton = findViewById(R.id.copyLogButton)
        shareLogButton = findViewById(R.id.shareLogButton)

        val prefs = getSharedPreferences("workout_sync_prefs", Context.MODE_PRIVATE)
        inspectorSwitch.isChecked = prefs.getBoolean("inspector_mode", false)

        inspectorSwitch.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("inspector_mode", isChecked).apply()
            LogRepository.add("Инспектор: ${if (isChecked) "ВКЛ" else "ВЫКЛ"}")
        }

        enableServiceButton.setOnClickListener {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            startActivity(intent)
        }

        clearLogButton.setOnClickListener {
            LogRepository.clear()
            lastLogCount = -1
            updateLogRunnable.run() // Принудительно обновить экран
        }

        copyLogButton.setOnClickListener {
            val logText = LogRepository.getLogs().joinToString("\n")
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("Workout Sync Log", logText)
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "Лог скопирован в буфер обмена", Toast.LENGTH_SHORT).show()
        }

        shareLogButton.setOnClickListener {
            val logText = LogRepository.getLogs().joinToString("\n")
            val sendIntent: Intent = Intent().apply {
                action = Intent.ACTION_SEND
                putExtra(Intent.EXTRA_TEXT, logText)
                type = "text/plain"
            }
            val shareIntent = Intent.createChooser(sendIntent, "Отправить лог через...")
            startActivity(shareIntent)
        }

        updateServiceStatus()
    }

    override fun onResume() {
        super.onResume()
        updateServiceStatus()
        handler.post(updateLogRunnable)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(updateLogRunnable)
    }

    private fun updateServiceStatus() {
        val isEnabled = isAccessibilityServiceEnabled()
        if (isEnabled) {
            enableServiceButton.text = "Служба Accessibility включена"
            enableServiceButton.isEnabled = false
        } else {
            enableServiceButton.text = "Включить службу Accessibility"
            enableServiceButton.isEnabled = true
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabledServices = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        for (service in enabledServices) {
            val serviceInfo = service.resolveInfo.serviceInfo
            if (serviceInfo.packageName == packageName && serviceInfo.name == WorkoutSyncAccessibilityService::class.java.name) {
                return true
            }
        }
        return false
    }
}

object LogRepository {
    private val logs = mutableListOf<String>()
    private const val MAX_LOGS = 500

    @Synchronized
    fun add(message: String) {
        val timestamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        logs.add("[$timestamp] $message")
        if (logs.size > MAX_LOGS) {
            logs.removeAt(0)
        }
    }

    @Synchronized
    fun getLogs(): List<String> = logs.toList()

    @Synchronized
    fun clear() {
        logs.clear()
    }
}
