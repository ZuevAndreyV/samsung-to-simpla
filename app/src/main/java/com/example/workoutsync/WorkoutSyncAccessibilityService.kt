package com.example.workoutsync

import android.accessibilityservice.AccessibilityService
import android.content.Intent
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
    private val handler = Handler(Looper.getMainLooper())

    private var workoutType = ""
    private var workoutDistance = ""
    private var workoutTimeHours = "0"
    private var workoutTimeMinutes = "0"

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
    }

    // --- АВТОМАТИЗАЦИЯ ---

    fun startAutomation() {
        LogRepository.add("Открываем Samsung Health...")
        val intent = packageManager.getLaunchIntentForPackage("com.sec.android.app.shealth")
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            handler.postDelayed({ findLatestWorkout(1) }, 3000)
        } else {
            LogRepository.add("ОШИБКА: Samsung Health не найден!")
        }
    }

    private fun findLatestWorkout(attempt: Int) {
        val rootNode = rootInActiveWindow
        if (rootNode == null || rootNode.packageName != "com.sec.android.app.shealth") {
            if (attempt <= 15) handler.postDelayed({ findLatestWorkout(attempt + 1) }, 1000)
            else LogRepository.add("ОШИБКА: Samsung Health не загрузился.")
            return
        }

        val workouts = rootNode.findAccessibilityNodeInfosByViewId("com.sec.android.app.shealth:id/workout_total_view")
        if (!workouts.isNullOrEmpty()) {
            LogRepository.add("Список тренировок найден на экране!")
            processWorkout(workouts[0])
            return
        }

        val weekTile = rootNode.findAccessibilityNodeInfosByText("Тренировки на этой неделе")
        if (!weekTile.isNullOrEmpty()) {
            LogRepository.add("Нашли плашку 'Тренировки на этой неделе'. Нажимаем...")
            clickNodeAndRetry(weekTile[0], attempt)
            return
        }

        val activityTabs = rootNode.findAccessibilityNodeInfosByText("Активность")
        val workoutTabs = rootNode.findAccessibilityNodeInfosByText("Тренировки")
        val targetTabList = if (!activityTabs.isNullOrEmpty()) activityTabs else workoutTabs

        if (!targetTabList.isNullOrEmpty()) {
            LogRepository.add("Нашли вкладку. Нажимаем...")
            clickNodeAndRetry(targetTabList[0], attempt)
            return
        }

        if (attempt <= 15) {
            LogRepository.add("Ждем загрузки (попытка $attempt)...")
            handler.postDelayed({ findLatestWorkout(attempt + 1) }, 1500)
        }
    }

    private fun clickNodeAndRetry(node: AccessibilityNodeInfo, attempt: Int) {
        var clickableNode: AccessibilityNodeInfo? = node
        while (clickableNode != null && !clickableNode.isClickable) {
            clickableNode = clickableNode.parent
        }
        
        if (clickableNode != null) clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        else node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        
        handler.postDelayed({ findLatestWorkout(attempt + 1) }, 2000)
    }

    private fun processWorkout(workoutNode: AccessibilityNodeInfo) {
        val desc = workoutNode.contentDescription?.toString() ?: ""
        if (desc.isEmpty()) return

        LogRepository.add("Найдена тренировка: $desc")
        
        try {
            val parts = desc.split(", ")
            workoutType = parts[0]
            workoutDistance = parts[1].replace(" км", "").replace(",", ".")
            
            val timeStr = parts[2]
            workoutTimeHours = Regex("(\\d+)\\s*час").find(timeStr)?.groupValues?.get(1) ?: "0"
            workoutTimeMinutes = Regex("(\\d+)\\s*мин").find(timeStr)?.groupValues?.get(1) ?: "0"

            LogRepository.add("Данные: $workoutType, $workoutDistance км, $workoutTimeHours ч $workoutTimeMinutes мин")
            
            LogRepository.add("Открываем детали тренировки...")
            workoutNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            
            handler.postDelayed({ clickShareButton(1) }, 3000)
            
        } catch (e: Exception) {
            LogRepository.add("ОШИБКА парсинга: ${e.message}")
            openSimpla()
        }
    }

    private fun clickShareButton(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return

        val shareBtn = rootNode.findAccessibilityNodeInfosByViewId("com.sec.android.app.shealth:id/exercise_workout_result_share_button")
        
        if (!shareBtn.isNullOrEmpty()) {
            LogRepository.add("Нашли кнопку 'Поделиться'. Нажимаем...")
            shareBtn[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
            
            // Ждем открытия меню с выбором "Карта/график"
            handler.postDelayed({ clickMapGraphTab(1) }, 2000)
            
        } else if (attempt <= 5) {
            LogRepository.add("Ждем загрузки экрана тренировки (попытка $attempt)...")
            handler.postDelayed({ clickShareButton(attempt + 1) }, 1000)
        } else {
            LogRepository.add("Кнопка 'Поделиться' не найдена. Пробуем прокрутить вниз...")
            rootNode.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            handler.postDelayed({ clickShareButton(1) }, 1000)
        }
    }

    private fun clickMapGraphTab(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val mapTab = rootNode.findAccessibilityNodeInfosByText("Карта/график")

        if (!mapTab.isNullOrEmpty()) {
            LogRepository.add("Нашли вкладку 'Карта/график'. Нажимаем...")
            mapTab[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
            handler.postDelayed({ clickSaveImageButton(1) }, 2000)
        } else if (attempt <= 5) {
            handler.postDelayed({ clickMapGraphTab(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: Не нашли 'Карта/график'. Возможно, вкладка уже активна.")
            clickSaveImageButton(1) // Пробуем сразу нажать сохранить
        }
    }

    private fun clickSaveImageButton(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val saveBtnText = rootNode.findAccessibilityNodeInfosByText("Сохранить")
        val saveBtnDesc = rootNode.findAccessibilityNodeInfosByText("Сохранить изображение")

        val targetBtn = saveBtnText?.firstOrNull() ?: saveBtnDesc?.firstOrNull()

        if (targetBtn != null) {
            LogRepository.add("Нашли кнопку 'Сохранить'. Нажимаем...")
            var clickableNode: AccessibilityNodeInfo? = targetBtn
            while (clickableNode != null && !clickableNode.isClickable) {
                clickableNode = clickableNode.parent
            }
            if (clickableNode != null) clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            else targetBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)

            LogRepository.add("Картинка сохраняется в галерею. Ждем 3 секунды и идем в Simpla...")
            // Даем время системе сохранить фото и закрыть меню
            handler.postDelayed({ openSimpla() }, 3000)

        } else if (attempt <= 5) {
            handler.postDelayed({ clickSaveImageButton(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: Кнопка 'Сохранить' не найдена. Идем в Simpla без фото.")
            openSimpla()
        }
    }

    private fun openSimpla() {
        LogRepository.add("Открываем Simpla...")
        val intent = packageManager.getLaunchIntentForPackage("com.simplerun.app")
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            handler.postDelayed({ clickAddWorkoutButton(1) }, 3000)
        }
    }

    private fun clickAddWorkoutButton(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val btnMore = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/btnMore")
        
        if (!btnMore.isNullOrEmpty()) {
            btnMore[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
            handler.postDelayed({
                val chAdd = rootInActiveWindow?.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/chAddCompleted")
                if (!chAdd.isNullOrEmpty()) {
                    chAdd[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    handler.postDelayed({ fillForm() }, 2000)
                }
            }, 1500)
        } else if (attempt <= 5) {
            handler.postDelayed({ clickAddWorkoutButton(attempt + 1) }, 1000)
        }
    }

    private fun fillForm() {
        val rootNode = rootInActiveWindow ?: return
        
        val fields = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/etValue")
        if (!fields.isNullOrEmpty()) {
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutDistance) }
            fields[0].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            LogRepository.add("Ввели дистанцию: $workoutDistance")
        }

        val timeField = rootNode.findAccessibilityNodeInfosByText("Время")
        if (timeField != null && timeField.isNotEmpty()) {
             timeField[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
             handler.postDelayed({ fillTimePicker() }, 1500)
        } else {
            clickSaveAndReopen()
        }
    }

    private fun fillTimePicker() {
        val rootNode = rootInActiveWindow ?: return
        try {
            val hourField = rootNode.findAccessibilityNodeInfosByViewId("android:id/input_hour")
            val minField = rootNode.findAccessibilityNodeInfosByViewId("android:id/input_minute")

            if (!hourField.isNullOrEmpty() && !minField.isNullOrEmpty()) {
                val argsH = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutTimeHours) }
                hourField[0].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, argsH)
                
                val argsM = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutTimeMinutes) }
                minField[0].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, argsM)
                
                LogRepository.add("Ввели время: $workoutTimeHours:$workoutTimeMinutes")
                
                val okBtn = rootNode.findAccessibilityNodeInfosByViewId("android:id/button1")
                if (!okBtn.isNullOrEmpty()) okBtn[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
                else performGlobalAction(GLOBAL_ACTION_BACK)
            }
        } catch (e: Exception) {
            LogRepository.add("ОШИБКА ввода времени: ${e.message}")
        }
        handler.postDelayed({ clickSaveAndReopen() }, 1500)
    }

    private fun clickSaveAndReopen() {
        val rootNode = rootInActiveWindow ?: return
        val saveBtn = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/save")
        if (!saveBtn.isNullOrEmpty()) {
            saveBtn[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
            LogRepository.add("Нажали СОХРАНИТЬ. Ждем возврата в меню...")
            handler.postDelayed({ findCreatedWorkoutInList(1) }, 3000)
        }
    }

    private fun findCreatedWorkoutInList(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        
        val textNodes = rootNode.findAccessibilityNodeInfosByText(workoutDistance)
        if (!textNodes.isNullOrEmpty()) {
            var clickableNode: AccessibilityNodeInfo? = textNodes[0]
            while (clickableNode != null && !clickableNode.isClickable) {
                clickableNode = clickableNode.parent
            }
            if (clickableNode != null) {
                clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                LogRepository.add("Открыли тренировку на редактирование.")
                handler.postDelayed({ scrollAndFindPhoto(1) }, 2000)
            }
        } else if (attempt <= 5) {
            handler.postDelayed({ findCreatedWorkoutInList(attempt + 1) }, 1500)
        }
    }

    private fun scrollAndFindPhoto(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val photoBtn = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/cvTrainingImage")
        
        if (!photoBtn.isNullOrEmpty()) {
            LogRepository.add("Кнопка фото найдена! Нажимаем...")
            photoBtn[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
            LogRepository.add("ОТКРЫЛАСЬ ГАЛЕРЕЯ. СДЕЛАЙТЕ ФОТО ЛОГА ИНСПЕКТОРА!")
        } else if (attempt <= 6) {
            LogRepository.add("Кнопка фото не видна. Прокручиваем...")
            rootNode.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            handler.postDelayed({ scrollAndFindPhoto(attempt + 1) }, 1000)
        }
    }
}
