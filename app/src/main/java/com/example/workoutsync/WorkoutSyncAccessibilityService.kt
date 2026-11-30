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

/**
 * ============================================================================
 * СВОДКА ПРОЕКТА: SAMSUNG-TO-SIMPLA (АВТОМАТИЧЕСКИЙ ПЕРЕНОС ТРЕНИРОВОК)
 * ============================================================================
 * 1. НАЗНАЧЕНИЕ:
 *    Android-приложение на базе AccessibilityService без сторонних библиотек.
 *    Считывает последнюю тренировку из Samsung Health (тип, дистанция, время
 *    начала, длительность), сохраняет картинку карты маршрута в галерею,
 *    открывает Simpla (com.simplerun.app), создает выполненную тренировку,
 *    заполняет время старта, длительность и дистанцию, открывает карточку
 *    повторно и прокручивает до кнопки добавления фото (cvTrainingImage).
 *
 * 2. СТЕК И СБОРКА:
 *    - Язык: Kotlin, чистый Android SDK (minSdk 30, targetSdk 34).
 *    - В app/build.gradle блок dependencies пуст — сборка работает быстро и без
 *      внешних зависимостей через GitHub Actions (.github/workflows/build.yml).
 *
 * 3. ПОШАГОВЫЙ СЦЕНАРИЙ РАБОТЫ РОБОТА:
 *    [ЭТАП 1: Samsung Health — сбор данных и карты]
 *    - resetApps() -> запуск com.sec.android.app.shealth.
 *    - findLatestWorkout() -> переход в 'Активность' -> 'Тренировки на этой неделе'
 *      -> чтение первой карточки (viewId: workout_total_view).
 *    - processWorkout() -> парсинг contentDescription (тип, км, длит., время старта).
 *    - clickShareButton() -> нажатие 'Поделиться' (exercise_workout_result_share_button).
 *    - clickMapGraphTab() -> выбор вкладки 'Карта/график'.
 *    - clickSaveImageButton() -> поиск 'Отмена' и тап по центру нижней панели
 *      ('Сохранить'), чтобы сохранить картинку карты в галерею.
 *
 *    [ЭТАП 2: Simpla — создание тренировки]
 *    - openSimpla() -> resetApps() -> запуск com.simplerun.app.
 *    - clickMyDayTab() -> переход во вкладку 'Мой день' (main_my_day_events).
 *    - clickTopPlusButton() -> нажатие на верхний '+' (com.simplerun.app:id/addEvent).
 *    - findAddCompleted() -> нажатие кнопки 'Добавить выполненную' (chAddCompleted).
 *
 *    [ЭТАП 3: Simpla — заполнение времени, длительности и дистанции]
 *    - fillForm() -> поочередно запускает 3 шага:
 *      1) Время начала: нажатие на llTrainingTime / tvTrainingTime -> переключение
 *         циферблата на клавиатуру (android:id/toggle_mode) -> ввод часов и минут -> OK.
 *      2) Длительность: нажатие на llTrainingDuration / tvTrainingDuration ->
 *         пошаговая прокрутка трех барабанов NumberPicker (часы, минуты, секунды)
 *         через ACTION_SCROLL_FORWARD -> подтверждение кнопкой OK.
 *      3) Дистанция: нажатие на строку 'Дистанция, км' (tvFieldValue) -> ввод
 *         километров во всплывающее окно -> подтверждение кнопкой OK.
 *
 *    [ЭТАП 4: Сохранение и переход к прикреплению карты]
 *    - clickSaveAndReopen() -> нажатие 'СОХРАНИТЬ' (com.simplerun.app:id/save).
 *    - findCreatedWorkoutInList() -> поиск созданной карточки по дистанции и
 *      открытие её на редактирование.
 *    - scrollAndFindPhoto() -> прокрутка вниз до cvTrainingImage и открытие галереи.
 *
 * 4. ТОЧКА ПРОДОЛЖЕНИЯ ДЛЯ СЛЕДУЮЩЕГО ЧАТА:
 *    - Убедиться, что длительность (NumberPicker) и дистанция (tvFieldValue)
 *      сохранились после нажатия OK.
 *    - На шаге 'ОТКРЫЛАСЬ ГАЛЕРЕЯ' добавить выбор первой (самой свежей) картинки
 *      маршрута из системного пикера и финальное нажатие 'СОХРАНИТЬ' в Simpla.
 *    - Заменить жесткие координаты/проценты на относительные границы элементов
 *      для универсальной работы на разных разрешениях экранов.
 * ============================================================================
 */
