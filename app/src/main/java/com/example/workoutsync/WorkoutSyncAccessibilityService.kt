# Служба автоматического переноса тренировок Samsung Health → Simpla

Документация и актуальный исходный код файла `WorkoutSyncAccessibilityService.kt` с подробными комментариями для продолжения разработки.

## Общая архитектура и текущее состояние проекта

* **Стек технологий.** Android-приложение на языке Kotlin без сторонних зависимостей, использующее системную службу `AccessibilityService` (`com.example.workoutsync`).
* **Этап 1 (Samsung Health — готов).** Робот сбрасывает окна, открывает Samsung Health, считывает параметры последней тренировки (тип, дистанцию, время старта, длительность), переходит в «Поделиться» → «Карта/график» и сохраняет скриншот маршрута.
* **Этап 2 (Simpla, создание карточки — готов).** Робот выполняет принудительный чистый запуск Simpla с главного экрана (`FLAG_ACTIVITY_CLEAR_TASK`), открывает «Мой день» → `+` → «Добавить выполненную», вводит время старта через клавиатуру, выставляет длительность в барабанах `NumberPicker`, вводит дистанцию и нажимает «СОХРАНИТЬ».
* **Этап 3 (Прикрепление фото карты — реализован, требует проверки в галерее).** После сохранения робот находит карточку по точной длительности (например, `34:10`) или округленной до 1 знака дистанции (`3.3`), нажимает `три точки` → `Редактировать` → `Добавить фото` → `Галерея` → выбирает первую картинку → `ГОТОВО` → `СОХРАНИТЬ`.

---

## Исходный код `WorkoutSyncAccessibilityService.kt`

