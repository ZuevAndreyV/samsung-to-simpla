package com.example.workoutsync

import android.accessibilityservice.AccessibilityService
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.OutputStream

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
            // Даем приложению время загрузиться (ждем 3 секунды перед первым поиском)
            handler.postDelayed({ findLatestWorkout(1) }, 3000)
        } else {
            LogRepository.add("ОШИБКА: Samsung Health не найден!")
        }
    }

    private fun findLatestWorkout(attempt: Int) {
        val rootNode = rootInActiveWindow
        if (rootNode == null) {
            if (attempt <= 10) {
                handler.postDelayed({ findLatestWorkout(attempt + 1) }, 1000)
            } else {
                LogRepository.add("ОШИБКА: Экран Samsung Health не загрузился.")
            }
            return
        }

        // Проверяем, что мы вообще в Samsung Health
        if (rootNode.packageName != "com.sec.android.app.shealth") {
            if (attempt <= 10) {
                handler.postDelayed({ findLatestWorkout(attempt + 1) }, 1000)
            }
            return
        }

        // Ищем тренировки
        val workouts = rootNode.findAccessibilityNodeInfosByViewId("com.sec.android.app.shealth:id/workout_total_view")
        
        if (workouts.isNullOrEmpty()) {
            // Если тренировок нет, возможно мы на главном экране. Пробуем найти вкладку "Тренировки".
            val tabs = rootNode.findAccessibilityNodeInfosByText("Тренировки")
            val tabsAlt = rootNode.findAccessibilityNodeInfosByText("Упражнения")
            
            if (!tabs.isNullOrEmpty()) {
                LogRepository.add("Кликаем на вкладку 'Тренировки'...")
                tabs[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
                handler.postDelayed({ findLatestWorkout(attempt + 1) }, 2000)
                return
            } else if (!tabsAlt.isNullOrEmpty()) {
                 LogRepository.add("Кликаем на вкладку 'Упражнения'...")
                 tabsAlt[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
                 handler.postDelayed({ findLatestWorkout(attempt + 1) }, 2000)
                 return
            }

            // Если не нашли ни тренировок, ни вкладок, ждем и пробуем снова
            if (attempt <= 15) {
                LogRepository.add("Ждем загрузки списка тренировок (попытка $attempt)...")
                handler.postDelayed({ findLatestWorkout(attempt + 1) }, 1500)
            } else {
                LogRepository.add("ОШИБКА: Не удалось найти тренировки. Откройте вкладку Тренировки вручную.")
            }
            return
        }

        // Ура, тренировки найдены!
        val latestWorkout = workouts[0]
        val desc = latestWorkout.contentDescription?.toString() ?: ""
        
        if (desc.isEmpty()) {
            LogRepository.add("ОШИБКА: У тренировки нет текста.")
            return
        }

        LogRepository.add("Найдена тренировка: $desc")
        
        try {
            val parts = desc.split(", ")
            workoutType = parts[0]
            workoutDistance = parts[1].replace(" км", "").replace(",", ".")
            
            val timeStr = parts[2]
            workoutTimeHours = Regex("(\\d+)\\s*час").find(timeStr)?.groupValues?.get(1) ?: "0"
            workoutTimeMinutes = Regex("(\\d+)\\s*мин").find(timeStr)?.groupValues?.get(1) ?: "0"

            LogRepository.add("Данные: $workoutType, $workoutDistance км, $workoutTimeHours ч $workoutTimeMinutes мин")
            
            // КЛИКАЕМ по тренировке, чтобы открыть её
            LogRepository.add("Открываем детали тренировки для скриншота...")
            latestWorkout.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            
            // Ждем загрузки экрана с картой (3 секунды)
            handler.postDelayed({ takeScreenAndSave() }, 3000)
            
        } catch (e: Exception) {
            LogRepository.add("ОШИБКА парсинга: ${e.message}")
            openSimpla()
        }
    }

    private fun takeScreenAndSave() {
        LogRepository.add("Делаем скриншот экрана...")
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(screenshot: ScreenshotResult) {
                val bitmap = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                screenshot.hardwareBuffer.close()
                if (bitmap != null) saveImageToGallery(bitmap) else openSimpla()
            }

            override fun onFailure(errorCode: Int) {
                LogRepository.add("ОШИБКА скриншота. Код: $errorCode")
                openSimpla()
            }
        })
    }

    private fun saveImageToGallery(bitmap: Bitmap) {
        val filename = "Route_${System.currentTimeMillis()}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, filename)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/SamsungToSimpla")
        }

        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        if (uri != null) {
            try {
                val outputStream: OutputStream? = contentResolver.openOutputStream(uri)
                if (outputStream != null) {
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 90, outputStream)
                    outputStream.close()
                    LogRepository.add("Скриншот сохранен: $filename")
                }
            } catch (e: Exception) {
                LogRepository.add("ОШИБКА сохранения фото: ${e.message}")
            }
        }
        openSimpla()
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
                } else {
                    LogRepository.add("ОШИБКА: Кнопка chAddCompleted не найдена.")
                }
            }, 1500)
        } else if (attempt <= 5) {
            LogRepository.add("Ждем загрузки Simpla (попытка $attempt)...")
            handler.postDelayed({ clickAddWorkoutButton(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: Кнопка btnMore не найдена на главном экране Simpla.")
        }
    }

    private fun fillForm() {
        val rootNode = rootInActiveWindow ?: return
        
        // 1. Вводим Дистанцию
        val fields = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/etValue")
        if (!fields.isNullOrEmpty()) {
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutDistance) }
            fields[0].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            LogRepository.add("Ввели дистанцию: $workoutDistance")
        }

        // 2. Открываем время
        val timeField = rootNode.findAccessibilityNodeInfosByText("Время")
        if (timeField != null && timeField.isNotEmpty()) {
             timeField[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
             handler.postDelayed({ fillTimePicker() }, 1500)
        } else {
            LogRepository.add("Поле времени не найдено. Сохраняем...")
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
        } else {
             LogRepository.add("ОШИБКА: Кнопка Сохранить не найдена.")
        }
    }

    private fun findCreatedWorkoutInList(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        LogRepository.add("Ищем тренировку в списке для редактирования (попытка $attempt)...")
        
        val textNodes = rootNode.findAccessibilityNodeInfosByText(workoutDistance)
        if (!textNodes.isNullOrEmpty()) {
            val latestItem = textNodes[0]
            var clickableNode = latestItem
            while (clickableNode != null && !clickableNode.isClickable) {
                clickableNode = clickableNode.parent
            }
            if (clickableNode != null) {
                clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                LogRepository.add("Открыли тренировку на редактирование.")
                handler.postDelayed({ scrollAndFindPhoto(1) }, 2000)
            } else {
                LogRepository.add("ОШИБКА: Не удалось кликнуть по тренировке.")
            }
        } else if (attempt <= 5) {
            handler.postDelayed({ findCreatedWorkoutInList(attempt + 1) }, 1500)
        } else {
            LogRepository.add("ОШИБКА: Не нашли тренировку с дистанцией $workoutDistance в списке.")
        }
    }

    private fun scrollAndFindPhoto(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val photoBtn = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/cvTrainingImage")
        
        if (!photoBtn.isNullOrEmpty()) {
            LogRepository.add("Кнопка фото найдена! Нажимаем...")
            photoBtn[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
            LogRepository.add("ОТКРЫЛАСЬ ГАЛЕРЕЯ. Выберите фото ВРУЧНУЮ и нажмите Сохранить в Simpla. ЖДУ ВАШ ЛОГ ГАЛЕРЕИ!")
        } else if (attempt <= 6) {
            LogRepository.add("Кнопка фото не видна. Прокручиваем (попытка $attempt)...")
            rootNode.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            handler.postDelayed({ scrollAndFindPhoto(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: Кнопка фото (cvTrainingImage) не найдена после 6 прокруток.")
        }
    }
}
