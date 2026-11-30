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

    // --- АВТОМАТИЗАЦИЯ ---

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
        var clickableNode: AccessibilityNodeInfo? = node
        while (clickableNode != null && !clickableNode.isClickable) {
            clickableNode = clickableNode.parent
        }

        if (clickableNode != null) clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        else node.performAction(AccessibilityNodeInfo.ACTION_CLICK)

        handler.postDelayed({ findLatestWorkout(attempt + 1) }, 2500)
    }

    private fun processWorkout(workoutNode: AccessibilityNodeInfo) {
        val desc = workoutNode.contentDescription?.toString() ?: ""
        if (desc.isEmpty()) return

        LogRepository.add("Найдена тренировка: $desc")

        try {
            val parts = desc.split(", ")
            workoutType = parts.getOrElse(0) { "" }
            workoutDistance = parts.getOrElse(1) { "0" }.replace(" км", "").replace(",", ".")

            val timeStr = parts.getOrElse(2) { "" }
            workoutTimeHours = Regex("(\\d+)\\s*час").find(timeStr)?.groupValues?.get(1) ?: "0"
            workoutTimeMinutes = Regex("(\\d+)\\s*мин").find(timeStr)?.groupValues?.get(1) ?: "0"

            LogRepository.add("Данные: $workoutType, $workoutDistance км, $workoutTimeHours ч $workoutTimeMinutes мин")
            LogRepository.add("Открываем детали тренировки. Ждем загрузки карты...")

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
            LogRepository.add("Экран загрузился! Нашли кнопку 'Поделиться'. Нажимаем...")
            shareBtn.first().performAction(AccessibilityNodeInfo.ACTION_CLICK)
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

        // 1. Поиск по слову "Сохранить" во всем дереве
        val saveNode = findNodeByTextOrDescContains(rootNode, "Сохранить")
        if (saveNode != null && performClickUpwards(saveNode)) {
            LogRepository.add("УСПЕХ! Нашли и нажали 'Сохранить'. Ждем 3 секунды...")
            handler.postDelayed({ openSimpla() }, 3000)
            return
        }

        // 2. Если на экране есть кнопка "Отмена", ищем соседнюю кнопку справа ("Сохранить")
        val cancelNodes = rootNode.findAccessibilityNodeInfosByText("Отмена")
        if (!cancelNodes.isNullOrEmpty()) {
            val cancelRect = Rect()
            cancelNodes.first().getBoundsInScreen(cancelRect)
            val screenRect = Rect()
            rootNode.getBoundsInScreen(screenRect)
            val tapX = (screenRect.width() * 0.50f)
            val tapY = cancelRect.centerY().toFloat()
            LogRepository.add("Нашли 'Отмена', нажимаем по центру панели ('Сохранить') в точке [$tapX, $tapY]...")
            tapAtCoordinates(tapX, tapY) {
                handler.postDelayed({ openSimpla() }, 3000)
            }
            return
        }

        if (attempt <= 10) {
            if (attempt % 5 == 0) {
                LogRepository.add("Ждем появления кнопки 'Сохранить' ($attempt/10)")
            }
            handler.postDelayed({ clickSaveImageButton(attempt + 1) }, 1000)
        } else {
            // 3. Запасной клик по координатам нижней центральной кнопки (50% ширины, 90% высоты)
            val screenRect = Rect()
            rootNode.getBoundsInScreen(screenRect)
            if (screenRect.width() > 0 && screenRect.height() > 0) {
                val tapX = screenRect.width() * 0.50f
                val tapY = screenRect.height() * 0.90f
                LogRepository.add("Жмем 'Сохранить' по координатам нижней панели [$tapX, $tapY]...")
                tapAtCoordinates(tapX, tapY) {
                    handler.postDelayed({ openSimpla() }, 3000)
                }
            } else {
                LogRepository.add("ОШИБКА: не удалось определить размеры экрана для нажатия 'Сохранить'.")
                openSimpla()
            }
        }
    }

    private fun tapAtCoordinates(x: Float, y: Float, onDone: (() -> Unit)? = null) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 100))
            .build()
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                onDone?.invoke()
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                LogRepository.add("ПРЕДУПРЕЖДЕНИЕ: жест нажатия отменен системой")
                onDone?.invoke()
            }
        }, null)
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

        val byText = rootNode.findAccessibilityNodeInfosByText("Мой день")
        if (!byText.isNullOrEmpty()) {
            for (node in byText) {
                if (performClickUpwards(node)) {
                    LogRepository.add("Кликнули 'Мой день' по тексту. Ждем 2 сек...")
                    handler.postDelayed({ clickTopPlusButton(1) }, 2000)
                    return
                }
            }
        }

        if (attempt <= 10) {
            LogRepository.add("Ждем 'Мой день' ($attempt/10)")
            handler.postDelayed({ clickMyDayTab(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: вкладка 'Мой день' не найдена.")
        }
    }

    private fun clickTopPlusButton(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return

        // Сначала проверяем, не видна ли сразу кнопка chAddCompleted
        val chAdd = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/chAddCompleted")
        if (!chAdd.isNullOrEmpty()) {
            LogRepository.add("Нашли кнопку chAddCompleted сразу! Нажимаем...")
            performClickUpwards(chAdd.first())
            handler.postDelayed({ fillForm() }, 2000)
            return
        }

        // Ищем кликабельные кнопки в правом верхнем углу (знак '+' слева от календаря)
        val screenRect = Rect()
        rootNode.getBoundsInScreen(screenRect)
        val topButtons = mutableListOf<Pair<AccessibilityNodeInfo, Rect>>()
        collectTopRightClickableNodes(rootNode, screenRect, topButtons)

        if (topButtons.isNotEmpty()) {
            // Сортируем слева направо: первая кнопка — это '+', вторая — календарь
            topButtons.sortBy { it.second.left }
            val plusBtn = topButtons.first().first
            LogRepository.add("Нашли верхнюю кнопку '+' (${plusBtn.viewIdResourceName ?: "без ID"}). Нажимаем...")
            plusBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            handler.postDelayed({ findAddCompleted(1) }, 1500)
            return
        }

        if (attempt <= 8) {
            LogRepository.add("Ждем кнопку '+' в правом верхнем углу Simpla ($attempt/8)")
            handler.postDelayed({ clickTopPlusButton(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: кнопка '+' не найдена в Simpla.")
        }
    }

    private fun collectTopRightClickableNodes(
        node: AccessibilityNodeInfo,
        screenRect: Rect,
        result: MutableList<Pair<AccessibilityNodeInfo, Rect>>
    ) {
        if (node.isClickable) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0 &&
                rect.top < screenRect.height() * 0.16 &&
                rect.left > screenRect.width() * 0.60
            ) {
                result.add(Pair(node, rect))
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectTopRightClickableNodes(child, screenRect, result)
        }
    }

    private fun findAddCompleted(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return

        // Если форма добавления уже открылась (видны поля etValue) — сразу заполняем её
        val fields = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/etValue")
        if (!fields.isNullOrEmpty()) {
            LogRepository.add("Форма тренировки уже открыта! Заполняем...")
            fillForm()
            return
        }

        val chAdd = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/chAddCompleted")
        if (!chAdd.isNullOrEmpty()) {
            LogRepository.add("Нашли кнопку 'Добавить выполненную' (chAddCompleted). Нажимаем...")
            performClickUpwards(chAdd.first())
            handler.postDelayed({ fillForm() }, 2000)
        } else if (attempt <= 5) {
            LogRepository.add("Ждем меню добавления в Simpla ($attempt/5)")
            handler.postDelayed({ findAddCompleted(attempt + 1) }, 1000)
        } else {
            LogRepository.add("Пробуем заполнить форму напрямую...")
            fillForm()
        }
    }

    private fun fillForm() {
        val rootNode = rootInActiveWindow ?: return

        val fields = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/etValue")
        if (!fields.isNullOrEmpty()) {
            LogRepository.add("Нашли ${fields.size} полей etValue. Первое заполняем как дистанцию: $workoutDistance")
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutDistance) }
            fields.first().performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } else {
            LogRepository.add("ОШИБКА: поля etValue не найдены — дистанция не введена")
        }

        val timeField = rootNode.findAccessibilityNodeInfosByText("Время")
        if (!timeField.isNullOrEmpty() && performClickUpwards(timeField.first())) {
            LogRepository.add("Открываем поле 'Время'...")
            handler.postDelayed({ fillTimePicker() }, 1500)
        } else {
            LogRepository.add("Не нашли поле 'Время', пропускаем ввод времени")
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
                hourField.first().performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, argsH)

                val argsM = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutTimeMinutes) }
                minField.first().performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, argsM)

                LogRepository.add("Ввели время: $workoutTimeHours:$workoutTimeMinutes")

                val okBtn = rootNode.findAccessibilityNodeInfosByViewId("android:id/button1")
                if (!okBtn.isNullOrEmpty()) okBtn.first().performAction(AccessibilityNodeInfo.ACTION_CLICK)
                else performGlobalAction(GLOBAL_ACTION_BACK)
            } else {
                LogRepository.add("ОШИБКА: поля времени (input_hour/input_minute) не найдены.")
            }
        } catch (e: Exception) {
            LogRepository.add("ОШИБКА ввода времени: ${e.message}")
        }
        handler.postDelayed({ clickSaveAndReopen() }, 1500)
    }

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

        val textNodes = rootNode.findAccessibilityNodeInfosByText(workoutDistance)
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