```kotlin
package com.example.workoutsync

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Служба автоматического переноса тренировок из Samsung Health в Simpla.
 *
 * ЭТАПЫ РАБОТЫ РОБОТА:
 * 1. Сброс открытых окон и запуск Samsung Health.
 * 2. Поиск последней тренировки, чтение типа, дистанции, времени старта и длительности.
 * 3. Переход в "Поделиться" -> "Карта/график" -> сохранение картинки маршрута в галерею.
 * 4. Принудительный чистый запуск Simpla с главного экрана (сброс старой задачи).
 * 5. Ввод времени начала (через клавиатуру), длительности (через барабаны NumberPicker) и дистанции.
 * 6. Сохранение тренировки, поиск её в списке по точной длительности (например, "34:10")
 *    или округленной дистанции до 1 знака, нажатие "три точки" -> "Редактировать".
 * 7. Нажатие "Добавить фото" -> "Галерея" -> выбор первой картинки -> "ГОТОВО" -> "СОХРАНИТЬ".
 */
class WorkoutSyncAccessibilityService : AccessibilityService() {

    companion object {
        private var instance: WorkoutSyncAccessibilityService? = null
        fun getInstance(): WorkoutSyncAccessibilityService? = instance
    }

    private var inspectorMode = false
    private val handler = Handler(Looper.getMainLooper())

    // Данные последней тренировки из Samsung Health
    private var workoutType = ""
    private var workoutDistance = ""
    private var startHour = "12"
    private var startMinute = "00"
    private var durationHours = 0
    private var durationMinutes = 0
    private var durationSeconds = 0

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
                    val rect = Rect()
                    source.getBoundsInScreen(rect)
                    val logMessage = """
                        |=== ЭЛЕМЕНТ ===
                        |package: ${source.packageName}
                        |class: ${source.className}
                        |viewId: ${source.viewIdResourceName ?: "null"}
                        |text: ${source.text ?: "null"}
                        |contentDescription: ${source.contentDescription ?: "null"}
                        |bounds: [${rect.left},${rect.top}][${rect.right},${rect.bottom}]
                    """.trimMargin()
                    LogRepository.add(logMessage)
                }
            }
        }
    }

    fun dumpActiveWindowTree() {
        val root = rootInActiveWindow ?: return
        LogRepository.add("=== ДАМП ДЕРЕВА (${root.packageName}) ===")
        dumpNode(root, 0)
        LogRepository.add("=== КОНЕЦ ДАМПА ===")
    }

    private fun dumpNode(node: AccessibilityNodeInfo, depth: Int) {
        val indent = "  ".repeat(depth)
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val line = buildString {
            append(indent).append("└ ")
            append(node.className?.toString()?.substringAfterLast('.') ?: "?")
            node.viewIdResourceName?.let { append(" id=$it") }
            node.text?.let { if (it.isNotEmpty()) append(" text=\"$it\"") }
            node.contentDescription?.let { if (it.isNotEmpty()) append(" desc=\"$it\"") }
            if (node.isClickable) append(" CLICKABLE")
            append(" [${rect.left},${rect.top}][${rect.right},${rect.bottom}]")
        }
        LogRepository.add(line)
        if (depth > 25) return
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { dumpNode(it, depth + 1) }
        }
    }

    override fun onInterrupt() {
        LogRepository.add("Служба прервана")
    }

    private fun updateSettings() {
        val prefs = getSharedPreferences("workout_sync_prefs", Context.MODE_PRIVATE)
        inspectorMode = prefs.getBoolean("inspector_mode", false)
    }

    // ==================== ЭТАП 1: SAMSUNG HEALTH ====================

    fun startAutomation() {
        LogRepository.add("Сброс открытых окон...")
        resetApps {
            LogRepository.add("Открываем Samsung Health...")
            val intent = packageManager.getLaunchIntentForPackage("com.sec.android.app.shealth")
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                startActivity(intent)
                handler.postDelayed({ findLatestWorkout(1) }, 4000)
            } else {
                LogRepository.add("ОШИБКА: Samsung Health не найден!")
            }
        }
    }

    private fun resetApps(onComplete: () -> Unit) {
        var pressCount = 0
        fun pressBack() {
            if (pressCount < 6) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                pressCount++
                handler.postDelayed({ pressBack() }, 300)
            } else {
                performGlobalAction(GLOBAL_ACTION_HOME)
                handler.postDelayed(onComplete, 1000)
            }
        }
        pressBack()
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
            processWorkout(workouts.first())
            return
        }

        val weekTile = rootNode.findAccessibilityNodeInfosByText("Тренировки на этой неделе")
        if (!weekTile.isNullOrEmpty()) {
            LogRepository.add("Нашли плашку 'Тренировки на этой неделе'. Нажимаем...")
            clickNodeAndRetry(weekTile.first(), attempt)
            return
        }

        val activityTabs = rootNode.findAccessibilityNodeInfosByText("Активность")
        if (!activityTabs.isNullOrEmpty()) {
            for (tab in activityTabs) {
                if (tab.isClickable || tab.parent?.isClickable == true) {
                    LogRepository.add("Нашли вкладку 'Активность'. Нажимаем...")
                    clickNodeAndRetry(tab, attempt)
                    return
                }
            }
        }

        if (attempt <= 15) {
            handler.postDelayed({ findLatestWorkout(attempt + 1) }, 1500)
        } else {
            LogRepository.add("ОШИБКА: список тренировок в Samsung Health не найден.")
        }
    }

    private fun clickNodeAndRetry(node: AccessibilityNodeInfo, attempt: Int) {
        performClickUpwards(node)
        handler.postDelayed({ findLatestWorkout(attempt + 1) }, 2500)
    }

    private fun processWorkout(workoutNode: AccessibilityNodeInfo) {
        val desc = workoutNode.contentDescription?.toString() ?: ""
        if (desc.isEmpty()) return

        LogRepository.add("Найдена тренировка: $desc")

        try {
            val parts = desc.split(", ")
            workoutType = parts.getOrElse(0) { "" }
            workoutDistance = parts.getOrElse(1) { "0" }.replace(" км", "").replace(",", ".").trim()

            // Разбор длительности (например: "34 мин. 10 с" или "1 час 15 мин. 20 с")
            val durationStr = parts.getOrElse(2) { "" }
            durationHours = Regex("(\\d+)\\s*час").find(durationStr)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            durationMinutes = Regex("(\\d+)\\s*мин").find(durationStr)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            durationSeconds = Regex("(\\d+)\\s*с(?:\\b|\\.|\\s|$)").find(durationStr)?.groupValues?.get(1)?.toIntOrNull() ?: 0

            // Разбор времени старта (например: "13:01")
            val timeMatch = Regex("\\b(\\d{1,2}):(\\d{2})\\b").find(desc)
            if (timeMatch != null) {
                startHour = timeMatch.groupValues[1].padStart(2, '0')
                startMinute = timeMatch.groupValues[2].padStart(2, '0')
            }

            LogRepository.add("Данные: $workoutType, $workoutDistance км, старт $startHour:$startMinute, длит. $durationHours ч $durationMinutes мин $durationSeconds с")
            workoutNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            handler.postDelayed({ clickShareButton(1) }, 3000)
        } catch (e: Exception) {
            LogRepository.add("ОШИБКА парсинга: ${e.message}")
            openSimplaClean()
        }
    }

    private fun clickShareButton(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val shareBtn = rootNode.findAccessibilityNodeInfosByViewId("com.sec.android.app.shealth:id/exercise_workout_result_share_button")

        if (!shareBtn.isNullOrEmpty()) {
            LogRepository.add("Нашли кнопку 'Поделиться'. Нажимаем...")
            shareBtn.first().performAction(AccessibilityNodeInfo.ACTION_CLICK)
            handler.postDelayed({ clickMapGraphTab(1) }, 3000)
        } else if (attempt <= 15) {
            handler.postDelayed({ clickShareButton(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: кнопка 'Поделиться' не найдена.")
            openSimplaClean()
        }
    }

    private fun clickMapGraphTab(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        var mapTab = rootNode.findAccessibilityNodeInfosByText("Карта/график")
        if (mapTab.isNullOrEmpty()) mapTab = rootNode.findAccessibilityNodeInfosByText("Карта")

        if (!mapTab.isNullOrEmpty()) {
            LogRepository.add("Нашли вкладку 'Карта/график'. Нажимаем...")
            performClickUpwards(mapTab.first())
            handler.postDelayed({ clickSaveImageButton(1) }, 2500)
        } else if (attempt <= 30) {
            handler.postDelayed({ clickMapGraphTab(attempt + 1) }, 1000)
        } else {
            clickSaveImageButton(1)
        }
    }

    private fun clickSaveImageButton(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return

        val saveNode = findNodeByTextOrDescContains(rootNode, "Сохранить")
        if (saveNode != null && performClickUpwards(saveNode)) {
            LogRepository.add("Нажали 'Сохранить' по тексту. Переходим в Simpla...")
            handler.postDelayed({ openSimplaClean() }, 3000)
            return
        }

        // Резервный клик по центру нижней панели на уровне кнопки "Отмена"
        val cancelNodes = rootNode.findAccessibilityNodeInfosByText("Отмена")
        if (!cancelNodes.isNullOrEmpty()) {
            val cancelRect = Rect()
            cancelNodes.first().getBoundsInScreen(cancelRect)
            if (cancelRect.centerY() > 0) {
                val screenWidth = resources.displayMetrics.widthPixels
                val tapX = screenWidth / 2f
                val tapY = cancelRect.centerY().toFloat()
                LogRepository.add("Нажимаем 'Сохранить' по центру панели [$tapX, $tapY]...")
                tapAt(tapX, tapY)
                handler.postDelayed({ openSimplaClean() }, 3000)
                return
            }
        }

        if (attempt <= 15) {
            handler.postDelayed({ clickSaveImageButton(attempt + 1) }, 1000)
        } else {
            LogRepository.add("Кнопка 'Сохранить' не найдена. Переходим в Simpla...")
            openSimplaClean()
        }
    }

    // ==================== ЭТАП 2: ЧИСТЫЙ ЗАПУСК SIMPLA ====================

    /**
     * Принудительный сброс открытых окон перед запуском Simpla,
     * чтобы приложение всегда открывалось с главного экрана.
     */
    private fun openSimplaClean() {
        LogRepository.add("Чистый запуск Simpla с главного экрана...")
        resetApps {
            val intent = packageManager.getLaunchIntentForPackage("com.simplerun.app")
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                startActivity(intent)
                handler.postDelayed({ clickMyDayTab(1) }, 3500)
            } else {
                LogRepository.add("ОШИБКА: Simpla не найден!")
            }
        }
    }

    private fun clickMyDayTab(attempt: Int) {
        val rootNode = rootInActiveWindow
        if (rootNode == null) {
            if (attempt <= 10) handler.postDelayed({ clickMyDayTab(attempt + 1) }, 1000)
            return
        }

        val myDayById = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/main_my_day_events")
        if (!myDayById.isNullOrEmpty()) {
            LogRepository.add("Нажимаем вкладку 'Мой день'...")
            performClickUpwards(myDayById.first())
            handler.postDelayed({ clickPlusButton(1) }, 2000)
            return
        }

        if (attempt <= 10) {
            handler.postDelayed({ clickMyDayTab(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: вкладка 'Мой день' не найдена.")
        }
    }

    private fun clickPlusButton(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return

        val addEventBtn = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/addEvent")
        if (!addEventBtn.isNullOrEmpty()) {
            LogRepository.add("Нажимаем '+' (addEvent)...")
            performClickUpwards(addEventBtn.first())
            handler.postDelayed({ findAddCompleted(1) }, 1500)
            return
        }

        if (attempt <= 8) {
            handler.postDelayed({ clickPlusButton(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: кнопка '+' не найдена.")
        }
    }

    private fun findAddCompleted(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val chAdd = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/chAddCompleted")

        if (!chAdd.isNullOrEmpty()) {
            LogRepository.add("Нажимаем 'Добавить выполненную' (chAddCompleted)...")
            performClickUpwards(chAdd.first())
            handler.postDelayed({ openStartTimeField() }, 2000)
        } else if (attempt <= 5) {
            handler.postDelayed({ findAddCompleted(attempt + 1) }, 1000)
        } else {
            openStartTimeField()
        }
    }

    // ==================== ЭТАП 3: ЗАПОЛНЕНИЕ ПАРАМЕТРОВ ТРЕНИРОВКИ ====================

    private fun openStartTimeField() {
        val rootNode = rootInActiveWindow ?: return
        val timeRow = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/llTrainingTime")
        val target = if (!timeRow.isNullOrEmpty()) timeRow.first()
        else rootNode.findAccessibilityNodeInfosByText("Время")?.firstOrNull()

        if (target != null && performClickUpwards(target)) {
            LogRepository.add("Открываем поле 'Время' (старт: $startHour:$startMinute)...")
            handler.postDelayed({ switchTimeToKeyboard(1) }, 1500)
        } else {
            openDurationField()
        }
    }

    private fun switchTimeToKeyboard(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val toggleBtn = rootNode.findAccessibilityNodeInfosByViewId("android:id/toggle_mode")
        if (!toggleBtn.isNullOrEmpty()) {
            performClickUpwards(toggleBtn.first())
            handler.postDelayed({ fillStartTimeInputs() }, 1000)
        } else if (attempt <= 4) {
            handler.postDelayed({ switchTimeToKeyboard(attempt + 1) }, 800)
        } else {
            fillStartTimeInputs()
        }
    }

    private fun fillStartTimeInputs() {
        val rootNode = rootInActiveWindow ?: return
        val editTexts = mutableListOf<AccessibilityNodeInfo>()
        collectNodesByClass(rootNode, "android.widget.EditText", editTexts)

        if (editTexts.size >= 2) {
            val argsH = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, startHour) }
            editTexts[0].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, argsH)

            val argsM = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, startMinute) }
            editTexts[1].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, argsM)
            LogRepository.add("Ввели время начала: $startHour:$startMinute")
        }

        val okBtn = rootNode.findAccessibilityNodeInfosByViewId("android:id/button1")?.firstOrNull()
            ?: rootNode.findAccessibilityNodeInfosByText("OK")?.firstOrNull()
            ?: rootNode.findAccessibilityNodeInfosByText("ОК")?.firstOrNull()

        if (okBtn != null) performClickUpwards(okBtn)
        handler.postDelayed({ openDurationField() }, 1500)
    }

    private fun openDurationField() {
        val rootNode = rootInActiveWindow ?: return
        val durRow = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/llTrainingDuration")
        val target = if (!durRow.isNullOrEmpty()) durRow.first()
        else rootNode.findAccessibilityNodeInfosByText("Длительность")?.firstOrNull()

        if (target != null && performClickUpwards(target)) {
            LogRepository.add("Открываем поле 'Длительность' ($durationHours ч $durationMinutes мин $durationSeconds с)...")
            handler.postDelayed({ fillDurationPickers() }, 1500)
        } else {
            openDistanceField()
        }
    }

    private fun fillDurationPickers() {
        val rootNode = rootInActiveWindow ?: return
        val pickers = mutableListOf<AccessibilityNodeInfo>()
        collectNodesByClass(rootNode, "android.widget.NumberPicker", pickers)

        if (pickers.size >= 3) {
            val values = listOf(durationHours, durationMinutes, durationSeconds)
            for (i in 0..2) {
                val targetVal = values[i]
                if (targetVal > 0) {
                    repeat(targetVal) {
                        pickers[i].performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    }
                }
            }
            LogRepository.add("Установили длительность в барабанах: $durationHours:$durationMinutes:$durationSeconds")
        }

        val okBtn = rootNode.findAccessibilityNodeInfosByViewId("android:id/button1")?.firstOrNull()
            ?: rootNode.findAccessibilityNodeInfosByText("OK")?.firstOrNull()
            ?: rootNode.findAccessibilityNodeInfosByText("ОК")?.firstOrNull()

        if (okBtn != null) performClickUpwards(okBtn)
        handler.postDelayed({ openDistanceField() }, 1500)
    }

    private fun openDistanceField() {
        val rootNode = rootInActiveWindow ?: return
        val distVal = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/tvFieldValue")
        val target = if (!distVal.isNullOrEmpty()) distVal.first()
        else rootNode.findAccessibilityNodeInfosByText("Дистанция, км")?.firstOrNull()

        if (target != null && performClickUpwards(target)) {
            LogRepository.add("Открываем окно ввода дистанции ($workoutDistance км)...")
            handler.postDelayed({ fillDistanceDialog() }, 1200)
        } else {
            clickSaveInitial()
        }
    }

    private fun fillDistanceDialog() {
        val rootNode = rootInActiveWindow ?: return
        val editTexts = mutableListOf<AccessibilityNodeInfo>()
        collectNodesByClass(rootNode, "android.widget.EditText", editTexts)

        if (editTexts.isNotEmpty()) {
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutDistance) }
            editTexts.first().performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            LogRepository.add("Ввели дистанцию: $workoutDistance")
        }

        val okBtn = rootNode.findAccessibilityNodeInfosByViewId("android:id/button1")?.firstOrNull()
            ?: rootNode.findAccessibilityNodeInfosByText("OK")?.firstOrNull()
            ?: rootNode.findAccessibilityNodeInfosByText("ОК")?.firstOrNull()

        if (okBtn != null) performClickUpwards(okBtn)
        handler.postDelayed({ clickSaveInitial() }, 1500)
    }

    private fun clickSaveInitial(attempt: Int = 1) {
        val rootNode = rootInActiveWindow ?: return
        val saveBtn = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/save")
        if (!saveBtn.isNullOrEmpty()) {
            performClickUpwards(saveBtn.first())
            LogRepository.add("Нажали СОХРАНИТЬ. Ищем тренировку в списке...")
            handler.postDelayed({ findCreatedWorkoutAndOpenMenu(1) }, 3000)
        } else if (attempt <= 5) {
            handler.postDelayed({ clickSaveInitial(attempt + 1) }, 1000)
        }
    }

    // ==================== ЭТАП 4: РЕДАКТИРОВАНИЕ И ПРИКРЕПЛЕНИЕ ФОТО ====================

    /**
     * Формирует строку длительности в формате Simpla (например, "34:10" или "1:05:20"),
     * так как Simpla не округляет время, в отличие от дистанции.
     */
    private fun getFormattedDurationForSimpla(): String {
        val minStr = durationMinutes.toString().padStart(2, '0')
        val secStr = durationSeconds.toString().padStart(2, '0')
        return if (durationHours > 0) "$durationHours:$minStr:$secStr" else "$durationMinutes:$secStr"
    }

    /**
     * Округляет дистанцию до 1 знака после запятой (например, "3.25" -> "3.3")
     * на случай резервного поиска по дистанции.
     */
    private fun getRoundedDistanceForSimpla(): String {
        return try {
            BigDecimal(workoutDistance)
                .setScale(1, RoundingMode.HALF_UP)
                .toPlainString()
        } catch (e: Exception) {
            workoutDistance
        }
    }

    /**
     * Находит созданную тренировку в ленте "Мой день" по точной длительности (например "34:10")
     * или округленной дистанции и нажимает на кнопку "три вертикальные точки" справа от неё.
     */
    private fun findCreatedWorkoutAndOpenMenu(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return

        val exactDuration = getFormattedDurationForSimpla()
        val roundedDist = getRoundedDistanceForSimpla()

        // 1. Сначала ищем карточку по точной длительности (например, "34:10")
        var anchorNodes = rootNode.findAccessibilityNodeInfosByText(exactDuration)

        // 2. Если по длительности не нашлось — ищем по округленной до 1 знака дистанции (например, "3.3")
        if (anchorNodes.isNullOrEmpty()) {
            anchorNodes = rootNode.findAccessibilityNodeInfosByText(roundedDist)
        }

        if (!anchorNodes.isNullOrEmpty()) {
            val anchorRect = Rect()
            anchorNodes.first().getBoundsInScreen(anchorRect)
            LogRepository.add("Нашли карточку тренировки (ориентир '$exactDuration' / '$roundedDist'). Ищем кнопку '3 точки'...")

            // Ищем кликабельную кнопку "три точки" в правой части экрана в пределах той же карточки
            val menuBtn = findThreeDotsButtonNearCard(rootNode, anchorRect)
            if (menuBtn != null && performClickUpwards(menuBtn)) {
                LogRepository.add("Нажали 'три точки'. Ждем меню 'Редактировать'...")
                handler.postDelayed({ clickEditMenuItem(1) }, 1500)
                return
            } else {
                // Резервный клик по позиции иконки "три точки" справа в верхней части карточки
                val screenWidth = resources.displayMetrics.widthPixels
                val dotsX = screenWidth * 0.94f
                val dotsY = (anchorRect.top - 220).coerceAtLeast(350).toFloat()
                LogRepository.add("Нажимаем 'три точки' по координатам [$dotsX, $dotsY]...")
                tapAt(dotsX, dotsY)
                handler.postDelayed({ clickEditMenuItem(1) }, 1500)
                return
            }
        }

        if (attempt <= 10) {
            LogRepository.add("Ждем тренировку в списке по '$exactDuration' ($attempt/10)")
            handler.postDelayed({ findCreatedWorkoutAndOpenMenu(attempt + 1) }, 1500)
        } else {
            LogRepository.add("ОШИБКА: карточка тренировки не найдена в списке.")
        }
    }

    private fun findThreeDotsButtonNearCard(root: AccessibilityNodeInfo, cardAnchorRect: Rect): AccessibilityNodeInfo? {
        val screenWidth = resources.displayMetrics.widthPixels
        val candidates = mutableListOf<AccessibilityNodeInfo>()

        fun scan(node: AccessibilityNodeInfo) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            // Иконка "три точки" расположена в правой части экрана (left > 82% ширины) и выше строки с временем/дистанцией
            if ((node.isClickable || node.parent?.isClickable == true) &&
                rect.left > screenWidth * 0.82 &&
                rect.top in (cardAnchorRect.top - 450)..cardAnchorRect.bottom &&
                rect.width() in 20..200
            ) {
                candidates.add(node)
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { scan(it) }
            }
        }
        scan(root)
        return candidates.firstOrNull()
    }

    private fun clickEditMenuItem(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val editBtn = rootNode.findAccessibilityNodeInfosByText("Редактировать")
        if (!editBtn.isNullOrEmpty() && performClickUpwards(editBtn.first())) {
            LogRepository.add("Нажали 'Редактировать'. Ждем экран редактирования...")
            handler.postDelayed({ clickAddPhotoButton(1) }, 2000)
        } else if (attempt <= 6) {
            handler.postDelayed({ clickEditMenuItem(attempt + 1) }, 800)
        } else {
            LogRepository.add("ОШИБКА: пункт 'Редактировать' не найден.")
        }
    }

    private fun clickAddPhotoButton(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val addPhotoBtn = rootNode.findAccessibilityNodeInfosByText("Добавить фото")?.firstOrNull()
            ?: rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/cvTrainingImage")?.firstOrNull()

        if (addPhotoBtn != null && performClickUpwards(addPhotoBtn)) {
            LogRepository.add("Нажали 'Добавить фото'. Ждем окно выбора источника...")
            handler.postDelayed({ clickGallerySource(1) }, 1500)
        } else if (attempt <= 6) {
            handler.postDelayed({ clickAddPhotoButton(attempt + 1) }, 800)
        } else {
            LogRepository.add("ОШИБКА: кнопка 'Добавить фото' не найдена.")
        }
    }

    private fun clickGallerySource(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val galleryBtn = rootNode.findAccessibilityNodeInfosByText("Галерея")
        if (!galleryBtn.isNullOrEmpty() && performClickUpwards(galleryBtn.first())) {
            LogRepository.add("Выбрали 'Галерея'. Ждем открытия списка фотографий...")
            handler.postDelayed({ selectFirstGalleryImage(1) }, 2500)
        } else if (attempt <= 6) {
            handler.postDelayed({ clickGallerySource(attempt + 1) }, 800)
        } else {
            LogRepository.add("ОШИБКА: пункт 'Галерея' не найден.")
        }
    }

    private fun selectFirstGalleryImage(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return

        // Ищем первую кликабельную карточку/ячейку фотографии в галерее
        val firstPhoto = findFirstClickableMediaItem(rootNode)
        if (firstPhoto != null && performClickUpwards(firstPhoto)) {
            LogRepository.add("Выбрали первую картинку в галерее. Ждем кнопку 'ГОТОВО'...")
            handler.postDelayed({ clickDonePhotoButton(1) }, 2000)
            return
        }

        if (attempt <= 6) {
            handler.postDelayed({ selectFirstGalleryImage(attempt + 1) }, 1000)
        } else {
            // Резервный клик по первой ячейке сетки галереи (верхний левый угол области фото)
            val screenWidth = resources.displayMetrics.widthPixels
            val screenHeight = resources.displayMetrics.heightPixels
            val photoX = screenWidth * 0.18f
            val photoY = screenHeight * 0.28f
            LogRepository.add("Нажимаем на первую картинку в галерее по координатам [$photoX, $photoY]...")
            tapAt(photoX, photoY)
            handler.postDelayed({ clickDonePhotoButton(1) }, 2000)
        }
    }

    private fun findFirstClickableMediaItem(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val screenHeight = resources.displayMetrics.heightPixels
        val candidates = mutableListOf<AccessibilityNodeInfo>()

        fun scan(node: AccessibilityNodeInfo) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val cls = node.className?.toString() ?: ""
            if (node.isClickable &&
                rect.top > screenHeight * 0.12 &&
                rect.bottom < screenHeight * 0.85 &&
                rect.width() in 120..600 &&
                rect.height() in 120..600 &&
                (cls.contains("ImageView") || cls.contains("FrameLayout") || cls.contains("ViewGroup") || cls.contains("RelativeLayout"))
            ) {
                candidates.add(node)
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { scan(it) }
            }
        }
        scan(root)
        return candidates.minByOrNull { r ->
            val rect = Rect()
            r.getBoundsInScreen(rect)
            rect.top * 10000 + rect.left
        }
    }

    private fun clickDonePhotoButton(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val doneBtn = rootNode.findAccessibilityNodeInfosByText("ГОТОВО")?.firstOrNull()
            ?: rootNode.findAccessibilityNodeInfosByText("Готово")?.firstOrNull()

        if (doneBtn != null && performClickUpwards(doneBtn)) {
            LogRepository.add("Нажали 'ГОТОВО'. Возвращаемся к финальному сохранению...")
            handler.postDelayed({ clickFinalSave(1) }, 2000)
        } else if (attempt <= 6) {
            handler.postDelayed({ clickDonePhotoButton(attempt + 1) }, 800)
        } else {
            LogRepository.add("Кнопка 'ГОТОВО' не найдена, пробуем сразу сохранить...")
            clickFinalSave(1)
        }
    }

    private fun clickFinalSave(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val saveBtn = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/save")?.firstOrNull()
            ?: rootNode.findAccessibilityNodeInfosByText("СОХРАНИТЬ")?.firstOrNull()

        if (saveBtn != null && performClickUpwards(saveBtn)) {
            LogRepository.add("=== ПЕРЕНОС ТРЕНИРОВКИ С КАРТИНКОЙ УСПЕШНО ЗАВЕРШЕН! ===")
        } else if (attempt <= 6) {
            handler.postDelayed({ clickFinalSave(attempt + 1) }, 800)
        } else {
            LogRepository.add("ОШИБКА: финальная кнопка 'СОХРАНИТЬ' не найдена.")
        }
    }

    // ==================== ВСПОМОГАТЕЛЬНЫЕ МЕТОДЫ ====================

    private fun findNodeByTextOrDescContains(node: AccessibilityNodeInfo, query: String): AccessibilityNodeInfo? {
        val text = node.text?.toString() ?: ""
        val desc = node.contentDescription?.toString() ?: ""
        if (text.contains(query, ignoreCase = true) || desc.contains(query, ignoreCase = true)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByTextOrDescContains(child, query)
            if (found != null) return found
        }
        return null
    }

    private fun collectNodesByClass(node: AccessibilityNodeInfo, className: String, out: MutableList<AccessibilityNodeInfo>) {
        if (node.className?.toString() == className) out.add(node)
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collectNodesByClass(it, className, out) }
        }
    }

    private fun performClickUpwards(node: AccessibilityNodeInfo): Boolean {
        var clickableNode: AccessibilityNodeInfo? = node
        while (clickableNode != null) {
            if (clickableNode.isClickable) {
                return clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            clickableNode = clickableNode.parent
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun tapAt(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        dispatchGesture(gesture, null, null)
    }
}
```
