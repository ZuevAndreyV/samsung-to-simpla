package com.example.workoutsync

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class WorkoutSyncAccessibilityService : AccessibilityService() {

    companion object {
        private var instance: WorkoutSyncAccessibilityService? = null
        fun getInstance(): WorkoutSyncAccessibilityService? = instance
    }

    private var inspectorMode = false
    private var autoSave = false
    private val handler = Handler(Looper.getMainLooper())

    // Данные, считанные из Samsung Health
    private var workoutType = ""
    private var workoutDistance = ""
    private var workoutTimeHours = ""
    private var workoutTimeMinutes = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        LogRepository.add("Служба Accessibility подключена")
        updateSettings()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        updateSettings()

        if (inspectorMode) {
            when (event.eventType) {
                AccessibilityEvent.TYPE_VIEW_CLICKED,
                AccessibilityEvent.TYPE_VIEW_FOCUSED,
                AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> {
                    val source = event.source ?: return
                    val logMessage = """
                        |=== ЭЛЕМЕНТ ===
                        |package: ${source.packageName}
                        |class: ${source.className}
                        |viewId: ${source.viewIdResourceName ?: "null"}
                        |text: ${source.text ?: "null"}
                        |contentDescription: ${source.contentDescription ?: "null"}
                    """.trimMargin()
                    LogRepository.add(logMessage)
                }
            }
        }
    }

    override fun onInterrupt() {
        LogRepository.add("Служба прервана")
    }

    private fun updateSettings() {
        val prefs = getSharedPreferences("workout_sync_prefs", Context.MODE_PRIVATE)
        inspectorMode = prefs.getBoolean("inspector_mode", false)
        autoSave = prefs.getBoolean("auto_save", false)
    }

    // --- АВТОМАТИЗАЦИЯ ---

    fun startAutomation() {
        LogRepository.add("Открываем Samsung Health...")
        val intent = packageManager.getLaunchIntentForPackage("com.sec.android.app.shealth")
        if (intent != null) {
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            // Ждем загрузки и ищем тренировку
            handler.postDelayed({ findLatestWorkout() }, 3000)
        } else {
            LogRepository.add("ОШИБКА: Samsung Health не найден!")
        }
    }

    private fun findLatestWorkout() {
        val rootNode = rootInActiveWindow
        if (rootNode == null) {
            LogRepository.add("ОШИБКА: Нет доступа к экрану")
            return
        }

        // Ищем элементы с ID workout_total_view
        val workouts = rootNode.findAccessibilityNodeInfosByViewId("com.sec.android.app.shealth:id/workout_total_view")
        if (workouts.isNullOrEmpty()) {
            LogRepository.add("Тренировки не найдены на экране. Прокрутите вручную или откройте историю.")
            return
        }

        // Берем самую первую (верхнюю) тренировку
        val latestWorkout = workouts[0]
        val desc = latestWorkout.contentDescription?.toString() ?: ""

        if (desc.isEmpty()) {
            LogRepository.add("ОШИБКА: У тренировки нет описания")
            return
        }

        LogRepository.add("Найдена тренировка: $desc")
        
        // Парсим данные с помощью регулярных выражений
        // Пример: "Ходьба, 4,89 км, 52 мин. 34 с, 15:13, воскресенье, 29 ноября"
        try {
            val parts = desc.split(", ")
            workoutType = parts[0] // Ходьба
            
            val distanceStr = parts[1].replace(" км", "").replace(",", ".")
            workoutDistance = distanceStr // 4.89
            
            // Время может быть "52 мин. 34 с" или "1 час 36 мин. 57 с"
            val timeStr = parts[2]
            val hoursMatch = Regex("(\\d+)\\s*час").find(timeStr)
            val minsMatch = Regex("(\\d+)\\s*мин").find(timeStr)
            
            workoutTimeHours = hoursMatch?.groupValues?.get(1) ?: "0"
            workoutTimeMinutes = minsMatch?.groupValues?.get(1) ?: "0"

            LogRepository.add("Тип: $workoutType | Дистанция: $workoutDistance км | Время: $workoutTimeHours ч $workoutTimeMinutes мин")
            
            // Переходим к Simpla
            openSimpla()
            
        } catch (e: Exception) {
            LogRepository.add("ОШИБКА парсинга данных: ${e.message}")
        }
    }

    private fun openSimpla() {
        LogRepository.add("Открываем Simpla...")
        val intent = packageManager.getLaunchIntentForPackage("com.simplerun.app")
        if (intent != null) {
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            handler.postDelayed({ clickAddWorkoutButton() }, 3000)
        } else {
            LogRepository.add("ОШИБКА: Simpla не найдена!")
        }
    }

    private fun clickAddWorkoutButton() {
        LogRepository.add("Ищем кнопку добавления (btnMore)...")
        val rootNode = rootInActiveWindow ?: return
        
        val btnMore = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/btnMore")
        if (!btnMore.isNullOrEmpty()) {
            btnMore[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
            LogRepository.add("Нажали btnMore. Ждем меню...")
            
            // Ждем появления кнопки chAddCompleted
            handler.postDelayed({
                val root2 = rootInActiveWindow
                val chAdd = root2?.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/chAddCompleted")
                if (!chAdd.isNullOrEmpty()) {
                    chAdd[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    LogRepository.add("Нажали chAddCompleted. Ждем форму...")
                    handler.postDelayed({ fillDistance() }, 2000)
                } else {
                    LogRepository.add("ОШИБКА: Кнопка chAddCompleted не найдена")
                }
            }, 1500)
        } else {
            LogRepository.add("ОШИБКА: Кнопка btnMore не найдена на главном экране")
        }
    }

    private fun fillDistance() {
        val rootNode = rootInActiveWindow ?: return
        val fields = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/etValue")
        
        if (!fields.isNullOrEmpty()) {
            // Первое поле ввода с текстом "Дистанция" — это дистанция
            val distField = fields[0]
            val arguments = Bundle()
            arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutDistance)
            distField.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
            LogRepository.add("Ввели дистанцию: $workoutDistance")
            
            // Ищем поле времени (оно может быть сложным). Пока просто кликнем по экрану ввода времени.
            // В реальности нужно будет найти TextView с часами/минутами.
            LogRepository.add("ПРИМЕЧАНИЕ: Поля времени требуют отдельного кода (TimePicker).")
            
            if (autoSave) {
                LogRepository.add("Авто-сохранение включено. Ждем 3 секунды и жмем Сохранить.")
                handler.postDelayed({ clickSave() }, 3000)
            } else {
                LogRepository.add("Бот остановлен. Проверьте данные в Simpla и нажмите 'Сохранить' вручную.")
            }
        } else {
            LogRepository.add("ОШИБКА: Поле ввода дистанции (etValue) не найдено")
        }
    }

    private fun clickSave() {
        val rootNode = rootInActiveWindow ?: return
        val saveBtn = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/save")
        if (!saveBtn.isNullOrEmpty()) {
            saveBtn[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
            LogRepository.add("Нажали СОХРАНИТЬ!")
        } else {
            LogRepository.add("ОШИБКА: Кнопка сохранить не найдена")
        }
    }
}
