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
import java.time.LocalDate
import java.time.temporal.ChronoUnit

class WorkoutSyncAccessibilityService : AccessibilityService() {

    companion object {
        private var instance: WorkoutSyncAccessibilityService? = null
        fun getInstance(): WorkoutSyncAccessibilityService? = instance
    }

    private var inspectorMode = false
    private var syncDaysPeriod = 2
    private val handler = Handler(Looper.getMainLooper())

    private var currentSignature = ""
    private var workoutType = ""
    private var workoutDistance = ""
    private var workoutDate: LocalDate = LocalDate.now()
    private var startHour = "12"
    private var startMinute = "00"
    private var durationHours = 0
    private var durationMinutes = 0
    private var durationSeconds = 0
    private var scrollAttemptsInSamsung = 0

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
                    LogRepository.add(
                        "=== ЭЛЕМЕНТ ===\n" +
                        "package: ${source.packageName}\n" +
                        "viewId: ${source.viewIdResourceName ?: "null"}\n" +
                        "text: ${source.text ?: "null"}\n" +
                        "desc: ${source.contentDescription ?: "null"}\n" +
                        "bounds: [${rect.left},${rect.top}][${rect.right},${rect.bottom}]"
                    )
                }
            }
        }
    }

    fun dumpActiveWindowTree() {
        val root = rootInActiveWindow ?: return
        LogRepository.add("=== ДАМП ДЕРЕВА (${root.packageName}) ===")
        dumpNode(root, 0)
    }

    private fun dumpNode(node: AccessibilityNodeInfo, depth: Int) {
        val indent = "  ".repeat(depth)
        val rect = Rect()
        node.getBoundsInScreen(rect)
        LogRepository.add(
            "$indent└ ${node.className?.toString()?.substringAfterLast('.') ?: "?"} " +
            "id=${node.viewIdResourceName ?: "-"} text=\"${node.text ?: ""}\" " +
            "[${rect.left},${rect.top}][${rect.right},${rect.bottom}]"
        )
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
        syncDaysPeriod = prefs.getInt("sync_days_period", 2)
    }

    fun startAutomation() {
        updateSettings()
        scrollAttemptsInSamsung = 0
        LogRepository.add("Сброс окон. Ищем тренировки за $syncDaysPeriod дн...")
        resetApps {
            val intent = packageManager.getLaunchIntentForPackage("com.sec.android.app.shealth")
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                startActivity(intent)
                handler.postDelayed({ openWorkoutsList(1) }, 4000)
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

    private fun openWorkoutsList(attempt: Int) {
        val rootNode = rootInActiveWindow
        if (rootNode == null || rootNode.packageName != "com.sec.android.app.shealth") {
            if (attempt <= 15) handler.postDelayed({ openWorkoutsList(attempt + 1) }, 1000)
            return
        }

        val workouts = rootNode.findAccessibilityNodeInfosByViewId(
            "com.sec.android.app.shealth:id/workout_total_view"
        )
        if (!workouts.isNullOrEmpty()) {
            switchToWeeksTabAndScan()
            return
        }

        val weekTile = rootNode.findAccessibilityNodeInfosByText("Тренировки на этой неделе")
        if (!weekTile.isNullOrEmpty()) {
            performClickUpwards(weekTile.first())
            handler.postDelayed({ openWorkoutsList(attempt + 1) }, 2500)
            return
        }

        val activityTabs = rootNode.findAccessibilityNodeInfosByText("Активность")
        if (!activityTabs.isNullOrEmpty()) {
            for (tab in activityTabs) {
                if (tab.isClickable || tab.parent?.isClickable == true) {
                    performClickUpwards(tab)
                    handler.postDelayed({ openWorkoutsList(attempt + 1) }, 2500)
                    return
                }
            }
        }

        if (attempt <= 15) handler.postDelayed({ openWorkoutsList(attempt + 1) }, 1500)
    }

    private fun switchToWeeksTabAndScan() {
        val rootNode = rootInActiveWindow ?: return
        val weeksTab = rootNode.findAccessibilityNodeInfosByText("Недели")?.firstOrNull()
        if (weeksTab != null) {
            LogRepository.add("Переключаем отображение на вкладку 'Недели'...")
            performClickUpwards(weeksTab)
            handler.postDelayed({ scanWorkoutsForPeriod() }, 2000)
        } else {
            scanWorkoutsForPeriod()
        }
    }

    private fun scanWorkoutsForPeriod() {
        val rootNode = rootInActiveWindow ?: return
        val workouts = rootNode.findAccessibilityNodeInfosByViewId(
            "com.sec.android.app.shealth:id/workout_total_view"
        ) ?: emptyList()

        val today = LocalDate.now()
        var reachedOlderThanPeriod = false

        for (node in workouts) {
            val desc = node.contentDescription?.toString() ?: continue
            if (desc.isEmpty()) continue

            val parsedDate = parseRussianDateFromSamsung(desc, today)
            val daysAgo = ChronoUnit.DAYS.between(parsedDate, today)

            if (daysAgo > syncDaysPeriod) {
                reachedOlderThanPeriod = true
                continue
            }

            if (SyncedWorkoutsStore.isSynced(this, desc)) {
                LogRepository.add("Пропускаем дубль: $desc")
                continue
            }

            LogRepository.add("Найдена новая тренировка ($parsedDate): $desc")
            startProcessingWorkout(node, desc, parsedDate)
            return
        }

        if (!reachedOlderThanPeriod && scrollAttemptsInSamsung < 6) {
            scrollAttemptsInSamsung++
            LogRepository.add("Листаем список вниз ($scrollAttemptsInSamsung/6)...")
            val scrollable = findScrollableNode(rootNode) ?: rootNode
            scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            handler.postDelayed({ scanWorkoutsForPeriod() }, 1500)
        } else {
            LogRepository.add("=== ВСЕ ТРЕНИРОВКИ ЗА $syncDaysPeriod ДН. ПЕРЕНЕСЕНЫ! ===")
        }
    }

    private fun parseRussianDateFromSamsung(desc: String, today: LocalDate): LocalDate {
        val lower = desc.lowercase()
        if (lower.contains("сегодня")) return today
        if (lower.contains("вчера")) return today.minusDays(1)

        val months = mapOf(
            "янв" to 1, "фев" to 2, "мар" to 3, "апр" to 4,
            "мая" to 5, "май" to 5, "июн" to 6, "июл" to 7,
            "авг" to 8, "сен" to 9, "окт" to 10, "ноя" to 11, "дек" to 12
        )
        val match = Regex("(\\d{1,2})\\s+([а-яё]{3,})").find(lower)
        if (match != null) {
            val day = match.groupValues.getOrElse(1) { "1" }.toIntOrNull() ?: today.dayOfMonth
            val monPrefix = match.groupValues.getOrElse(2) { "" }.take(3)
            val month = months[monPrefix] ?: today.monthValue
            var year = today.year
            var candidate = runCatching { LocalDate.of(year, month, day) }.getOrNull() ?: today
            if (candidate.isAfter(today.plusDays(1))) {
                year -= 1
                candidate = runCatching { LocalDate.of(year, month, day) }.getOrNull() ?: today
            }
            return candidate
        }
        return today
    }

    private fun startProcessingWorkout(workoutNode: AccessibilityNodeInfo, desc: String, date: LocalDate) {
        currentSignature = desc
        workoutDate = date
        try {
            val parts = desc.split(", ")
            workoutType = parts.getOrElse(0) { "" }
            workoutDistance = parts.getOrElse(1) { "0" }
                .replace(" км", "").replace(",", ".").trim()

            val durationStr = parts.getOrElse(2) { "" }
            durationHours = Regex("(\\d+)\\s*час").find(durationStr)
                ?.groupValues?.getOrElse(1) { "0" }?.toIntOrNull() ?: 0
            durationMinutes = Regex("(\\d+)\\s*мин").find(durationStr)
                ?.groupValues?.getOrElse(1) { "0" }?.toIntOrNull() ?: 0
            durationSeconds = Regex("(\\d+)\\s*с(?:\\b|\\.|\\s|$)").find(durationStr)
                ?.groupValues?.getOrElse(1) { "0" }?.toIntOrNull() ?: 0

            val timeMatch = Regex("\\b(\\d{1,2}):(\\d{2})\\b").find(desc)
            if (timeMatch != null) {
                startHour = timeMatch.groupValues.getOrElse(1) { "12" }.padStart(2, '0')
                startMinute = timeMatch.groupValues.getOrElse(2) { "00" }.padStart(2, '0')
            }

            workoutNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            handler.postDelayed({ clickShareButton(1) }, 3000)
        } catch (e: Exception) {
            LogRepository.add("ОШИБКА разбора: ${e.message}")
        }
    }

    private fun clickShareButton(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val shareBtn = rootNode.findAccessibilityNodeInfosByViewId(
            "com.sec.android.app.shealth:id/exercise_workout_result_share_button"
        )
        if (!shareBtn.isNullOrEmpty()) {
            shareBtn.first().performAction(AccessibilityNodeInfo.ACTION_CLICK)
            handler.postDelayed({ clickMapGraphTab(1) }, 3000)
        } else if (attempt <= 15) {
            handler.postDelayed({ clickShareButton(attempt + 1) }, 1000)
        } else {
            openSimplaClean()
        }
    }

    private fun clickMapGraphTab(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        var mapTab = rootNode.findAccessibilityNodeInfosByText("Карта/график")
        if (mapTab.isNullOrEmpty()) mapTab = rootNode.findAccessibilityNodeInfosByText("Карта")
        if (!mapTab.isNullOrEmpty()) {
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
            handler.postDelayed({ openSimplaClean() }, 3000)
            return
        }
        val cancelNodes = rootNode.findAccessibilityNodeInfosByText("Отмена")
        if (!cancelNodes.isNullOrEmpty()) {
            val rect = Rect()
            cancelNodes.first().getBoundsInScreen(rect)
            if (rect.centerY() > 0) {
                tapAt(resources.displayMetrics.widthPixels / 2f, rect.centerY().toFloat())
                handler.postDelayed({ openSimplaClean() }, 3000)
                return
            }
        }
        if (attempt <= 15) handler.postDelayed({ clickSaveImageButton(attempt + 1) }, 1000)
        else openSimplaClean()
    }

    private fun openSimplaClean() {
        LogRepository.add("Чистый запуск Simpla...")
        resetApps {
            val intent = packageManager.getLaunchIntentForPackage("com.simplerun.app")
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                startActivity(intent)
                handler.postDelayed({ clickMyDayTab(1) }, 3500)
            }
        }
    }

    private fun clickMyDayTab(attempt: Int) {
        val rootNode = rootInActiveWindow
        if (rootNode == null) {
            if (attempt <= 10) handler.postDelayed({ clickMyDayTab(attempt + 1) }, 1000)
            return
        }
        val myDayById = rootNode.findAccessibilityNodeInfosByViewId(
            "com.simplerun.app:id/main_my_day_events"
        )
        if (!myDayById.isNullOrEmpty()) {
            performClickUpwards(myDayById.first())
            handler.postDelayed({ clickPlusButton(1) }, 2000)
            return
        }
        if (attempt <= 10) handler.postDelayed({ clickMyDayTab(attempt + 1) }, 1000)
    }

    private fun clickPlusButton(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val addEventBtn = rootNode.findAccessibilityNodeInfosByViewId(
            "com.simplerun.app:id/addEvent"
        )
        if (!addEventBtn.isNullOrEmpty()) {
            performClickUpwards(addEventBtn.first())
            handler.postDelayed({ findAddCompleted(1) }, 1500)
            return
        }
        if (attempt <= 8) handler.postDelayed({ clickPlusButton(attempt + 1) }, 1000)
    }

    private fun findAddCompleted(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val chAdd = rootNode.findAccessibilityNodeInfosByViewId(
            "com.simplerun.app:id/chAddCompleted"
        )
        if (!chAdd.isNullOrEmpty()) {
            performClickUpwards(chAdd.first())
            handler.postDelayed({ openDateFieldIfNeeded() }, 2000)
        } else if (attempt <= 5) {
            handler.postDelayed({ findAddCompleted(attempt + 1) }, 1000)
        } else {
            openDateFieldIfNeeded()
        }
    }

    private fun openDateFieldIfNeeded() {
        if (workoutDate == LocalDate.now()) {
            openStartTimeField()
            return
        }
        val rootNode = rootInActiveWindow ?: return
        val dateRow = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/llTrainingDate")?.firstOrNull()
            ?: rootNode.findAccessibilityNodeInfosByText("Дата")?.firstOrNull()
        if (dateRow != null && performClickUpwards(dateRow)) {
            LogRepository.add("Выбираем дату: $workoutDate...")
            handler.postDelayed({ selectDateInCalendar(0) }, 1500)
        } else {
            openStartTimeField()
        }
    }

    private fun selectDateInCalendar(monthShiftStep: Int) {
        val today = LocalDate.now()
        val monthsDiff = (today.year - workoutDate.year) * 12 + (today.monthValue - workoutDate.monthValue)

        if (monthShiftStep < monthsDiff) {
            val prevMonthBtn = findNodeByViewIdInAllWindows("android:id/prev")
                ?: findNodeByTextInAllWindows("<")
            if (prevMonthBtn != null) {
                performClickUpwards(prevMonthBtn)
                handler.postDelayed({ selectDateInCalendar(monthShiftStep + 1) }, 800)
                return
            }
        }

        val dayStr = workoutDate.dayOfMonth.toString()
        val dayNode = findNodeByTextInAllWindows(dayStr)
        if (dayNode != null) performClickUpwards(dayNode)

        val okBtn = findNodeByViewIdInAllWindows("android:id/button1") ?: findNodeByTextInAllWindows("OK")
        if (okBtn != null) performClickUpwards(okBtn)
        handler.postDelayed({ openStartTimeField() }, 1500)
    }

    private fun openStartTimeField() {
        val rootNode = rootInActiveWindow ?: return
        val target = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/llTrainingTime")?.firstOrNull()
            ?: rootNode.findAccessibilityNodeInfosByText("Время")?.firstOrNull()
        if (target != null && performClickUpwards(target)) {
            handler.postDelayed({ switchTimeToKeyboard(1) }, 1500)
        } else {
            openDurationField()
        }
    }

    private fun switchTimeToKeyboard(attempt: Int) {
        val toggleBtn = findNodeByViewIdInAllWindows("android:id/toggle_mode")
        if (toggleBtn != null) {
            performClickUpwards(toggleBtn)
            handler.postDelayed({ fillStartTimeInputs() }, 1000)
        } else if (attempt <= 4) {
            handler.postDelayed({ switchTimeToKeyboard(attempt + 1) }, 800)
        } else {
            fillStartTimeInputs()
        }
    }

    private fun fillStartTimeInputs() {
        val editTexts = collectNodesByClassInAllWindows("android.widget.EditText")
        if (editTexts.size >= 2) {
            val argsH = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, startHour) }
            editTexts.first().performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, argsH)
            val argsM = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, startMinute) }
            editTexts.getOrNull(1)?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, argsM)
        }
        val okBtn = findNodeByViewIdInAllWindows("android:id/button1") ?: findNodeByTextInAllWindows("OK")
        if (okBtn != null) performClickUpwards(okBtn)
        handler.postDelayed({ openDurationField() }, 1500)
    }

    private fun openDurationField() {
        val rootNode = rootInActiveWindow ?: return
        val target = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/llTrainingDuration")?.firstOrNull()
            ?: rootNode.findAccessibilityNodeInfosByText("Длительность")?.firstOrNull()
        if (target != null && performClickUpwards(target)) {
            handler.postDelayed({ fillDurationPickers() }, 1500)
        } else {
            openDistanceField()
        }
    }

    private fun fillDurationPickers() {
        val pickers = collectNodesByClassInAllWindows("android.widget.NumberPicker")
        if (pickers.size >= 3) {
            val values = listOf(durationHours, durationMinutes, durationSeconds)
            for (i in 0..2) {
                repeat(values[i]) { pickers[i].performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }
            }
        }
        val okBtn = findNodeByViewIdInAllWindows("android:id/button1") ?: findNodeByTextInAllWindows("OK")
        if (okBtn != null) performClickUpwards(okBtn)
        handler.postDelayed({ openDistanceField() }, 1500)
    }

    private fun openDistanceField() {
        val rootNode = rootInActiveWindow ?: return
        val target = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/tvFieldValue")?.firstOrNull()
            ?: rootNode.findAccessibilityNodeInfosByText("Дистанция, км")?.firstOrNull()
        if (target != null && performClickUpwards(target)) {
            handler.postDelayed({ fillDistanceDialog() }, 1200)
        } else {
            clickSaveInitial()
        }
    }

    private fun fillDistanceDialog() {
        val editTexts = collectNodesByClassInAllWindows("android.widget.EditText")
        if (editTexts.isNotEmpty()) {
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutDistance) }
            editTexts.first().performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }
        val okBtn = findNodeByViewIdInAllWindows("android:id/button1") ?: findNodeByTextInAllWindows("OK")
        if (okBtn != null) performClickUpwards(okBtn)
        handler.postDelayed({ clickSaveInitial() }, 1500)
    }

    private fun clickSaveInitial(attempt: Int = 1) {
        val rootNode = rootInActiveWindow ?: return
        val saveBtn = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/save")
        if (!saveBtn.isNullOrEmpty()) {
            performClickUpwards(saveBtn.first())
            handler.postDelayed({ selectDayInSimplaFeedAndFindCard() }, 2500)
        } else if (attempt <= 5) {
            handler.postDelayed({ clickSaveInitial(attempt + 1) }, 1000)
        }
    }

    private fun selectDayInSimplaFeedAndFindCard() {
        val rootNode = rootInActiveWindow
        if (rootNode != null && workoutDate != LocalDate.now()) {
            val dayStr = workoutDate.dayOfMonth.toString()
            val dm = resources.displayMetrics
            val allNodes = mutableListOf<AccessibilityNodeInfo>()
            collectAllNodes(rootNode, allNodes)
            val topCalendarDay = allNodes.firstOrNull { node ->
                val rect = Rect()
                node.getBoundsInScreen(rect)
                node.text?.toString()?.trim() == dayStr && rect.top in 1..(dm.heightPixels * 0.30).toInt()
            }
            if (topCalendarDay != null) {
                LogRepository.add("Переключаем ленту Simpla на $dayStr число...")
                performClickUpwards(topCalendarDay)
                handler.postDelayed({ findExactCardAndOpenMenu(1) }, 1800)
                return
            }
        }
        findExactCardAndOpenMenu(1)
    }

    private fun getFormattedDurationForSimpla(): String {
        val minStr = durationMinutes.toString().padStart(2, '0')
        val secStr = durationSeconds.toString().padStart(2, '0')
        return if (durationHours > 0) "$durationHours:$minStr:$secStr" else "$durationMinutes:$secStr"
    }

    private fun getRoundedDistanceForSimpla(): String {
        return try {
            BigDecimal(workoutDistance).setScale(1, RoundingMode.HALF_UP).toPlainString()
        } catch (e: Exception) {
            workoutDistance
        }
    }

    private fun findExactCardAndOpenMenu(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val exactDuration = getFormattedDurationForSimpla()
        val roundedDist = getRoundedDistanceForSimpla()

        val allMoreBtns = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/btnMore") ?: emptyList()
        for (moreBtn in allMoreBtns) {
            val cardContainer = findCardContainerWithTexts(moreBtn, exactDuration, roundedDist)
            if (cardContainer != null) {
                LogRepository.add("Нашли карточку ($roundedDist км, $exactDuration). Жмем '3 точки'...")
                performClickUpwards(moreBtn)
                handler.postDelayed({ clickEditMenuItem(1) }, 1500)
                return
            }
        }

        if (attempt <= 8) {
            if (attempt > 2) {
                val scrollable = findVerticalFeedScrollableNode(rootNode)
                if (scrollable != null) {
                    scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                } else {
                    val dm = resources.displayMetrics
                    val x = dm.widthPixels * 0.5f
                    swipeVertical(x, dm.heightPixels * 0.80f, x, dm.heightPixels * 0.42f)
                }
            }
            handler.postDelayed({ findExactCardAndOpenMenu(attempt + 1) }, 1200)
        } else {
            LogRepository.add("ОШИБКА: карточка ($roundedDist км, $exactDuration) не найдена.")
        }
    }

    private fun findVerticalFeedScrollableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val cls = node.className?.toString() ?: ""
        val viewId = node.viewIdResourceName ?: ""
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val dm = resources.displayMetrics
        val isHorizontalCalendar = cls.contains("ViewPager", ignoreCase = true) ||
            cls.contains("HorizontalScrollView", ignoreCase = true) ||
            viewId.contains("calendar", ignoreCase = true) ||
            viewId.contains("week", ignoreCase = true) ||
            (rect.height() in 1..(dm.heightPixels * 0.28).toInt() && rect.top < dm.heightPixels * 0.35)

        if (node.isScrollable && !isHorizontalCalendar && rect.height() > dm.heightPixels * 0.30) {
            return node
        }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { child ->
                findVerticalFeedScrollableNode(child)?.let { return it }
            }
        }
        return null
    }

    private fun findCardContainerWithTexts(btnMore: AccessibilityNodeInfo, dur: String, dist: String): AccessibilityNodeInfo? {
        var parent: AccessibilityNodeInfo? = btnMore.parent
        var depth = 0
        while (parent != null && depth < 6) {
            val texts = mutableListOf<String>()
            collectAllTexts(parent, texts)
            val joined = texts.joinToString(" ")
            if (joined.contains(dur) && joined.contains(dist)) return parent
            parent = parent.parent
            depth++
        }
        return null
    }

    private fun collectAllTexts(node: AccessibilityNodeInfo, out: MutableList<String>) {
        node.text?.toString()?.let { out.add(it) }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collectAllTexts(it, out) }
        }
    }

    private fun collectAllNodes(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        out.add(node)
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collectAllNodes(it, out) }
        }
    }

    private fun clickEditMenuItem(attempt: Int) {
        val editBtn = findNodeByTextInAllWindows("Редактировать")
        if (editBtn != null && performClickUpwards(editBtn)) {
            handler.postDelayed({ clickAddPhotoButton(1) }, 2000)
        } else if (attempt <= 8) {
            handler.postDelayed({ clickEditMenuItem(attempt + 1) }, 800)
        }
    }

    private fun clickAddPhotoButton(attempt: Int) {
        val addPhotoBtn = findNodeByTextInAllWindows("Добавить фото")
            ?: findNodeByViewIdInAllWindows("com.simplerun.app:id/cvTrainingImage")
        if (addPhotoBtn != null && performClickUpwards(addPhotoBtn)) {
            handler.postDelayed({ clickGallerySource(1) }, 1500)
        } else if (attempt <= 6) {
            handler.postDelayed({ clickAddPhotoButton(attempt + 1) }, 800)
        }
    }

    private fun clickGallerySource(attempt: Int) {
        val galleryBtn = findNodeByTextInAllWindows("Галерея")
        if (galleryBtn != null && performClickUpwards(galleryBtn)) {
            handler.postDelayed({ selectFirstGalleryImage(1) }, 2500)
        } else if (attempt <= 6) {
            handler.postDelayed({ clickGallerySource(attempt + 1) }, 800)
        }
    }

    private fun selectFirstGalleryImage(attempt: Int) {
        val firstPhoto = findFirstClickableMediaItemInAllWindows()
        if (firstPhoto != null && performClickUpwards(firstPhoto)) {
            LogRepository.add("Выбрали первую картинку в фотовыборщике")
            handler.postDelayed({ clickDonePhotoButton(1) }, 2000)
            return
        }
        if (attempt <= 5) {
            handler.postDelayed({ selectFirstGalleryImage(attempt + 1) }, 1000)
        } else {
            val dm = resources.displayMetrics
            val tapX = dm.widthPixels * 0.165f
            val tapY = dm.heightPixels * 0.44f
            LogRepository.add("Тап по первой плитке галереи (${tapX.toInt()}, ${tapY.toInt()})")
            tapAt(tapX, tapY)
            handler.postDelayed({ clickDonePhotoButton(1) }, 2000)
        }
    }

    private fun clickDonePhotoButton(attempt: Int) {
        val doneBtn = findNodeByTextInAllWindows("ГОТОВО") ?: findNodeByTextInAllWindows("Готово")
        if (doneBtn != null && performClickUpwards(doneBtn)) {
            handler.postDelayed({ clickFinalSave(1) }, 2000)
        } else if (attempt <= 6) {
            handler.postDelayed({ clickDonePhotoButton(attempt + 1) }, 800)
        } else {
            clickFinalSave(1)
        }
    }

    private fun clickFinalSave(attempt: Int) {
        val saveBtn = findNodeByViewIdInAllWindows("com.simplerun.app:id/save")
            ?: findNodeByTextInAllWindows("СОХРАНИТЬ")
        if (saveBtn != null && performClickUpwards(saveBtn)) {
            if (currentSignature.isNotEmpty()) {
                SyncedWorkoutsStore.markSynced(this, currentSignature)
                LogRepository.add("Сохранили в базу перенесенных: $currentSignature")
            }
            LogRepository.add("Тренировка перенесена! Проверяем следующую за период...")
            handler.postDelayed({ startAutomation() }, 3000)
        } else if (attempt <= 6) {
            handler.postDelayed({ clickFinalSave(attempt + 1) }, 800)
        }
    }

    private fun getAllRoots(): List<AccessibilityNodeInfo> {
        val list = mutableListOf<AccessibilityNodeInfo>()
        try { windows?.forEach { w -> w.root?.let { list.add(it) } } } catch (_: Exception) { }
        rootInActiveWindow?.let { if (!list.contains(it)) list.add(it) }
        return list
    }

    private fun findNodeByTextInAllWindows(query: String): AccessibilityNodeInfo? {
        for (root in getAllRoots()) {
            root.findAccessibilityNodeInfosByText(query)?.firstOrNull()?.let { return it }
            findNodeByTextOrDescContains(root, query)?.let { return it }
        }
        return null
    }

    private fun findNodeByViewIdInAllWindows(viewId: String): AccessibilityNodeInfo? {
        for (root in getAllRoots()) {
            root.findAccessibilityNodeInfosByViewId(viewId)?.firstOrNull()?.let { return it }
        }
        return null
    }

    private fun collectNodesByClassInAllWindows(className: String): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        for (root in getAllRoots()) collectNodesByClass(root, className, out)
        return out
    }

    private fun findFirstClickableMediaItemInAllWindows(): AccessibilityNodeInfo? {
        val dm = resources.displayMetrics
        val minTile = (dm.widthPixels * 0.22).toInt()
        val maxTile = (dm.widthPixels * 0.42).toInt()
        val candidates = mutableListOf<AccessibilityNodeInfo>()

        fun scan(node: AccessibilityNodeInfo) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val cls = node.className?.toString() ?: ""
            val desc = node.contentDescription?.toString() ?: ""
            val isTileSize = rect.width() in minTile..maxTile && rect.height() in minTile..maxTile
            val inPickerGrid = rect.top > dm.heightPixels * 0.34 && rect.bottom < dm.heightPixels * 0.85

            if (isTileSize && inPickerGrid &&
                (node.isClickable || cls.contains("ImageView") || desc.contains("Фото", ignoreCase = true) || desc.contains("Photo", ignoreCase = true))
            ) {
                candidates.add(node)
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { scan(it) }
        }
        for (root in getAllRoots()) scan(root)
        return candidates.minByOrNull { n -> val r = Rect(); n.getBoundsInScreen(r); r.top * 10000 + r.left }
    }

    private fun findScrollableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { findScrollableNode(it)?.let { res -> return res } }
        }
        return null
    }

    private fun findNodeByTextOrDescContains(node: AccessibilityNodeInfo, query: String): AccessibilityNodeInfo? {
        val text = node.text?.toString() ?: ""
        val desc = node.contentDescription?.toString() ?: ""
        if (text.contains(query, ignoreCase = true) || desc.contains(query, ignoreCase = true)) return node
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { findNodeByTextOrDescContains(it, query)?.let { res -> return res } }
        }
        return null
    }

    private fun collectNodesByClass(node: AccessibilityNodeInfo, className: String, out: MutableList<AccessibilityNodeInfo>) {
        if (node.className?.toString() == className) out.add(node)
        for (i in 0 until node.childCount) node.getChild(i)?.let { collectNodesByClass(it, className, out) }
    }

    private fun performClickUpwards(node: AccessibilityNodeInfo): Boolean {
        var clickableNode: AccessibilityNodeInfo? = node
        while (clickableNode != null) {
            if (clickableNode.isClickable) return clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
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

    private fun swipeVertical(startX: Float, startY: Float, endX: Float, endY: Float) {
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 350))
            .build()
        dispatchGesture(gesture, null, null)
    }
}