class WorkoutSyncAccessibilityService : AccessibilityService() {

    companion object {
        private var instance: WorkoutSyncAccessibilityService? = null
        fun getInstance(): WorkoutSyncAccessibilityService? = instance
    }

    private var inspectorMode = false
    private val handler = Handler(Looper.getMainLooper())

    // Извлеченные параметры тренировки из Samsung Health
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

        // Режим инспектора: записывает в лог параметры любого нажатого элемента на экране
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

    /**
     * Снимает полное дерево элементов текущего активного окна в лог.
     * Вызывается долгим нажатием на поле лога в MainActivity.
     */
    fun dumpActiveWindowTree() {
        val root = rootInActiveWindow
        if (root == null) {
            LogRepository.add("ДАМП: rootInActiveWindow == null")
            return
        }
        LogRepository.add("=== ДАМП ДЕРЕВА (${root.packageName}) ===")
        dumpNode(root, 0)
        LogRepository.add("=== КОНЕЦ ДАМПА ===")
    }

    private fun dumpNode(node: AccessibilityNodeInfo, depth: Int) {
        val indent = "  ".repeat(depth)
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val line = buildString {
            append(indent)
            append("└ ")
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
            val child = node.getChild(i) ?: continue
            dumpNode(child, depth + 1)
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
    // ЭТАП 1: ЗАПУСК SAMSUNG HEALTH И СБОР ДАННЫХ ПОСЛЕДНЕЙ ТРЕНИРОВКИ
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

    /**
     * Закрывает открытые экраны в приложениях серией нажатий Назад и выходом на рабочий стол,
     * чтобы Samsung Health и Simpla всегда открывались с чистого стартового экрана.
     */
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

    /**
     * Находит на главном экране Samsung Health вкладку 'Активность' ->
     * плашку 'Тренировки на этой неделе' -> карточку последней тренировки.
     */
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

    /**
     * Разбирает строку описания тренировки вида:
     * "Ходьба, 3,25 км, 34 мин. 10 с, 13:01, понедельник, 30 ноября"
     * Извлекает тип, дистанцию, длительность (ч, мин, с) и время начала (ЧЧ:ММ).
     */
    private fun processWorkout(workoutNode: AccessibilityNodeInfo) {
        val desc = workoutNode.contentDescription?.toString() ?: ""
        if (desc.isEmpty()) return

        LogRepository.add("Найдена тренировка: $desc")

        try {
            val parts = desc.split(", ")
            workoutType = parts.getOrElse(0) { "" }
            workoutDistance = parts.getOrElse(1) { "0" }.replace(" км", "").replace(",", ".")

            val timeStr = parts.getOrElse(2) { "" }
            workoutDurHours = Regex("""(\d+)\s*час""").find(timeStr)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            workoutDurMinutes = Regex("""(\d+)\s*мин""").find(timeStr)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            workoutDurSeconds = Regex("""(\d+)\s*с""").find(timeStr)?.groupValues?.get(1)?.toIntOrNull() ?: 0

            val startTimePart = parts.firstOrNull { Regex("""^\d{1,2}:\d{2}$""").matches(it.trim()) }
            if (startTimePart != null) {
                val hm = startTimePart.trim().split(":")
                workoutStartHour = hm.getOrElse(0) { "12" }.padStart(2, '0')
                workoutStartMinute = hm.getOrElse(1) { "00" }.padStart(2, '0')
            } else {
                workoutStartHour = "12"
                workoutStartMinute = "00"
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

    /**
     * Сохраняет картинку маршрута на экране предпросмотра Samsung Health.
     * Находит кнопку 'Отмена' на нижней панели [Отмена | Сохранить | Поделиться]
     * и нажимает по центру экрана на той же высоте (ровно в 'Сохранить').
     */
    private fun clickSaveImageButton(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return

        val cancelNodes = rootNode.findAccessibilityNodeInfosByText("Отмена")
        if (!cancelNodes.isNullOrEmpty()) {
            val rect = Rect()
            cancelNodes.first().getBoundsInScreen(rect)
            val screenWidth = resources.displayMetrics.widthPixels.toFloat()
            val tapX = screenWidth / 2f
            val tapY = rect.centerY().toFloat()

            LogRepository.add("Нашли 'Отмена', нажимаем по центру панели ('Сохранить') в точке [$tapX, $tapY]...")
            performTapAt(tapX, tapY)
            handler.postDelayed({ openSimpla() }, 3000)
            return
        }

        if (attempt <= 15) {
            if (attempt % 5 == 0) {
                LogRepository.add("Ждем появления нижней панели с 'Отмена' ($attempt/15)")
            }
            handler.postDelayed({ clickSaveImageButton(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: панель с кнопкой 'Сохранить' не найдена. Идем в Simpla без фото.")
            openSimpla()
        }
    }

    // =========================================================================
    // ЭТАП 2: ЗАПУСК SIMPLA И ОТКРЫТИЕ ФОРМЫ СОЗДАНИЯ ТРЕНИРОВКИ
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
            handler.postDelayed({ clickTopPlusButton(1) }, 2000)
            return
        }

        if (attempt <= 10) {
            LogRepository.add("Ждем 'Мой день' ($attempt/10)")
            handler.postDelayed({ clickMyDayTab(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: вкладка 'Мой день' не найдена.")
        }
    }

    /**
     * Нажимает на верхнюю кнопку '+' (com.simplerun.app:id/addEvent) на экране 'Мой день'.
     */
    private fun clickTopPlusButton(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return

        val plusById = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/addEvent")
        if (!plusById.isNullOrEmpty()) {
            val rect = Rect()
            plusById.first().getBoundsInScreen(rect)
            LogRepository.add("Нашли иконку '+' (addEvent) в [${rect.left},${rect.top}][${rect.right},${rect.bottom}]. Нажимаем...")
            performClickUpwards(plusById.first())
            handler.postDelayed({ findAddCompleted(1) }, 1500)
            return
        }

        if (attempt <= 8) {
            LogRepository.add("Ждем кнопку '+' (addEvent) в Simpla ($attempt/8)")
            handler.postDelayed({ clickTopPlusButton(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: Кнопка '+' (addEvent) не найдена.")
        }
    }

    /**
     * Выбирает режим 'Добавить выполненную' (com.simplerun.app:id/chAddCompleted)
     * в открывшейся форме события.
     */
    private fun findAddCompleted(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val chAdd = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/chAddCompleted")

        if (!chAdd.isNullOrEmpty()) {
            LogRepository.add("Нашли кнопку добавления (chAddCompleted). Нажимаем...")
            performClickUpwards(chAdd.first())
            handler.postDelayed({ fillForm() }, 2000)
        } else if (attempt <= 5) {
            LogRepository.add("Ждем кнопку 'Добавить выполненную' ($attempt/5)")
            handler.postDelayed({ findAddCompleted(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: Кнопка 'Добавить выполненную' не найдена.")
        }
    }

    // =========================================================================
    // ЭТАП 3: ЗАПОЛНЕНИЕ ВРЕМЕНИ СТАРТА, ДЛИТЕЛЬНОСТИ И ДИСТАНЦИИ В SIMPLA
    // =========================================================================

    private fun fillForm() {
        val rootNode = rootInActiveWindow ?: return

        // Шаг 3.1: Открываем поле 'Время' (время начала тренировки)
        val timeRow = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/llTrainingTime")
        val timeValue = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/tvTrainingTime")
        val targetTimeNode = timeRow?.firstOrNull() ?: timeValue?.firstOrNull()

        if (targetTimeNode != null && performClickUpwards(targetTimeNode)) {
            LogRepository.add("Открываем поле 'Время' (старт: $workoutStartHour:$workoutStartMinute)...")
            handler.postDelayed({ switchTimeToKeyboardAndFill() }, 1500)
        } else {
            LogRepository.add("Не нашли поле 'Время', переходим к длительности...")
            openDurationField()
        }
    }

    /**
     * Переключает круговой циферблат TimePicker на ручной ввод с клавиатуры
     * через системную кнопку android:id/toggle_mode.
     */
    private fun switchTimeToKeyboardAndFill() {
        val rootNode = rootInActiveWindow ?: return
        val toggleBtn = rootNode.findAccessibilityNodeInfosByViewId("android:id/toggle_mode")
        if (!toggleBtn.isNullOrEmpty()) {
            LogRepository.add("Переключаем выбор времени на клавиатуру...")
            performClickUpwards(toggleBtn.first())
            handler.postDelayed({ fillStartTimeInputs() }, 1000)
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
            } else {
                LogRepository.add("ОШИБКА: не нашли 2 поля для ввода времени старта (найдено: ${editTexts.size})")
            }

            clickDialogOk(rootNode)
        } catch (e: Exception) {
            LogRepository.add("ОШИБКА ввода времени начала: ${e.message}")
        }
        handler.postDelayed({ openDurationField() }, 1500)
    }

    /**
     * Шаг 3.2: Открывает диалог 'Длительность' (com.simplerun.app:id/llTrainingDuration).
     */
    private fun openDurationField() {
        val rootNode = rootInActiveWindow ?: return
        val durRow = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/llTrainingDuration")
        val durValue = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/tvTrainingDuration")
        val targetDurNode = durRow?.firstOrNull() ?: durValue?.firstOrNull()

        if (targetDurNode != null && performClickUpwards(targetDurNode)) {
            LogRepository.add("Открываем поле 'Длительность' ($workoutDurHours ч $workoutDurMinutes мин $workoutDurSeconds с)...")
            handler.postDelayed({ fillDurationPickers() }, 1500)
        } else {
            LogRepository.add("Не нашли поле 'Длительность', переходим к дистанции...")
            openDistanceField()
        }
    }

    /**
     * Выставляет значения в 3 барабанах NumberPicker [Часы : Минуты : Секунды].
     * ВАЖНО: стандартный Android NumberPicker не сохраняет значение при вводе через
     * ACTION_SET_TEXT, если его не прокрутили. Поэтому используем пошаговую прокрутку
     * ACTION_SCROLL_FORWARD (каждый шаг увеличивает значение на +1).
     */
    private fun fillDurationPickers() {
        val rootNode = rootInActiveWindow ?: return
        val pickers = mutableListOf<AccessibilityNodeInfo>()
        collectNodesByClass(rootNode, "android.widget.NumberPicker", pickers)

        LogRepository.add("Найдено барабанов NumberPicker: ${pickers.size}")

        if (pickers.size >= 3) {
            // Сортируем барабаны слева направо по координате X: [0]=Часы, [1]=Минуты, [2]=Секунды
            val sortedPickers = pickers.sortedBy {
                val r = Rect()
                it.getBoundsInScreen(r)
                r.left
            }

            scrollPickerSteps(sortedPickers[0], workoutDurHours, "часы") {
                scrollPickerSteps(sortedPickers[1], workoutDurMinutes, "минуты") {
                    scrollPickerSteps(sortedPickers[2], workoutDurSeconds, "секунды") {
                        handler.postDelayed({
                            val currentRoot = rootInActiveWindow
                            if (currentRoot != null) {
                                LogRepository.add("Подтверждаем длительность (OK)...")
                                clickDialogOk(currentRoot)
                            }
                            handler.postDelayed({ openDistanceField() }, 1500)
                        }, 500)
                    }
                }
            }
        } else {
            LogRepository.add("ОШИБКА: барабаны длительности не найдены.")
            clickDialogOk(rootNode)
            handler.postDelayed({ openDistanceField() }, 1500)
        }
    }

    /**
     * Пошагово прокручивает один барабан NumberPicker вперед на заданное число шагов.
     */
    private fun scrollPickerSteps(
        picker: AccessibilityNodeInfo,
        steps: Int,
        label: String,
        onDone: () -> Unit
    ) {
        if (steps <= 0) {
            onDone()
            return
        }
        LogRepository.add("Крутим барабан '$label' на $steps шагов...")
        var currentStep = 0

        fun step() {
            if (currentStep < steps) {
                picker.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                currentStep++
                handler.postDelayed({ step() }, 45)
            } else {
                onDone()
            }
        }
        step()
    }

    /**
     * Шаг 3.3: Открывает поле 'Дистанция, км' (tvFieldValue) на экране формы Simpla.
     */
    private fun openDistanceField() {
        val rootNode = rootInActiveWindow ?: return

        val distValueNodes = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/tvFieldValue")
        val distLabelNodes = rootNode.findAccessibilityNodeInfosByText("Дистанция")

        val targetNode = distValueNodes?.firstOrNull() ?: distLabelNodes?.firstOrNull()

        if (targetNode != null && performClickUpwards(targetNode)) {
            LogRepository.add("Открыли окно ввода дистанции ($workoutDistance км)...")
            handler.postDelayed({ fillDistanceDialog() }, 1500)
        } else {
            LogRepository.add("ОШИБКА: не нашли строку 'Дистанция, км' (tvFieldValue). Пробуем сохранить как есть...")
            clickSaveAndReopen()
        }
    }

    /**
     * Вводит значение дистанции во всплывающее окно и нажимает OK.
     */
    private fun fillDistanceDialog() {
        val rootNode = rootInActiveWindow ?: return
        val editTexts = mutableListOf<AccessibilityNodeInfo>()
        collectNodesByClass(rootNode, "android.widget.EditText", editTexts)

        if (editTexts.isNotEmpty()) {
            val targetEdit = editTexts.last()
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutDistance)
            }
            targetEdit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            LogRepository.add("Ввели дистанцию: $workoutDistance")
            handler.postDelayed({
                val currentRoot = rootInActiveWindow
                if (currentRoot != null) clickDialogOk(currentRoot)
                handler.postDelayed({ clickSaveAndReopen() }, 1500)
            }, 500)
        } else {
            LogRepository.add("ОШИБКА: поле ввода внутри диалога дистанции не найдено.")
            clickDialogOk(rootNode)
            handler.postDelayed({ clickSaveAndReopen() }, 1500)
        }
    }

    // =========================================================================
    // ЭТАП 4: СОХРАНЕНИЕ ТРЕНИРОВКИ И ПЕРЕХОД К ВЫБОРУ ФОТО КАРТЫ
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

        val commaDistance = workoutDistance.replace(".", ",")
        var textNodes = rootNode.findAccessibilityNodeInfosByText(commaDistance)
        if (textNodes.isNullOrEmpty()) {
            textNodes = rootNode.findAccessibilityNodeInfosByText(workoutDistance)
        }

        if (!textNodes.isNullOrEmpty()) {
            if (performClickUpwards(textNodes.first())) {
                LogRepository.add("Открыли созданную тренировку на редактирование.")
                handler.postDelayed({ scrollAndFindPhoto(1) }, 2000)
                return
            }
        }

        if (attempt <= 10) {
            LogRepository.add("Ждем тренировку в списке по '$commaDistance' / '$workoutDistance' ($attempt/10)")
            handler.postDelayed({ findCreatedWorkoutInList(attempt + 1) }, 1500)
        } else {
            LogRepository.add("ОШИБКА: созданная тренировка не найдена в списке.")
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
    // ВСПОМОГАТЕЛЬНЫЕ МЕТОДЫ ДЛЯ ПОИСКА, КЛИКОВ И ЖЕСТОВ
    // =========================================================================

    private fun clickDialogOk(rootNode: AccessibilityNodeInfo) {
        val okBtn = rootNode.findAccessibilityNodeInfosByViewId("android:id/button1")
        if (!okBtn.isNullOrEmpty()) {
            performClickUpwards(okBtn.first())
            return
        }
        val okText = rootNode.findAccessibilityNodeInfosByText("OK")
        if (!okText.isNullOrEmpty()) {
            performClickUpwards(okText.first())
            return
        }
        val okRu = rootNode.findAccessibilityNodeInfosByText("ОК")
        if (!okRu.isNullOrEmpty()) {
            performClickUpwards(okRu.first())
        }
    }

    private fun collectNodesByClass(
        node: AccessibilityNodeInfo,
        className: String,
        result: MutableList<AccessibilityNodeInfo>
    ) {
        if (node.className?.toString() == className) {
            result.add(node)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectNodesByClass(child, className, result)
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

    private fun performTapAt(x: Float, y: Float) {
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
