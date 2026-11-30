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
    private var workoutStartHour = "12"
    private var workoutStartMinute = "00"
    private var workoutDurHours = "0"
    private var workoutDurMinutes = "0"
    private var workoutDurSeconds = "0"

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
            workoutDurHours = Regex("(\\d+)\\s*час").find(timeStr)?.groupValues?.get(1) ?: "0"
            workoutDurMinutes = Regex("(\\d+)\\s*мин").find(timeStr)?.groupValues?.get(1) ?: "0"
            workoutDurSeconds = Regex("(\\d+)\\s*с").find(timeStr)?.groupValues?.get(1) ?: "0"

            val startMatch = Regex("\\b(\\d{1,2}):(\\d{2})\\b").find(desc)
            if (startMatch != null) {
                workoutStartHour = startMatch.groupValues[1]
                workoutStartMinute = startMatch.groupValues[2]
            }

            LogRepository.add("Данные: $workoutType, $workoutDistance км, старт $workoutStartHour:$workoutStartMinute, длит. $workoutDurHours ч $workoutDurMinutes мин $workoutDurSeconds с")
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

        val saveNode = findNodeByTextOrDescContains(rootNode, "Сохранить")
        if (saveNode != null && performClickUpwards(saveNode)) {
            LogRepository.add("УСПЕХ! Нашли и нажали 'Сохранить'. Ждем 3 секунды...")
            handler.postDelayed({ openSimpla() }, 3000)
            return
        }

        val cancelNode = findNodeByTextOrDescContains(rootNode, "Отмена")
        if (cancelNode != null) {
            val rect = Rect()
            cancelNode.getBoundsInScreen(rect)
            val screenWidth = resources.displayMetrics.widthPixels.toFloat()
            val tapX = screenWidth / 2f
            val tapY = rect.centerY().toFloat()
            LogRepository.add("Нашли 'Отмена', нажимаем по центру панели ('Сохранить') в точке [$tapX, $tapY]...")
            tapAt(tapX, tapY)
            handler.postDelayed({ openSimpla() }, 3000)
            return
        }

        if (attempt <= 15) {
            if (attempt % 5 == 0) {
                LogRepository.add("Ждем появления кнопки 'Сохранить' ($attempt/15)")
            }
            handler.postDelayed({ clickSaveImageButton(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: Кнопка 'Сохранить' не найдена. Идем в Simpla.")
            openSimpla()
        }
    }

    private fun tapAt(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
            .build()
        dispatchGesture(gesture, null, null)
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

    // --- SIMPLA ---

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

        val addById = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/addEvent")
        if (!addById.isNullOrEmpty()) {
            val rect = Rect()
            addById.first().getBoundsInScreen(rect)
            LogRepository.add("Нашли иконку '+' (com.simplerun.app:id/addEvent) в [${rect.left},${rect.top}][${rect.right},${rect.bottom}]. Нажимаем...")
            performClickUpwards(addById.first())
            handler.postDelayed({ findAddCompleted(1) }, 1500)
            return
        }

        val screenWidth = resources.displayMetrics.widthPixels
        val topIcons = mutableListOf<Pair<AccessibilityNodeInfo, Rect>>()
        collectTopRightIcons(rootNode, screenWidth, topIcons)

        if (topIcons.isNotEmpty()) {
            val leftMost = topIcons.minByOrNull { it.second.left }!!
            LogRepository.add("Нашли верхнюю иконку '+' по позиции [${leftMost.second.left},${leftMost.second.top}]. Нажимаем...")
            performClickUpwards(leftMost.first)
            handler.postDelayed({ findAddCompleted(1) }, 1500)
            return
        }

        if (attempt <= 5) {
            LogRepository.add("Ждем кнопку '+' на экране 'Мой день' ($attempt/5)")
            handler.postDelayed({ clickTopPlusButton(attempt + 1) }, 1000)
        } else {
            val tapX = screenWidth * 0.81f
            LogRepository.add("Жмем по координатам кнопки '+' [$tapX, 185.0]...")
            tapAt(tapX, 185f)
            handler.postDelayed({ findAddCompleted(1) }, 1500)
        }
    }

    private fun collectTopRightIcons(
        node: AccessibilityNodeInfo,
        screenWidth: Int,
        result: MutableList<Pair<AccessibilityNodeInfo, Rect>>
    ) {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val hasText = !node.text.isNullOrEmpty()
        if (node.isClickable && !hasText && rect.top in 50..255 && rect.left > (screenWidth * 0.65).toInt() && rect.width() in 40..200) {
            result.add(Pair(node, rect))
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectTopRightIcons(child, screenWidth, result)
        }
    }

    private fun findAddCompleted(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val chAdd = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/chAddCompleted")

        if (!chAdd.isNullOrEmpty()) {
            LogRepository.add("Нашли кнопку добавления (chAddCompleted). Нажимаем...")
            performClickUpwards(chAdd.first())
            handler.postDelayed({ startFillingForm() }, 2000)
        } else if (attempt <= 5) {
            LogRepository.add("Ждем меню добавления в Simpla ($attempt/5)")
            handler.postDelayed({ findAddCompleted(attempt + 1) }, 1000)
        } else {
            LogRepository.add("Пробуем заполнить форму напрямую...")
            startFillingForm()
        }
    }

    private fun startFillingForm() {
        val rootNode = rootInActiveWindow ?: return

        val formNodes = mutableListOf<String>()
        collectFormStructure(rootNode, formNodes)
        LogRepository.add("Структура формы Simpla: ${formNodes.joinToString(" | ")}")

        val timeField = rootNode.findAccessibilityNodeInfosByText("Время")
        if (!timeField.isNullOrEmpty() && performClickUpwards(timeField.first())) {
            LogRepository.add("Открываем поле 'Время' (старт: $workoutStartHour:$workoutStartMinute)...")
            handler.postDelayed({ switchToKeyboardAndFillStartTime() }, 1500)
        } else {
            LogRepository.add("Не нашли поле 'Время', переходим к длительности...")
            openDurationField()
        }
    }

    private fun collectFormStructure(node: AccessibilityNodeInfo, list: MutableList<String>) {
        val id = node.viewIdResourceName?.substringAfterLast('/')
        val text = node.text?.toString()?.trim()
        val cls = node.className?.toString()?.substringAfterLast('.')
        if (id != null || !text.isNullOrEmpty()) {
            list.add("${cls ?: ""}(id=${id ?: "-"},t=${text ?: "-"})")
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectFormStructure(child, list)
        }
    }

    private fun switchToKeyboardAndFillStartTime() {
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
            collectEditTexts(rootNode, editTexts)

            if (editTexts.size >= 2) {
                val argsH = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutStartHour) }
                editTexts[0].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, argsH)

                val argsM = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutStartMinute) }
                editTexts[1].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, argsM)

                LogRepository.add("Ввели время начала: $workoutStartHour:$workoutStartMinute")

                val okBtn = rootNode.findAccessibilityNodeInfosByViewId("android:id/button1")
                    ?.firstOrNull() ?: findNodeByTextOrDescContains(rootNode, "OK")
                if (okBtn != null) {
                    performClickUpwards(okBtn)
                } else {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
            } else {
                LogRepository.add("ОШИБКА: не нашли 2 поля для ввода времени старта (найдено: ${editTexts.size}). Закрываем окно.")
                val cancelBtn = findNodeByTextOrDescContains(rootNode, "ОТМЕНА")
                if (cancelBtn != null) performClickUpwards(cancelBtn)
            }
        } catch (e: Exception) {
            LogRepository.add("ОШИБКА ввода времени старта: ${e.message}")
        }
        handler.postDelayed({ openDurationField() }, 1500)
    }

    private fun openDurationField() {
        val rootNode = rootInActiveWindow ?: return
        val durField = rootNode.findAccessibilityNodeInfosByText("Длительность")
        if (!durField.isNullOrEmpty() && performClickUpwards(durField.first())) {
            LogRepository.add("Открываем поле 'Длительность' ($workoutDurHours ч $workoutDurMinutes мин $workoutDurSeconds с)...")
            handler.postDelayed({ fillDurationPickers() }, 1500)
        } else {
            LogRepository.add("Не нашли поле 'Длительность', переходим к дистанции...")
            fillDistanceField()
        }
    }

    private fun fillDurationPickers() {
        val rootNode = rootInActiveWindow ?: return
        try {
            val pickers = mutableListOf<AccessibilityNodeInfo>()
            collectNumberPickers(rootNode, pickers)
            LogRepository.add("Найдено барабанов NumberPicker: ${pickers.size}")

            if (pickers.size >= 3) {
                setPickerValue(pickers[0], workoutDurHours.toIntOrNull() ?: 0)
                setPickerValue(pickers[1], workoutDurMinutes.toIntOrNull() ?: 0)
                setPickerValue(pickers[2], workoutDurSeconds.toIntOrNull() ?: 0)
            } else {
                val edits = mutableListOf<AccessibilityNodeInfo>()
                collectEditTexts(rootNode, edits)
                LogRepository.add("Полей внутри диалога длительности: ${edits.size}")
                if (edits.size >= 3) {
                    edits[0].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutDurHours)
                    })
                    edits[1].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutDurMinutes)
                    })
                    edits[2].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutDurSeconds)
                    })
                }
            }

            handler.postDelayed({
                val curRoot = rootInActiveWindow
                val okBtn = curRoot?.findAccessibilityNodeInfosByViewId("android:id/button1")?.firstOrNull()
                    ?: curRoot?.let { findNodeByTextOrDescContains(it, "OK") }
                if (okBtn != null) {
                    LogRepository.add("Подтверждаем длительность (OK)...")
                    performClickUpwards(okBtn)
                }
                handler.postDelayed({ fillDistanceField() }, 1500)
            }, 1200)
        } catch (e: Exception) {
            LogRepository.add("ОШИБКА в диалоге длительности: ${e.message}")
            handler.postDelayed({ fillDistanceField() }, 1500)
        }
    }

    private fun setPickerValue(picker: AccessibilityNodeInfo, targetValue: Int) {
        if (targetValue <= 0) return

        val childEdits = mutableListOf<AccessibilityNodeInfo>()
        collectEditTexts(picker, childEdits)
        if (childEdits.isNotEmpty()) {
            val ok = childEdits.first().performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, targetValue.toString())
                }
            )
            if (ok) {
                LogRepository.add("Установили значение $targetValue в барабан через текст")
                return
            }
        }

        val steps = targetValue.coerceAtMost(60)
        for (i in 0 until steps) {
            picker.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        }
        LogRepository.add("Прокрутили барабан на $steps шагов")
    }

    private fun collectNumberPickers(node: AccessibilityNodeInfo, list: MutableList<AccessibilityNodeInfo>) {
        if (node.className?.toString()?.contains("NumberPicker", ignoreCase = true) == true) {
            list.add(node)
            return
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectNumberPickers(child, list)
        }
    }

    private fun collectEditTexts(node: AccessibilityNodeInfo, list: MutableList<AccessibilityNodeInfo>) {
        if (node.className?.toString()?.contains("EditText", ignoreCase = true) == true) {
            list.add(node)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectEditTexts(child, list)
        }
    }

    private fun fillDistanceField() {
        val rootNode = rootInActiveWindow ?: return

        val fields = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/etValue")
        if (!fields.isNullOrEmpty()) {
            LogRepository.add("Нашли etValue. Заполняем дистанцию: $workoutDistance")
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutDistance) }
            fields.first().performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            handler.postDelayed({ clickSaveAndReopen(1) }, 1000)
            return
        }

        val edits = mutableListOf<AccessibilityNodeInfo>()
        collectEditTexts(rootNode, edits)
        if (edits.isNotEmpty()) {
            LogRepository.add("Нашли текстовое поле (${edits.size} шт). Вводим дистанцию: $workoutDistance")
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutDistance) }
            edits.first().performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            handler.postDelayed({ clickSaveAndReopen(1) }, 1000)
            return
        }

        val distLabel = rootNode.findAccessibilityNodeInfosByText("Расстояние").firstOrNull()
            ?: rootNode.findAccessibilityNodeInfosByText("Дистанция").firstOrNull()
        if (distLabel != null) {
            LogRepository.add("Нашли строку дистанции по тексту, нажимаем...")
            performClickUpwards(distLabel)
        } else {
            LogRepository.add("Поле дистанции не найдено на текущем экране.")
        }

        handler.postDelayed({ clickSaveAndReopen(1) }, 1500)
    }

    private fun clickSaveAndReopen(attempt: Int = 1) {
        val rootNode = rootInActiveWindow ?: return
        val saveBtn = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/save")
            ?.firstOrNull() ?: findNodeByTextOrDescContains(rootNode, "СОХРАНИТЬ")
        if (saveBtn != null) {
            performClickUpwards(saveBtn)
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
            .ifEmpty { rootNode.findAccessibilityNodeInfosByText(commaDist) }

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
