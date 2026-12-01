package com.example.workoutsync

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var includeYesterdayCheckbox: CheckBox
    private lateinit var logTextView: TextView
    private lateinit var logScrollView: ScrollView
    private lateinit var inspectorSwitch: Switch

    private val logListener: () -> Unit = {
        runOnUiThread {
            logTextView.text = LogRepository.getAllText()
            logScrollView.post { logScrollView.fullScroll(View.FOCUS_DOWN) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        includeYesterdayCheckbox = findViewById(R.id.includeYesterdayCheckbox)
        logTextView = findViewById(R.id.logTextView)
        logScrollView = findViewById(R.id.logScrollView)
        inspectorSwitch = findViewById(R.id.inspectorSwitch)

        // По умолчанию галочка "Вчера" всегда снята при открытии
        includeYesterdayCheckbox.isChecked = false

        inspectorSwitch.isChecked = LogRepository.inspectorMode
        inspectorSwitch.setOnCheckedChangeListener { _, isChecked ->
            LogRepository.inspectorMode = isChecked
            LogRepository.add("Инспектор: ${if (isChecked) "ВКЛ" else "ВЫКЛ"}")
        }

        findViewById<Button>(R.id.accessibilityButton).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.startButton).setOnClickListener {
            if (!isAccessibilityServiceEnabled()) {
                Toast.makeText(this, "Сначала включите службу в настройках!", Toast.LENGTH_LONG).show()
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                return@setOnClickListener
            }

            val days = if (includeYesterdayCheckbox.isChecked) 2 else 1
            val prefs = getSharedPreferences("workout_sync_prefs", Context.MODE_PRIVATE)
            prefs.edit().putInt("sync_days_period", days).apply()

            val modeLabel = if (days == 2) "сегодня + вчера" else "только за сегодня"
            LogRepository.add("=== ЗАПУСК ПЕРЕНОСА ($modeLabel) ===")

            val service = WorkoutSyncAccessibilityService.getInstance()
            if (service != null) {
                service.startSync(days)
            } else {
                Toast.makeText(this, "Перезапустите службу в настройках!", Toast.LENGTH_LONG).show()
            }
        }

        findViewById<Button>(R.id.stopButton).setOnClickListener {
            WorkoutSyncAccessibilityService.getInstance()?.stopSync()
        }

        findViewById<Button>(R.id.clearHistoryButton).setOnClickListener {
            SyncedWorkoutsStore.clearAll(this)
            LogRepository.add("База перенесенных тренировок очищена.")
            Toast.makeText(this, "История переносов очищена", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.copyLogButton).setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("WorkoutSync Log", LogRepository.getAllText()))
            Toast.makeText(this, "Лог скопирован", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.shareLogButton).setOnClickListener {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "WorkoutSync Log")
                putExtra(Intent.EXTRA_TEXT, LogRepository.getAllText())
            }
            startActivity(Intent.createChooser(sendIntent, "Отправить лог"))
        }

        findViewById<Button>(R.id.clearLogButton).setOnClickListener {
            LogRepository.clear()
        }
    }

    override fun onResume() {
        super.onResume()
        updateServiceStatus()
        LogRepository.setListener(logListener)
        logTextView.text = LogRepository.getAllText()
    }

    override fun onPause() {
        super.onPause()
        LogRepository.setListener(null)
    }

    private fun updateServiceStatus() {
        val enabled = isAccessibilityServiceEnabled()
        statusText.text = if (enabled) {
            "Статус службы: ✅ ВКЛЮЧЕНА"
        } else {
            "Статус службы: ❌ ВЫКЛЮЧЕНА"
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val expectedService = "$packageName/${WorkoutSyncAccessibilityService::class.java.canonicalName}"
        val settingValue = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(settingValue)
        while (splitter.hasNext()) {
            if (splitter.next().equals(expectedService, ignoreCase = true)) {
                return true
            }
        }
        return false
    }
}
