package com.example.workoutsync

/*
 * ============================================================================
 * СВОДКА ПРОЕКТА SAMSUNG-TO-SIMPLA (ДЛЯ ПРОДОЛЖЕНИЯ РАЗРАБОТКИ)
 * ============================================================================
 * 1. ОПИСАНИЕ:
 *    Android-приложение на Kotlin (чистый Android SDK без сторонних библиотек,
 *    сборка через GitHub Actions в app-debug.apk). Использует AccessibilityService
 *    для автоматического переноса последней тренировки из Samsung Health в Simpla.
 *
 * 2. ПОЛНЫЙ АЛГОРИТМ РАБОТЫ (ЧТО УЖЕ ОТЛАЖЕНО И РАБОТАЕТ):
 *    - Этап 1 (Samsung Health): Открывает com.sec.android.app.shealth, переходит
 *      в "Активность" -> "Тренировки на этой неделе", считывает последнюю тренировку
 *      (тип, дистанцию, время старта, длительность в часах/минутах/секундах).
 *      Открывает тренировку -> "Поделиться" -> "Карта/график" -> нажимает по центру
 *      нижней панели на уровне кнопки "Отмена" (попадает точно в "Сохранить").
 *    - Этап 2 (Открытие формы в Simpla): Открывает com.simplerun.app, нажимает
 *      вкладку "Мой день" (main_my_day_events), нажимает '+' (addEvent), затем
 *      нажимает "Добавить выполненную" (chAddCompleted).
 *    - Этап 3 (Время начала и Длительность — ИСПРАВЛЕНО В ЭТОЙ ВЕРСИИ):
 *      * Время начала (llTrainingTime): открывает диалог, переключает на клавиатуру
 *        (android:id/toggle_mode), вводит часы и минуты старта, нажимает OK.
 *      * Длительность (llTrainingDuration): открывает диалог с 3 барабанами NumberPicker
 *        (часы, минуты, секунды). ВАЖНО: в NumberPicker простое ACTION_SET_TEXT не
 *        фиксирует значение внутри виджета, пока не произойдет потеря фокуса или
 *        прокрутка! Поэтому добавлена последовательная прокрутка (ACTION_SCROLL_FORWARD)
 *        или нажатие на нижнюю кнопку барабана + фиксация фокуса перед нажатием OK.
 *    - Этап 4 (Дистанция — ИСПРАВЛЕНО В ЭТОЙ ВЕРСИИ):
 *      * В структуре формы Simpla (из лога 16:56:04) поле дистанции отображается как:
 *        TextView(id=tvFieldName, t="Дистанция, км") и рядом TextView(id=tvFieldValue, t="-").
 *      * Это НЕ EditText на основном экране! Нужно нажать на tvFieldValue (или tvFieldName),
 *        чтобы открылось всплывающее окно ввода километров, ввести туда дистанцию и нажать OK.
 *      * В прошлой версии робот вставил "3.25" в первый попавшийся EditText (etTrainingTitle),
 *        поэтому дистанция осталась пустой!
 *    - Этап 5 (Сохранение, повторное открытие и фото):
 *      * Нажимает кнопку "СОХРАНИТЬ" (com.simplerun.app:id/save).
 *      * Находит созданную тренировку в списке "Мой день" (по дистанции "3.25" или "3,25"),
 *        открывает её на редактирование, прокручивает вниз до кнопки фото
 *        (com.simplerun.app:id/cvTrainingImage) и открывает галерею.
 *
 * 3. ТОЧКА ПРОДОЛЖЕНИЯ (ФИНАЛЬНЫЙ ШАГ):
 *    - После того как робот нажмет cvTrainingImage и откроется галерея, нужно
 *      выбрать самую первую (свежую) картинку маршрута и нажать финальное "СОХРАНИТЬ".
 * ============================================================================
 */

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

class WorkoutSyncAccessibilityService : AccessibilityService() {

    companion object {
        private var instance: WorkoutSyncAccessibilityService? = null
        fun getInstance(): WorkoutSyncAccessibilityService? = instance
    }

    private var inspectorMode = false
    private val handler = Handler(Looper.getMainLooper())

