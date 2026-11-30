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
import android.text.Editable
import android.text.TextWatcher
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var logTextView: TextView
    private lateinit var scrollView: ScrollView
    private lateinit var daysPeriodEdit: EditText
    private lateinit var inspectorSwitch: Switch
    private lateinit var autoSaveSwitch: Switch
    private lateinit var enableServiceButton: Button
    private lateinit var clearHistoryButton: Button
    private lateinit var clearLogButton: Button
    private lateinit var copyLogButton: Button
    private lateinit var shareLogButton: Button
    private lateinit var startSyncButton: Button

    private val handler = Handler(Looper.getMainLooper())
    private var lastLogCount = -1

    private val updateLogRunnable = object : Runnable {
        override fun run() {
            val logs = LogRepository.getLogs()
            if (logs.size != lastLogCount) {
                lastLogCount = logs.size
                logTextView.text = logs.joinToString("\n")
                scrollView.post { scrollView.fullScroll(ScrollView.FOCUS_DOWN) }
            }
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        logTextView = findViewById(R.id.logTextView)
        scrollView = findViewById(R.id.scrollView)
        daysPeriodEdit = findViewById(R.id.daysPeriodEdit)
        inspectorSwitch = findViewById(R.id.inspectorSwitch)
        autoSaveSwitch = findViewById(R.id.autoSaveSwitch)
        enableServiceButton = findViewById(R.id.enableServiceButton)
        clearHistoryButton = findViewById(R.id.clearHistoryButton)
        clearLogButton = findViewById(R.id.clearLogButton)
        copyLogButton = findViewById(R.id.copyLogButton)
        shareLogButton = findViewById(R.id.shareLogButton)
        startSyncButton = findViewById(R.id.startSyncButton)

        logTextView.setOnLongClickListener {
            WorkoutSyncAccessibilityService.getInstance()?.dumpActiveWindowTree()
            Toast.makeText(this, "Дамп дерева записан в лог", Toast.LENGTH_SHORT).show()
            true
        }

        val prefs = getSharedPreferences("workout_sync_prefs", Context.MODE_PRIVATE)
        val savedDays = prefs.getInt("sync_days_period", 2)
        daysPeriodEdit.setText(savedDays.toString())
        inspectorSwitch.isChecked = prefs.getBoolean("inspector_mode", false)
        autoSaveSwitch.isChecked = prefs.getBoolean("auto_save", false)

        // >>> ИСПРАВЛЕНИЕ #1: синхронизируем inspectorMode в LogRepository при старте
        LogRepository.inspectorMode = prefs.getBoolean("inspector_mode", false)

        daysPeriodEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val days = s?.toString()?.toIntOrNull()?.coerceIn(1, 365) ?: 2
                prefs.edit().putInt("sync_days_period", days).apply()
            }
        })

        inspectorSwitch.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("inspector_mode", isChecked).apply()
            // >>> ИСПРАВЛЕНИЕ #2: обновляем флаг в LogRepository
            LogRepository.inspectorMode = isChecked
            LogRepository.add("Инспектор: ${if (isChecked) "ВКЛ" else "ВЫКЛ"}")
        }

        autoSaveSwitch.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("auto_save", isChecked).apply()
        }

        clearHistoryButton.setOnClickListener {
            SyncedWorkoutsStore.clear(this)
            LogRepository.add("База перенесенных тренировок очищена.")
            Toast.makeText(this, "База перенесенных очищена", Toast.LENGTH_SHORT).show()
        }

        startSyncButton.setOnClickListener {
            if (!isAccessibilityServiceEnabled()) {
                Toast.makeText(this, "Сначала включите службу Accessibility!", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val days = daysPeriodEdit.text.toString().toIntOrNull()?.coerceIn(1, 365) ?: 2
            prefs.edit().putInt("sync_days_period", days).apply()
            LogRepository.add("=== ЗАПУСК ПЕРЕНОСА (период: $days дн.) ===")
            WorkoutSyncAccessibilityService.getInstance()?.startAutomation()
            moveTaskToBack(true)
        }

        enableServiceButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        clearLogButton.setOnClickListener {
            LogRepository.clear()
            lastLogCount = -1
            updateLogRunnable.run()
        }

        copyLogButton.setOnClickListener {
            val logText = LogRepository.getLogs().joinToString("\n")
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Log", logText))
            Toast.makeText(this, "Лог скопирован", Toast.LENGTH_SHORT).show()
        }

        shareLogButton.setOnClickListener {
            val logText = LogRepository.getLogs().joinToString("\n")
            val sendIntent = Intent().apply {
                action = Intent.ACTION_SEND
                putExtra(Intent.EXTRA_TEXT, logText)
                type = "text/plain"
            }
            startActivity(Intent.createChooser(sendIntent, "Отправить лог"))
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
        enableServiceButton.text = if (isEnabled) "Служба ВКЛ" else "Включить службу"
        enableServiceButton.isEnabled = !isEnabled
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabledServices = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        for (service in enabledServices) {
            val serviceInfo = service.resolveInfo.serviceInfo
            if (serviceInfo.packageName == packageName &&
                serviceInfo.name == WorkoutSyncAccessibilityService::class.java.name) return true
        }
        return false
    }
}

object SyncedWorkoutsStore {
    private const val PREF_NAME = "synced_workouts_db"
    private const val KEY_SET = "synced_signatures"

    fun isSynced(context: Context, signature: String): Boolean {
        val set = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_SET, emptySet()) ?: emptySet()
        return set.contains(signature)
    }

    fun markSynced(context: Context, signature: String) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val current = prefs.getStringSet(KEY_SET, emptySet())?.toMutableSet() ?: mutableSetOf()
        current.add(signature)
        prefs.edit().putStringSet(KEY_SET, current).apply()
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().clear().apply()
    }
}

object LogRepository {
    private val logs = mutableListOf<String>()
    private const val MAX_LOGS = 500

    // >>> ИСПРАВЛЕНИЕ #3: добавлено поле, которое ожидает сервис
    var inspectorMode: Boolean = false

    @Synchronized
    fun add(message: String) {
        val timestamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        logs.add("[$timestamp] $message")
        if (logs.size > MAX_LOGS) logs.removeAt(0)
    }

    @Synchronized
    fun getLogs(): List<String> = logs.toList()

    @Synchronized
    fun clear() { logs.clear() }
}