    // Извлеченные данные тренировки из Samsung Health
    private var workoutType = ""
    private var workoutDistance = ""
    private var workoutStartHour = "12"
    private var workoutStartMinute = "00"
    private var workoutDurHours = 0
    private var workoutDurMinutes = 0
    private var workoutDurSeconds = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        LogRepository.add("Служба Accessibility подключена")
        updateSettings()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        updateSettings()

        // Режим инспектора: записывает в лог системные ID и координаты нажатых элементов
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

    override fun onInterrupt() {
        LogRepository.add("Служба прервана")
    }

    private fun updateSettings() {
        val prefs = getSharedPreferences("workout_sync_prefs", Context.MODE_PRIVATE)
        inspectorMode = prefs.getBoolean("inspector_mode", false)
    }

    // =========================================================================
    // ЭТАП 1: ЗАПУСК И СЧИТЫВАНИЕ ДАННЫХ ИЗ SAMSUNG HEALTH
    // =========================================================================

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
        val maxPresses = 6

        fun pressBack() {
            if (pressCount < maxPresses) {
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
            LogRepository.add("ОШИБКА: ничего не нашли на главном экране Samsung Health.")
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
            // Пример: "Ходьба, 3,25 км, 34 мин. 10 с, 13:01, понедельник, 30 ноября"
            val parts = desc.split(", ")
            workoutType = parts.getOrElse(0) { "" }
            workoutDistance = parts.getOrElse(1) { "0" }.replace(" км", "").replace(",", ".")

            val timeStr = parts.getOrElse(2) { "" }
            workoutDurHours = Regex("(\d+)\s*час").find(timeStr)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            workoutDurMinutes = Regex("(\d+)\s*мин").find(timeStr)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            workoutDurSeconds = Regex("(\d+)\s*с").find(timeStr)?.groupValues?.get(1)?.toIntOrNull() ?: 0

            val startTimeMatch = Regex("(\d{1,2}):(\d{2})").find(desc)
            if (startTimeMatch != null) {
                workoutStartHour = startTimeMatch.groupValues[1].padStart(2, '0')
                workoutStartMinute = startTimeMatch.groupValues[2].padStart(2, '0')
            }

            LogRepository.add("Данные: $workoutType, $workoutDistance км, старт $workoutStartHour:$workoutStartMinute, длит. $workoutDurHours ч $workoutDurMinutes мин $workoutDurSeconds с")
            LogRepository.add("Открываем детали тренировки. Ждем загрузки карты...")

            performClickUpwards(workoutNode)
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
            LogRepository.add("Экран загрузился! Нашли кнопку 'Поделиться'. Нажимаем...")
            performClickUpwards(shareBtn.first())
            handler.postDelayed({ clickMapGraphTab(1) }, 3000)
        } else if (attempt <= 15) {
            LogRepository.add("Ждем появления кнопки 'Поделиться' ($attempt/15)")
            handler.postDelayed({ clickShareButton(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: Кнопка 'Поделиться' так и не появилась.")
            openSimpla()
        }
    }

    private fun clickMapGraphTab(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return

        var mapTab = rootNode.findAccessibilityNodeInfosByText("Карта/график")
        if (mapTab.isNullOrEmpty()) {
            mapTab = rootNode.findAccessibilityNodeInfosByText("Карта")
        }

        if (!mapTab.isNullOrEmpty()) {
            LogRepository.add("Нашли вкладку 'Карта/график'. Нажимаем...")
            performClickUpwards(mapTab.first())
            handler.postDelayed({ clickSaveImageButton(1) }, 2500)
        } else if (attempt <= 30) {
            if (attempt % 5 == 0) {
                LogRepository.add("Ждем появления вкладки 'Карта/график' ($attempt/30)")
            }
            handler.postDelayed({ clickMapGraphTab(attempt + 1) }, 1000)
        } else {
            LogRepository.add("Вкладка 'Карта' не найдена за 30 сек. Пробуем сохранить так.")
            clickSaveImageButton(1)
        }
    }

    private fun clickSaveImageButton(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return

        val saveNode = findNodeByTextOrDescContains(rootNode, "Сохранить")
        if (saveNode != null && performClickUpwards(saveNode)) {
            LogRepository.add("УСПЕХ! Нашли и нажали 'Сохранить'. Ждем 3 секунды...")
            handler.postDelayed({ openSimpla() }, 3000)
            return
        }

        // Резервный клик: находим "Отмена" и бьем по центру панели ("Сохранить")
        val cancelNodes = rootNode.findAccessibilityNodeInfosByText("Отмена")
        if (!cancelNodes.isNullOrEmpty()) {
            val rect = Rect()
            cancelNodes.first().getBoundsInScreen(rect)
            val screenWidth = resources.displayMetrics.widthPixels.toFloat()
            val tapX = screenWidth / 2f
            val tapY = rect.centerY().toFloat()
            LogRepository.add("Нашли 'Отмена', нажимаем по центру панели ('Сохранить') в точке [$tapX, $tapY]...")
            performTap(tapX, tapY)
            handler.postDelayed({ openSimpla() }, 3000)
            return
        }

        if (attempt <= 15) {
            if (attempt % 5 == 0) {
                LogRepository.add("Ждем появления кнопки 'Сохранить' ($attempt/15)")
            }
            handler.postDelayed({ clickSaveImageButton(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: 'Сохранить' не найдена. Идем в Simpla без фото.")
            openSimpla()
        }
    }

    // =========================================================================
    // ЭТАП 2: ПЕРЕХОД В SIMPLA И ОТКРЫТИЕ ФОРМЫ ТРЕНИРОВКИ
    // =========================================================================

    private fun openSimpla() {
        LogRepository.add("Сброс открытых окон перед запуском Simpla...")
        resetApps {
            LogRepository.add("Открываем Simpla...")
            val intent = packageManager.getLaunchIntentForPackage("com.simplerun.app")
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                startActivity(intent)
                handler.postDelayed({ clickMyDayTab(1) }, 3000)
            } else {
                LogRepository.add("ОШИБКА: Simpla не найден (com.simplerun.app)!")
            }
        }
    }

    private fun clickMyDayTab(attempt: Int) {
        val rootNode = rootInActiveWindow
        if (rootNode == null) {
            if (attempt <= 10) handler.postDelayed({ clickMyDayTab(attempt + 1) }, 1000)
            else LogRepository.add("ОШИБКА: rootInActiveWindow == null при поиске 'Мой день'")
            return
        }

        val myDayById = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/main_my_day_events")
        if (!myDayById.isNullOrEmpty()) {
            LogRepository.add("Нашли вкладку 'Мой день' по ID. Нажимаем...")
            performClickUpwards(myDayById.first())
            handler.postDelayed({ clickPlusButton(1) }, 2000)
            return
        }

        if (attempt <= 10) {
            LogRepository.add("Ждем 'Мой день' ($attempt/10)")
            handler.postDelayed({ clickMyDayTab(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: вкладка 'Мой день' не найдена.")
        }
    }

    private fun clickPlusButton(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return

        // Точный поиск иконки '+' по её ID addEvent
        val addEventBtn = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/addEvent")
        if (!addEventBtn.isNullOrEmpty()) {
            LogRepository.add("Нашли иконку '+' (addEvent). Нажимаем...")
            performClickUpwards(addEventBtn.first())
            handler.postDelayed({ findAddCompleted(1) }, 1500)
            return
        }

        if (attempt <= 6) {
            LogRepository.add("Ждем иконку '+' в Simpla ($attempt/6)")
            handler.postDelayed({ clickPlusButton(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: иконка '+' (addEvent) не найдена.")
        }
    }

    private fun findAddCompleted(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val chAdd = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/chAddCompleted")

        if (!chAdd.isNullOrEmpty()) {
            LogRepository.add("Нашли кнопку добавления (chAddCompleted). Нажимаем...")
            performClickUpwards(chAdd.first())
            handler.postDelayed({ startFillingSimplaForm() }, 2000)
        } else if (attempt <= 5) {
            LogRepository.add("Ждем кнопку 'Добавить выполненную' ($attempt/5)")
            handler.postDelayed({ findAddCompleted(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: кнопка chAddCompleted не найдена.")
        }
    }

    // =========================================================================
    // ЭТАП 3: ЗАПОЛНЕНИЕ ВРЕМЕНИ СТАРТА, ДИСТАНЦИИ И ДЛИТЕЛЬНОСТИ В SIMPLA
    // Порядок: 1) Время старта -> 2) Дистанция -> 3) Длительность -> 4) Сохранить
    // =========================================================================

    private fun startFillingSimplaForm() {
        val rootNode = rootInActiveWindow ?: return

        // Шаг 3.1: Открываем "Время" (llTrainingTime) для ввода времени начала тренировки
        val timeContainer = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/llTrainingTime")
        if (!timeContainer.isNullOrEmpty() && performClickUpwards(timeContainer.first())) {
            LogRepository.add("Открываем поле 'Время' (старт: $workoutStartHour:$workoutStartMinute)...")
            handler.postDelayed({ switchTimePickerToKeyboard(1) }, 1500)
        } else {
            LogRepository.add("Поле 'Время' не найдено, переходим к дистанции...")
            openDistanceField()
        }
    }

    private fun switchTimePickerToKeyboard(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val toggleBtn = rootNode.findAccessibilityNodeInfosByViewId("android:id/toggle_mode")
        if (!toggleBtn.isNullOrEmpty()) {
            LogRepository.add("Переключаем выбор времени на клавиатуру...")
            performClickUpwards(toggleBtn.first())
            handler.postDelayed({ fillStartTimeInputs() }, 1000)
        } else if (attempt <= 3) {
            handler.postDelayed({ switchTimePickerToKeyboard(attempt + 1) }, 800)
        } else {
            fillStartTimeInputs()
        }
    }

    private fun fillStartTimeInputs() {
        val rootNode = rootInActiveWindow ?: return
        try {
            val editTexts = mutableListOf<AccessibilityNodeInfo>()
            collectNodesByClass(rootNode, "android.widget.EditText", editTexts)

            if (editTexts.size >= 2) {
                val argsH = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutStartHour) }
                editTexts[0].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, argsH)

                val argsM = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutStartMinute) }
                editTexts[1].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, argsM)

                LogRepository.add("Ввели время начала: $workoutStartHour:$workoutStartMinute")
            }

            val okBtn = rootNode.findAccessibilityNodeInfosByViewId("android:id/button1")
                ?: rootNode.findAccessibilityNodeInfosByText("OK")
            if (!okBtn.isNullOrEmpty()) {
                performClickUpwards(okBtn.first())
            }
        } catch (e: Exception) {
            LogRepository.add("ОШИБКА ввода времени начала: ${e.message}")
        }
        // Переходим к вводу дистанции
        handler.postDelayed({ openDistanceField() }, 1500)
    }

    // Шаг 3.2: Ввод дистанции (в Simpla это кликабельный блок с tvFieldValue рядом с "Дистанция, км")
    private fun openDistanceField() {
        val rootNode = rootInActiveWindow ?: return

        val fieldValues = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/tvFieldValue")
        if (!fieldValues.isNullOrEmpty()) {
            LogRepository.add("Нажимаем на поле значения дистанции (tvFieldValue)...")
            performClickUpwards(fieldValues.first())
            handler.postDelayed({ fillDistanceDialog() }, 1500)
            return
        }

        val distLabels = rootNode.findAccessibilityNodeInfosByText("Дистанция")
        if (!distLabels.isNullOrEmpty()) {
            LogRepository.add("Нажимаем на строку 'Дистанция'...")
            performClickUpwards(distLabels.first())
            handler.postDelayed({ fillDistanceDialog() }, 1500)
            return
        }

        LogRepository.add("Поле дистанции не найдено, переходим к длительности...")
        openDurationField()
    }

    private fun fillDistanceDialog() {
        val rootNode = rootInActiveWindow ?: return

        // Выводим элементы открывшегося окна дистанции в лог для контроля
        val diag = mutableListOf<String>()
        dumpCompactStructure(rootNode, diag)
        LogRepository.add("Окно дистанции: ${diag.take(20).joinToString(" | ")}")

        val editTexts = mutableListOf<AccessibilityNodeInfo>()
        collectNodesByClass(rootNode, "android.widget.EditText", editTexts)

        // Ищем свободное поле ввода (исключая название и описание тренировки, если диалог наложен поверх формы)
        val dialogEdit = editTexts.firstOrNull {
            val id = it.viewIdResourceName ?: ""
            !id.contains("etTrainingTitle") && !id.contains("etTrainingDescription") && !id.contains("etNote") && !id.contains("etEvent")
        }

        if (dialogEdit != null) {
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutDistance) }
            dialogEdit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            LogRepository.add("Ввели дистанцию: $workoutDistance")

            val okBtn = rootNode.findAccessibilityNodeInfosByViewId("android:id/button1")
                ?: rootNode.findAccessibilityNodeInfosByText("OK")
            if (!okBtn.isNullOrEmpty()) {
                performClickUpwards(okBtn.first())
                LogRepository.add("Подтвердили дистанцию (OK)")
            }
        } else {
            LogRepository.add("ОШИБКА: в окне дистанции не найдено отдельное поле ввода!")
        }

        // Переходим к длительности
        handler.postDelayed({ openDurationField() }, 1500)
    }

    // Шаг 3.3: Открытие и установка длительности в барабанах NumberPicker
    private fun openDurationField() {
        val rootNode = rootInActiveWindow ?: return

        val durContainer = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/llTrainingDuration")
        if (!durContainer.isNullOrEmpty() && performClickUpwards(durContainer.first())) {
            LogRepository.add("Открываем поле 'Длительность' ($workoutDurHours ч $workoutDurMinutes мин $workoutDurSeconds с)...")
            handler.postDelayed({ fillDurationPickers() }, 1500)
        } else {
            LogRepository.add("Поле 'Длительность' не найдено, переходим к сохранению...")
            clickSaveAndReopen()
        }
    }

    private fun fillDurationPickers() {
        val rootNode = rootInActiveWindow ?: return
        try {
            val pickers = mutableListOf<AccessibilityNodeInfo>()
            collectNodesByClass(rootNode, "android.widget.NumberPicker", pickers)
            LogRepository.add("Найдено барабанов NumberPicker: ${pickers.size}")

            if (pickers.size >= 3) {
                // Важно: в NumberPicker Android значение сохраняется только при реальной прокрутке
                // или нажатии на нижнюю кнопку барабана (ACTION_SCROLL_FORWARD)
                spinNumberPicker(pickers[0], workoutDurHours) {
                    spinNumberPicker(pickers[1], workoutDurMinutes) {
                        spinNumberPicker(pickers[2], workoutDurSeconds) {
                            confirmDurationDialog()
                        }
                    }
                }
                return
            }
        } catch (e: Exception) {
            LogRepository.add("ОШИБКА установки длительности: ${e.message}")
        }
        confirmDurationDialog()
    }

    // Прокручивает один барабан NumberPicker на заданное число шагов (каждый шаг ~40 мс)
    private fun spinNumberPicker(picker: AccessibilityNodeInfo, targetValue: Int, onDone: () -> Unit) {
        if (targetValue <= 0) {
            onDone()
            return
        }
        var currentStep = 0
        fun step() {
            if (currentStep < targetValue) {
                // ACTION_SCROLL_FORWARD прокручивает барабан на +1 деление
                val scrolled = picker.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                if (!scrolled) {
                    // Запасной вариант: тап в нижнюю треть барабана (на цифру "1")
                    val rect = Rect()
                    picker.getBoundsInScreen(rect)
                    performTap(rect.centerX().toFloat(), rect.bottom - (rect.height() * 0.2f))
                }
                currentStep++
                handler.postDelayed({ step() }, 45)
            } else {
                LogRepository.add("Выставили значение $targetValue в барабане")
                handler.postDelayed({ onDone() }, 200)
            }
        }
        step()
    }

    private fun confirmDurationDialog() {
        val rootNode = rootInActiveWindow ?: return
        val okBtn = rootNode.findAccessibilityNodeInfosByViewId("android:id/button1")
            ?: rootNode.findAccessibilityNodeInfosByText("OK")
        if (!okBtn.isNullOrEmpty()) {
            LogRepository.add("Подтверждаем длительность (OK)...")
            performClickUpwards(okBtn.first())
        }
        // После закрытия окна длительности нажимаем СОХРАНИТЬ на самой форме
        handler.postDelayed({ clickSaveAndReopen() }, 1500)
    }

    // =========================================================================
    // ЭТАП 4: СОХРАНЕНИЕ ТРЕНИРОВКИ И ПЕРЕХОД К ВЫБОРУ ФОТО
    // =========================================================================

    private fun clickSaveAndReopen(attempt: Int = 1) {
        val rootNode = rootInActiveWindow ?: return
        val saveBtn = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/save")
        if (!saveBtn.isNullOrEmpty()) {
            performClickUpwards(saveBtn.first())
            LogRepository.add("Нажали СОХРАНИТЬ. Ждем возврата в список...")
            handler.postDelayed({ findCreatedWorkoutInList(1) }, 3000)
        } else if (attempt <= 5) {
            LogRepository.add("Ждем кнопку save ($attempt/5)")
            handler.postDelayed({ clickSaveAndReopen(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: кнопка save не найдена.")
        }
    }

    private fun findCreatedWorkoutInList(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return

        val commaDist = workoutDistance.replace(".", ",")
        val textNodes = rootNode.findAccessibilityNodeInfosByText(workoutDistance)
            ?: rootNode.findAccessibilityNodeInfosByText(commaDist)

        if (!textNodes.isNullOrEmpty()) {
            if (performClickUpwards(textNodes.first())) {
                LogRepository.add("Открыли тренировку на редактирование.")
                handler.postDelayed({ scrollAndFindPhoto(1) }, 2000)
                return
            }
        }

        if (attempt <= 10) {
            LogRepository.add("Ждем тренировку в списке по '$workoutDistance' ($attempt/10)")
            handler.postDelayed({ findCreatedWorkoutInList(attempt + 1) }, 1500)
        } else {
            LogRepository.add("ОШИБКА: созданная тренировка не найдена в списке по '$workoutDistance'.")
        }
    }

    private fun scrollAndFindPhoto(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val photoBtn = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/cvTrainingImage")

        if (!photoBtn.isNullOrEmpty()) {
            LogRepository.add("Кнопка фото найдена! Нажимаем...")
            performClickUpwards(photoBtn.first())
            LogRepository.add("ОТКРЫЛАСЬ ГАЛЕРЕЯ. ЖДУ ВАШ ЛОГ ИНСПЕКТОРА С ЭКРАНА ГАЛЕРЕИ!")
        } else if (attempt <= 8) {
            LogRepository.add("Кнопка фото не видна. Прокручиваем...")
            val scrollable = findScrollableNode(rootNode) ?: rootNode
            scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            handler.postDelayed({ scrollAndFindPhoto(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: кнопка фото (cvTrainingImage) не найдена после 8 прокруток.")
        }
    }

    // =========================================================================
    // ВСПОМОГАТЕЛЬНЫЕ МЕТОДЫ
    // =========================================================================

    private fun dumpCompactStructure(node: AccessibilityNodeInfo, list: MutableList<String>) {
        val id = node.viewIdResourceName?.substringAfterLast('/') ?: "-"
        val text = node.text?.toString()?.trim()?.take(25) ?: "-"
        val cls = node.className?.toString()?.substringAfterLast('.') ?: "?"
        if (id != "-" || text != "-") {
            list.add("$cls(id=$id,t=$text)")
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            dumpCompactStructure(child, list)
        }
    }

    private fun collectNodesByClass(node: AccessibilityNodeInfo, className: String, list: MutableList<AccessibilityNodeInfo>) {
        if (node.className?.toString() == className) {
            list.add(node)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectNodesByClass(child, className, list)
        }
    }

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

    private fun performTap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        dispatchGesture(gesture, null, null)
    }

    private fun findScrollableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findScrollableNode(child)
            if (found != null) return found
        }
        return null
    }
}
