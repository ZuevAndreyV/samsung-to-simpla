package com.example.workoutsync

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class WorkoutSyncAccessibilityService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private var isRunning = false

    data class WorkoutData(
        val id: String,
        val type: String,
        val distanceKm: Double,
        val dateText: String,
        val dayOfMonth: Int,
        val monthIndex: Int,
        val year: Int,
        val startTime: String,
        val hours: Int,
        val minutes: Int,
        val seconds: Int
    )

    data class ParsedDate(
        val day: Int,
        val monthIndex: Int,
        val year: Int,
        val label: String
    )

    private var currentWorkout: WorkoutData? = null
    private var scanDaysPeriod: Int = 2

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        LogRepository.add("✅ Служба WorkoutSync подключена")
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        isRunning = false
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (LogRepository.inspectorMode && event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            val src = event.source ?: return
            val rect = Rect()
            src.getBoundsInScreen(rect)
            LogRepository.add(
                "=== ЭЛЕМЕНТ ===\n" +
                    "pkg=${event.packageName}\n" +
                    "id=${src.viewIdResourceName}\n" +
                    "cls=${src.className}\n" +
                    "text=${src.text}\n" +
                    "desc=${src.contentDescription}\n" +
                    "bounds=$rect"
            )
        }
    }

    override fun onInterrupt() {
        isRunning = false
        LogRepository.add("⚠️ Служба прервана системой")
    }

    fun startAutomation() {
        val prefs = getSharedPreferences("workout_sync_prefs", Context.MODE_PRIVATE)
        val days = prefs.getInt("sync_days_period", 2)
        startSync(days)
    }

    fun startSync(daysPeriod: Int) {
        if (isRunning) {
            LogRepository.add("⏳ Синхронизация уже выполняется...")
            return
        }
        scanDaysPeriod = daysPeriod.coerceIn(1, 365)
        isRunning = true
        LogRepository.add("🚀 Старт переноса за последние $scanDaysPeriod дн.")
        runNextCycle()
    }
    fun stopSync() {
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        LogRepository.add("🛑 Перенос остановлен пользователем")
        returnToWorkoutSync()
    }

    private fun returnToWorkoutSync() {
        LogRepository.add("🏠 Возвращаюсь в WorkoutSync...")
        launchAppClean(packageName)
    }

    private fun runNextCycle() {
        if (!isRunning) return
        currentWorkout = null
        LogRepository.add("🔄 Новый цикл: открываю Samsung Health...")
        launchAppClean("com.sec.android.app.shealth")
        waitForScreenReady(
            stepName = "Главный экран Samsung Health",
            maxAttempts = 12,
            delayMs = 700L,
            predicate = { root ->
                val pkg = root.packageName?.toString() ?: ""
                pkg == "com.sec.android.app.shealth" &&
                    (findNodeByDesc(root, "Активность") != null ||
                        findNodeByText(root, "Samsung Health", exact = false) != null ||
                        findNodeByText(root, "Тренировки", exact = false) != null)
            },
            onReady = { openSamsungActivityTab(0) },
            onTimeout = {
                LogRepository.add("⚠️ Samsung Health не ответил вовремя, пробую перейти во вкладку Активность...")
                openSamsungActivityTab(0)
            }
        )
    }

    private fun launchAppClean(packageName: String) {
        try {
            val intent = packageManager.getLaunchIntentForPackage(packageName)
            if (intent == null) {
                LogRepository.add("❌ Приложение не найдено: $packageName")
                isRunning = false
                return
            }
            intent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            )
            try {
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    packageName.hashCode(),
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                pendingIntent.send()
            } catch (_: Exception) {
                startActivity(intent)
            }
        } catch (e: Exception) {
            LogRepository.add("❌ Ошибка запуска $packageName: ${e.message}")
            isRunning = false
        }
    }

    private fun getAllWindowRoots(): List<AccessibilityNodeInfo> {
        val list = mutableListOf<AccessibilityNodeInfo>()
        try {
            windows?.mapNotNull { it.root }?.let { list.addAll(it) }
        } catch (_: Exception) {
        }
        rootInActiveWindow?.let { active ->
            if (list.none { it == active }) list.add(active)
        }
        return list
    }

    private fun waitForScreenReady(
        stepName: String,
        maxAttempts: Int = 10,
        delayMs: Long = 700L,
        predicate: (AccessibilityNodeInfo) -> Boolean,
        onReady: (AccessibilityNodeInfo) -> Unit,
        onTimeout: () -> Unit
    ) {
        fun check(attempt: Int) {
            if (!isRunning) return
            val roots = getAllWindowRoots()
            val matchedRoot = roots.firstOrNull { predicate(it) }
            if (matchedRoot != null) {
                onReady(matchedRoot)
                return
            }
            if (attempt < maxAttempts) {
                handler.postDelayed({ check(attempt + 1) }, delayMs)
            } else {
                LogRepository.add("⚠️ Таймаут ожидания экрана: $stepName")
                onTimeout()
            }
        }
        check(0)
    }
    // ==================== ЭТАП 1: SAMSUNG HEALTH ====================
    private fun openSamsungActivityTab(attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ openSamsungActivityTab(attempt) })
        val dm = resources.displayMetrics
        val topMinY = (dm.heightPixels * 0.11f).toInt()
        val topMaxY = (dm.heightPixels * 0.26f).toInt()
        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, allNodes)
        val activityKeywords = listOf("Активность", "Тренировки", "Activity", "Exercise")
        val topActivityNode = allNodes.firstOrNull { node ->
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val isInTopBar = rect.top >= topMinY && rect.bottom <= topMaxY && rect.width() > 20 && rect.height() > 20
            if (!isInTopBar) return@firstOrNull false
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            activityKeywords.any { kw ->
                text.equals(kw, ignoreCase = true) || desc.contains(kw, ignoreCase = true)
            }
        }
        if (topActivityNode != null) {
            clickNodeOrParent(topActivityNode)
            LogRepository.add("📂 Открыта верхняя вкладка «Активность»")
            waitForScreenReady(
                stepName = "Раздел Активность",
                maxAttempts = 8,
                delayMs = 700L,
                predicate = { r ->
                    findNodeByText(r, "Тренировки на этой неделе", exact = false) != null ||
                        findNodeByText(r, "Тренировки", exact = false) != null
                },
                onReady = { openWorkoutsCard() },
                onTimeout = { openWorkoutsCard() }
            )
            return
        }
        val topBarIcons = allNodes.filter { node ->
            if (!node.isClickable) return@filter false
            val rect = Rect()
            node.getBoundsInScreen(rect)
            rect.top >= topMinY &&
                rect.bottom <= topMaxY &&
                rect.width() in 50..260 &&
                rect.height() in 50..260
        }.sortedBy { node ->
            val rect = Rect()
            node.getBoundsInScreen(rect)
            rect.left
        }
        if (topBarIcons.size >= 3) {
            val secondIcon = topBarIcons[1]
            val rect = Rect()
            secondIcon.getBoundsInScreen(rect)
            clickNodeOrParent(secondIcon)
            LogRepository.add("📂 Открыта 2-я иконка верхней панели (Активность, x=${rect.centerX()}, y=${rect.centerY()})")
            handler.postDelayed({ openWorkoutsCard() }, 1400)
            return
        }
        if (attempt < 5) {
            handler.postDelayed({ openSamsungActivityTab(attempt + 1) }, 800)
        } else {
            LogRepository.add("⚠️ Верхняя панель категорий не найдена, ищу карточку тренировок напрямую")
            openWorkoutsCard()
        }
    }

    private fun openWorkoutsCard() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ openWorkoutsCard() })
        val card = findNodeByText(root, "Тренировки на этой неделе", exact = false)
            ?: findNodeByText(root, "Тренировки", exact = false)
        if (card != null) {
            clickNodeOrParent(card)
            LogRepository.add("📋 Открыт список тренировок")
            waitForScreenReady(
                stepName = "Список тренировок",
                maxAttempts = 8,
                delayMs = 700L,
                predicate = { r ->
                    findNodeByText(r, "Недели", exact = true) != null ||
                        findAllNodesById(r, "com.sec.android.app.shealth:id/workout_total_view").isNotEmpty()
                },
                onReady = { switchToWeeksTabAndScan(0) },
                onTimeout = { switchToWeeksTabAndScan(0) }
            )
        } else {
            swipeVertical(0.5f, 0.75f, 0.35f)
            retry({ openWorkoutsCard() })
        }
    }
    private fun switchToWeeksTabAndScan(scrollAttempts: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ switchToWeeksTabAndScan(scrollAttempts) })
        val weeksTab = findNodeByText(root, "Недели", exact = true)
        if (weeksTab != null && !weeksTab.isSelected) {
            clickNodeOrParent(weeksTab)
            LogRepository.add("📅 Переключено на вкладку «Недели»")
            handler.postDelayed({ switchToWeeksTabAndScan(0) }, 1400)
            return
        }
        val items = findAllNodesById(root, "com.sec.android.app.shealth:id/workout_total_view")
        var foundUnSynced: Pair<AccessibilityNodeInfo, WorkoutData>? = null
        var reachedOlderThanPeriod = false
        for (item in items) {
            val desc = item.contentDescription?.toString() ?: continue
            val parsed = parseSamsungWorkoutDescription(desc) ?: continue
            if (!isWithinPeriod(parsed, scanDaysPeriod)) {
                reachedOlderThanPeriod = true
                continue
            }
            if (!SyncedWorkoutsStore.isSynced(this, parsed.id)) {
                foundUnSynced = Pair(item, parsed)
                break
            }
        }
        if (foundUnSynced != null) {
            val (node, workout) = foundUnSynced
            currentWorkout = workout
            LogRepository.add(
                "🏃 Найдена новая тренировка: ${workout.type}, ${workout.distanceKm} км, " +
                    "${workout.dateText} ${workout.startTime}, длит. ${formatDuration(workout.hours, workout.minutes, workout.seconds)}"
            )
            clickNodeOrParent(node)
            waitForScreenReady(
                stepName = "Детали тренировки Samsung Health",
                maxAttempts = 12,
                delayMs = 750L,
                predicate = { r ->
                    findNodeById(r, "com.sec.android.app.shealth:id/exercise_workout_result_share_button") != null ||
                        findNodeByDesc(r, "Поделиться") != null
                },
                onReady = {
                    handler.postDelayed({ clickSamsungShareButton(0) }, 900)
                },
                onTimeout = { clickSamsungShareButton(0) }
            )
            return
        }
        if (reachedOlderThanPeriod || scrollAttempts >= 8) {
            LogRepository.add("✅ Все тренировки за последние $scanDaysPeriod дн. уже перенесены!")
            isRunning = false
            returnToWorkoutSync()
            return
        }
        LogRepository.add("🔽 Листаю список тренировок вниз (попытка ${scrollAttempts + 1})...")
        swipeVertical(0.5f, 0.78f, 0.28f)
        handler.postDelayed({ switchToWeeksTabAndScan(scrollAttempts + 1) }, 1400)
    }

    private fun clickSamsungShareButton(attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ clickSamsungShareButton(attempt) })
        val shareBtn = findNodeById(root, "com.sec.android.app.shealth:id/exercise_workout_result_share_button")
            ?: findNodeByDesc(root, "Поделиться")
        if (shareBtn != null) {
            clickNodeOrParent(shareBtn)
            LogRepository.add("📤 Нажата кнопка «Поделиться», жду открытия экрана экспорта...")
            handler.postDelayed({ waitForExportScreenAndSelectMapTab(0) }, 500L)
        } else if (attempt < 6) {
            handler.postDelayed({ clickSamsungShareButton(attempt + 1) }, 600)
        } else {
            LogRepository.add("❌ Не найдена кнопка «Поделиться»")
            isRunning = false
        }
    }

    // ==================== ЭТАП 1.2: ЭКСПОРТ КАРТЫ SAMSUNG HEALTH ====================
    private fun waitForExportScreenAndSelectMapTab(attempt: Int) {
        if (!isRunning) return
        val dm = resources.displayMetrics
        val roots = getAllWindowRoots()

        var tabBarNode: AccessibilityNodeInfo? = null
        for (r in roots) {
            if (r.packageName?.toString() != "com.sec.android.app.shealth") continue
            tabBarNode = findNodeById(r, "com.sec.android.app.shealth:id/extended_share_tab")
            if (tabBarNode != null) break
        }

        if (tabBarNode != null) {
            val rect = Rect()
            tabBarNode.getBoundsInScreen(rect)
            if (rect.top in (dm.heightPixels * 0.50).toInt()..(dm.heightPixels * 0.65).toInt()) {
                LogRepository.add("🗺️ Экран экспорта открыт, жду завершения анимации...")
                handler.postDelayed({
                    tabBarNode.refresh()
                    // Собираем даже скрытые дочерние узлы внутри extended_share_tab через прямой обход getChild()
                    val tabChildren = mutableListOf<AccessibilityNodeInfo>()
                    collectAllNodes(tabBarNode, tabChildren)
                    val rightTab = tabChildren.filter { n ->
                        val r = Rect()
                        n.getBoundsInScreen(r)
                        r.width() in 120..(dm.widthPixels / 2) &&
                            r.height() in 60..220 &&
                            r.centerX() > dm.widthPixels * 0.5
                    }.maxByOrNull { n ->
                        val r = Rect()
                        n.getBoundsInScreen(r)
                        r.centerX()
                    }

                    if (rightTab != null) {
                        val r = Rect()
                        rightTab.getBoundsInScreen(r)
                        val clicked = clickNodeOrParent(rightTab)
                        LogRepository.add("🗺️ Нажимаю «Карта/график» (click=$clicked, x=${r.centerX()}, y=${r.centerY()})")
                        if (!clicked) tapAt(r.centerX().toFloat(), r.centerY().toFloat(), 150L)
                    } else {
                        val tapX = dm.widthPixels * 0.75f
                        val tapY = rect.centerY().toFloat()
                        LogRepository.add("🗺️ Тап по «Карта/график» (x=${tapX.toInt()}, y=${tapY.toInt()})")
                        tapAt(tapX, tapY, 150L)
                    }
                    handler.postDelayed({ waitForMapPreviewLoaded(0) }, 1400L)
                }, 1300L)
                return
            }
        }

        if (attempt < 25) {
            handler.postDelayed({ waitForExportScreenAndSelectMapTab(attempt + 1) }, 350L)
        } else {
            LogRepository.add("❌ Экран экспорта изображения так и не загрузился")
            isRunning = false
        }
    }

    private fun waitForMapPreviewLoaded(attempt: Int) {
        if (!isRunning) return
        if (attempt < 1) {
            handler.postDelayed({ waitForMapPreviewLoaded(attempt + 1) }, 1200L)
            return
        }
        LogRepository.add("✅ Карта прогружена, сохраняю...")
        saveSamsungShareImage()
    }

    private fun saveSamsungShareImage() {
        if (!isRunning) return
        val dm = resources.displayMetrics
        var barNode: AccessibilityNodeInfo? = null

        for (r in getAllWindowRoots()) {
            if (r.packageName?.toString() != "com.sec.android.app.shealth") continue
            barNode = findNodeById(r, "com.sec.android.app.shealth:id/extended_share_edit_app_bar")
            if (barNode != null) break
        }

        if (barNode != null) {
            val barChildren = mutableListOf<AccessibilityNodeInfo>()
            collectAllNodes(barNode, barChildren)
            // Кнопка «Сохранить» находится в центре/левой части панели (x ~ 491)
            val saveBtn = barChildren.firstOrNull { n ->
                val r = Rect()
                n.getBoundsInScreen(r)
                n != barNode && r.width() in 80..450 && r.height() in 60..200 && r.centerX() < dm.widthPixels * 0.65
            }
            if (saveBtn != null) {
                val r = Rect()
                saveBtn.getBoundsInScreen(r)
                val clicked = saveBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                LogRepository.add("💾 Нажимаю «Сохранить» (ACTION_CLICK=$clicked, x=${r.centerX()}, y=${r.centerY()})")
                if (!clicked) tapAt(r.centerX().toFloat(), r.centerY().toFloat(), 150L)
                handler.postDelayed({ startSimplaEntry() }, 3500L)
                return
            }
        }

        val saveX = dm.widthPixels * 0.455f
        val saveY = 2104f
        LogRepository.add("💾 Тап «Сохранить» (x=${saveX.toInt()}, y=${saveY.toInt()})")
        tapAt(saveX, saveY, 150L)
        handler.postDelayed({ startSimplaEntry() }, 3500L)
    }

    // ==================== ЭТАП 2: SIMPLA (СОЗДАНИЕ ЗАПИСИ) ====================
    private fun startSimplaEntry() {
        if (!isRunning) return
        LogRepository.add("📲 Запускаю Simpla...")
        launchAppClean("com.simplerun.app")
        handler.postDelayed({
            resetSimplaToMainScreen(1)
        }, 2500L)
    }

    private fun resetSimplaToMainScreen(attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: run {
            if (attempt < 5) {
                handler.postDelayed({ resetSimplaToMainScreen(attempt + 1) }, 1000)
            } else {
                LogRepository.add("❌ Simpla не загрузилась")
                isRunning = false
            }
            return
        }
        val pkg = root.packageName?.toString() ?: ""
        if (pkg != "com.simplerun.app") {
            if (attempt < 5) handler.postDelayed({ resetSimplaToMainScreen(attempt + 1) }, 1000)
            return
        }
        val isMainScreen = findNodeById(root, "com.simplerun.app:id/addEvent") != null ||
            findNodeById(root, "com.simplerun.app:id/main_my_day_events") != null ||
            findNodeByText(root, "Мой день", exact = true) != null
        if (isMainScreen) {
            LogRepository.add("✅ Мы на главном экране Simpla (попытка $attempt)")
            openSimplaMyDay(0)
        } else {
            LogRepository.add("🔙 Сброс на главный экран Simpla (нажимаю Назад, попытка $attempt/5)")
            performGlobalAction(GLOBAL_ACTION_BACK)
            handler.postDelayed({ resetSimplaToMainScreen(attempt + 1) }, 1200)
        }
    }

    private fun openSimplaMyDay(attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ openSimplaMyDay(attempt) })
        val myDay = findNodeById(root, "com.simplerun.app:id/main_my_day_events")
            ?: findNodeByText(root, "Мой день", exact = true)
        if (myDay != null) {
            clickNodeOrParent(myDay)
            LogRepository.add("📅 Открыта вкладка «Мой день»")
            handler.postDelayed({ clickSimplaAddPlus(0) }, 1200)
        } else if (attempt < 8) {
            handler.postDelayed({ openSimplaMyDay(attempt + 1) }, 800)
        } else {
            clickSimplaAddPlus(0)
        }
    }

    private fun clickSimplaAddPlus(attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ clickSimplaAddPlus(attempt) })
        val plusBtn = findNodeById(root, "com.simplerun.app:id/addEvent")
        if (plusBtn != null) {
            clickNodeOrParent(plusBtn)
            LogRepository.add("➕ Нажата кнопка +")
            handler.postDelayed({ clickSimplaAddCompleted(0) }, 1200)
        } else if (attempt < 12) {
            handler.postDelayed({ clickSimplaAddPlus(attempt + 1) }, 800)
        } else {
            LogRepository.add("❌ Не найдена кнопка + в Simpla")
            isRunning = false
        }
    }

    private fun clickSimplaAddCompleted(attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ clickSimplaAddCompleted(attempt) })
        val completedBtn = findNodeById(root, "com.simplerun.app:id/chAddCompleted")
            ?: findNodeByText(root, "Добавить выполненную", exact = false)
        if (completedBtn != null) {
            clickNodeOrParent(completedBtn)
            LogRepository.add("✍️ Выбрано «Добавить выполненную»")
            waitForScreenReady(
                stepName = "Форма создания тренировки Simpla",
                maxAttempts = 10,
                delayMs = 700L,
                predicate = { r ->
                    findNodeById(r, "com.simplerun.app:id/llTrainingDuration") != null ||
                        findNodeByText(r, "Длительность", exact = false) != null
                },
                onReady = { checkAndSetSimplaDate() },
                onTimeout = { checkAndSetSimplaDate() }
            )
        } else if (attempt < 6) {
            handler.postDelayed({ clickSimplaAddCompleted(attempt + 1) }, 800)
        } else {
            LogRepository.add("❌ Не найдена кнопка «Добавить выполненную»")
            isRunning = false
        }
    }
    private fun checkAndSetSimplaDate() {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val today = Calendar.getInstance()
        val isToday = (workout.dayOfMonth == today.get(Calendar.DAY_OF_MONTH) &&
            workout.monthIndex == today.get(Calendar.MONTH) &&
            workout.year == today.get(Calendar.YEAR))
        if (isToday) {
            LogRepository.add("📆 Тренировка за сегодня — дату менять не нужно")
            openSimplaTimePicker()
            return
        }
        val root = rootInActiveWindow ?: return retry({ checkAndSetSimplaDate() })
        val dateRow = findNodeById(root, "com.simplerun.app:id/llTrainingDate")
            ?: findNodeByText(root, "Дата", exact = true)
        if (dateRow != null) {
            clickNodeOrParent(dateRow)
            LogRepository.add("📆 Открываю календарь для выбора числа ${workout.dayOfMonth}")
            handler.postDelayed({ selectDayInSimplaCalendar(0) }, 1200)
        } else {
            openSimplaTimePicker()
        }
    }

    private fun selectDayInSimplaCalendar(monthBackAttempts: Int) {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val root = rootInActiveWindow ?: return retry({ selectDayInSimplaCalendar(monthBackAttempts) })
        val today = Calendar.getInstance()
        val targetCal = Calendar.getInstance().apply {
            set(workout.year, workout.monthIndex, workout.dayOfMonth)
        }
        val monthDiff = (today.get(Calendar.YEAR) - targetCal.get(Calendar.YEAR)) * 12 +
            (today.get(Calendar.MONTH) - targetCal.get(Calendar.MONTH))
        if (monthDiff > monthBackAttempts && monthBackAttempts < 3) {
            val prevBtn = findNodeById(root, "android:id/prev")
            if (prevBtn != null) {
                clickNodeOrParent(prevBtn)
                LogRepository.add("◀️ Листаю месяц назад в календаре")
                handler.postDelayed({ selectDayInSimplaCalendar(monthBackAttempts + 1) }, 900)
                return
            }
        }
        val dayNode = findNodeByText(root, workout.dayOfMonth.toString(), exact = true)
        if (dayNode != null) {
            clickNodeOrParent(dayNode)
            handler.postDelayed({
                val okBtn = rootInActiveWindow?.let { findNodeByText(it, "OK", exact = true) ?: findNodeByText(it, "ОК", exact = true) }
                if (okBtn != null) clickNodeOrParent(okBtn)
                LogRepository.add("✅ Выбрана дата: ${workout.dayOfMonth}")
                handler.postDelayed({ openSimplaTimePicker() }, 1000)
            }, 700)
        } else {
            val okBtn = findNodeByText(root, "OK", exact = true) ?: findNodeByText(root, "ОК", exact = true)
            if (okBtn != null) clickNodeOrParent(okBtn)
            handler.postDelayed({ openSimplaTimePicker() }, 1000)
        }
    }

    // ==================== ЭТАП 2.1: ВРЕМЯ СТАРТА (КЛАВИАТУРА) ====================
    private fun openSimplaTimePicker() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ openSimplaTimePicker() })
        val timeRow = findNodeById(root, "com.simplerun.app:id/llTrainingTime")
            ?: findNodeByText(root, "Время", exact = true)
        if (timeRow != null) {
            clickNodeOrParent(timeRow)
            LogRepository.add("⏰ Открыт выбор времени старта")
            handler.postDelayed({ fillSimplaStartTime() }, 1200)
        } else {
            LogRepository.add("❌ Не найдено поле времени старта")
            isRunning = false
        }
    }

    private fun fillSimplaStartTime() {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val root = rootInActiveWindow ?: return retry({ fillSimplaStartTime() })
        val toggleBtn = findNodeById(root, "android:id/toggle_mode")
        if (toggleBtn != null) {
            clickNodeOrParent(toggleBtn)
            handler.postDelayed({ enterStartTimeInInputs(workout.startTime, 1) }, 1500)
        } else {
            enterStartTimeInInputs(workout.startTime, 1)
        }
    }

    private fun enterStartTimeInInputs(startTime: String, attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ enterStartTimeInInputs(startTime, attempt) })
        val parts = startTime.split(":")
        val hh = parts.getOrNull(0) ?: "12"
        val mm = parts.getOrNull(1) ?: "00"
        val edits = findAllNodesByClass(root, "android.widget.EditText")
        if (edits.size < 2) {
            LogRepository.add("⚠️ Поля ввода времени не найдены (${edits.size}), пропускаю ввод")
            val okBtn = findNodeByText(root, "OK", exact = true) ?: findNodeByText(root, "ОК", exact = true)
            if (okBtn != null) clickNodeOrParent(okBtn)
            handler.postDelayed({ openSimplaDurationPicker() }, 1000)
            return
        }
        val hourEdit = edits[0]
        val minuteEdit = edits[1]
        hourEdit.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        hourEdit.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        handler.postDelayed({
            val okH = setTextOnNode(hourEdit, hh)
            LogRepository.add("⌨️ Ввод часов: $hh (${if (okH) "OK" else "ошибка"})")
            handler.postDelayed({
                minuteEdit.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                minuteEdit.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                handler.postDelayed({
                    val okM = setTextOnNode(minuteEdit, mm)
                    LogRepository.add("⌨️ Ввод минут: $mm (${if (okM) "OK" else "ошибка"})")
                    handler.postDelayed({
                        hourEdit.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        handler.postDelayed({
                            val curH = hourEdit.text?.toString() ?: "?"
                            val curM = minuteEdit.text?.toString() ?: "?"
                            LogRepository.add("🔎 В полях времени: $curH:$curM (цель $hh:$mm)")
                            val freshRoot = rootInActiveWindow
                            val okBtn = freshRoot?.let {
                                findNodeByText(it, "OK", exact = true) ?: findNodeByText(it, "ОК", exact = true)
                            }
                            if (okBtn != null) {
                                clickNodeOrParent(okBtn)
                                LogRepository.add("✅ Нажали OK в TimePicker")
                            } else {
                                performGlobalAction(GLOBAL_ACTION_BACK)
                            }
                            handler.postDelayed({ verifyTimeApplied(hh, mm, attempt) }, 1500)
                        }, 500)
                    }, 400)
                }, 400)
            }, 400)
        }, 400)
    }

    private fun verifyTimeApplied(expectedHh: String, expectedMm: String, attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow
        if (root == null) {
            handler.postDelayed({ openSimplaDurationPicker() }, 500)
            return
        }
        val stillOpen = findAllNodesByClass(root, "android.widget.EditText").any {
            val id = it.viewIdResourceName ?: ""
            id.contains("input_hour") || id.contains("input_minute")
        }
        if (stillOpen && attempt < 3) {
            LogRepository.add("🔄 TimePicker не закрылся, повтор...")
            enterStartTimeInInputs("$expectedHh:$expectedMm", attempt + 1)
            return
        }
        handler.postDelayed({ openSimplaDurationPicker() }, 700)
    }

    private fun setTextOnNode(node: AccessibilityNodeInfo, text: String): Boolean {
        try {
            val clearArgs = Bundle()
            clearArgs.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs)
            val args = Bundle()
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
        } catch (_: Exception) {}
        try {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle()
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
        } catch (_: Exception) {}
        return false
    }

    // ==================== ЭТАП 2.2: ДЛИТЕЛЬНОСТЬ (БАРАБАНЫ) ====================
    private fun openSimplaDurationPicker() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ openSimplaDurationPicker() })
        val durRow = findNodeById(root, "com.simplerun.app:id/llTrainingDuration")
            ?: findNodeByText(root, "Длительность", exact = false)
        if (durRow != null) {
            clickNodeOrParent(durRow)
            LogRepository.add("⏱️ Открыт выбор длительности (барабаны)")
            handler.postDelayed({ enterDurationDirectly() }, 1200)
        } else {
            LogRepository.add("❌ Не найдено поле длительности")
            isRunning = false
        }
    }

    private fun enterDurationDirectly() {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val root = rootInActiveWindow ?: return retry({ enterDurationDirectly() })
        val pickers = findAllNodesByClass(root, "android.widget.NumberPicker")
            .sortedBy { node ->
                val r = Rect()
                node.getBoundsInScreen(r)
                r.left
            }
        if (pickers.size >= 3) {
            LogRepository.add("⌨️ Ввожу длительность: ${workout.hours}ч ${workout.minutes}м ${workout.seconds}с")
            setSingleDurationField(pickers[0], workout.hours, "Часы") {
                setSingleDurationField(pickers[1], workout.minutes, "Минуты") {
                    setSingleDurationField(pickers[2], workout.seconds, "Секунды") {
                        handler.postDelayed({
                            val okBtn = rootInActiveWindow?.let {
                                findNodeByText(it, "OK", exact = true) ?: findNodeByText(it, "ОК", exact = true)
                            }
                            if (okBtn != null) clickNodeOrParent(okBtn)
                            LogRepository.add("✅ Длительность сохранена")
                            handler.postDelayed({ openSimplaDistanceInput() }, 1000)
                        }, 600)
                    }
                }
            }
        } else if (pickers.size == 2) {
            LogRepository.add("⌨️ Ввожу длительность (2 барабана): ${workout.hours}ч ${workout.minutes}м")
            setSingleDurationField(pickers[0], workout.hours, "Часы") {
                setSingleDurationField(pickers[1], workout.minutes, "Минуты") {
                    handler.postDelayed({
                        val okBtn = rootInActiveWindow?.let {
                            findNodeByText(it, "OK", exact = true) ?: findNodeByText(it, "ОК", exact = true)
                        }
                        if (okBtn != null) clickNodeOrParent(okBtn)
                        handler.postDelayed({ openSimplaDistanceInput() }, 1000)
                    }, 600)
                }
            }
        } else {
            LogRepository.add("❌ Поля длительности (барабаны) не найдены (${pickers.size})")
            isRunning = false
        }
    }

    private fun setSingleDurationField(
        picker: AccessibilityNodeInfo,
        targetValue: Int,
        label: String,
        onComplete: () -> Unit
    ) {
        if (!isRunning) return
        LogRepository.add("🔄 Выставляю $label через прокрутку барабана (цель: $targetValue)")
        stepPickerFallback(picker, targetValue, label, 0, onComplete)
    }

        private fun stepPickerFallback(
        picker: AccessibilityNodeInfo,
        targetValue: Int,
        label: String,
        attempts: Int,
        onComplete: () -> Unit
    ) {
        if (!isRunning) return
        picker.refresh()
        val pickerRect = Rect()
        picker.getBoundsInScreen(pickerRect)
        val pickerCenterY = pickerRect.centerY()
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(picker, nodes)
        var current: Int? = null
        var bestDistY = Int.MAX_VALUE
        for (node in nodes) {
            val num = node.text?.toString()?.trim()?.toIntOrNull() ?: continue
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.isEmpty) continue
            val distY = abs(r.centerY() - pickerCenterY)
            if (distY < bestDistY) {
                bestDistY = distY
                current = num
            }
        }
        if (current == targetValue || attempts >= 50) {
            LogRepository.add("✅ $label выставлены: $current")
            onComplete()
            return
        }

        val forward = current == null || current < targetValue
        val action = if (forward) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }

        // Ускоренная прокрутка: делаем пачку шагов, пока до цели далеко, и по 1 шагу вблизи цели
        val diff = if (current != null) abs(targetValue - current) else 1
        val burstSteps = when {
            diff > 12 -> 6
            diff > 5 -> 3
            else -> 1
        }

        repeat(burstSteps) {
            picker.performAction(action)
        }

        val nextDelay = if (burstSteps > 1) 70L else 110L
        handler.postDelayed({ stepPickerFallback(picker, targetValue, label, attempts + 1, onComplete) }, nextDelay)
    }


        // ==================== ЭТАП 2.3: ДИСТАНЦИЯ В SIMPLA ====================
    private fun openSimplaDistanceInput() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ openSimplaDistanceInput() })

        // Сначала ищем саму строку дистанции (не хватаем верхний EditText названия тренировки!)
        val distRow = findNodeById(root, "com.simplerun.app:id/llTrainingDistance")
            ?: findNodeById(root, "com.simplerun.app:id/llDistance")
            ?: findNodeByText(root, "Дистанция", exact = false)

        if (distRow != null) {
            val clicked = clickNodeOrParent(distRow)
            if (!clicked) {
                val rect = Rect()
                distRow.getBoundsInScreen(rect)
                val dm = resources.displayMetrics
                tapAt(dm.widthPixels * 0.75f, rect.centerY().toFloat())
            }
            LogRepository.add("📏 Нажата строка «Дистанция», жду диалог ввода...")
            handler.postDelayed({ fillSimplaDistance(0) }, 1100)
        } else {
            LogRepository.add("❌ Не найдена строка «Дистанция»")
            isRunning = false
        }
    }

    private fun fillSimplaDistance(attempt: Int) {
        if (!isRunning) return
        val workout = currentWorkout ?: return

        // Ищем EditText во всех окнах (всплывающий диалог «Дистанция, км» открывается в отдельном окне)
        val allEdits = mutableListOf<AccessibilityNodeInfo>()
        for (r in getAllWindowRoots()) {
            allEdits.addAll(findAllNodesByClass(r, "android.widget.EditText"))
        }

        // Берем сфокусированное поле в диалоге или последнее добавленное поле
        val targetEdit = allEdits.firstOrNull { it.isFocused } ?: allEdits.lastOrNull()

        if (targetEdit != null) {
            targetEdit.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            targetEdit.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val distStr = String.format(Locale.US, "%.2f", workout.distanceKm)
            setNodeTextAndCommit(targetEdit, distStr)
            LogRepository.add("⌨️ Введена дистанция: $distStr км")
            handler.postDelayed({
                for (r in getAllWindowRoots()) {
                    val okBtn = findNodeByText(r, "OK", exact = true) ?: findNodeByText(r, "ОК", exact = true)
                    if (okBtn != null) {
                        clickNodeOrParent(okBtn)
                        LogRepository.add("✅ Нажато OK в окне дистанции")
                        break
                    }
                }
                handler.postDelayed({ saveSimplaInitialCard() }, 1000)
            }, 600)
        } else if (attempt < 5) {
            LogRepository.add("⏳ Поле ввода дистанции ещё не появилось (${attempt + 1}/5)...")
            handler.postDelayed({ fillSimplaDistance(attempt + 1) }, 800)
        } else {
            LogRepository.add("❌ Не удалось найти поле ввода дистанции")
            isRunning = false
        }
    }

    private fun saveSimplaInitialCard() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ saveSimplaInitialCard() })
        val saveBtn = findNodeById(root, "com.simplerun.app:id/save")
            ?: findNodeByText(root, "СОХРАНИТЬ", exact = false)
        if (saveBtn != null) {
            clickNodeOrParent(saveBtn)
            LogRepository.add("💾 Карточка тренировки сохранена в ленте")
            waitForScreenReady(
                stepName = "Лента тренировок Simpla",
                maxAttempts = 10,
                delayMs = 750L,
                predicate = { r ->
                    findAllNodesById(r, "com.simplerun.app:id/btnMore").isNotEmpty() ||
                        findNodeById(r, "com.simplerun.app:id/addEvent") != null
                },
                onReady = { selectWorkoutDayInSimplaFeed() },
                onTimeout = { selectWorkoutDayInSimplaFeed() }
            )
        } else {
            LogRepository.add("❌ Не найдена кнопка СОХРАНИТЬ")
            isRunning = false
        }
    }

    // ==================== ЭТАП 3: ПОИСК ПО ВРЕМЕНИ И ДИСТАНЦИИ + ПРИКРЕПЛЕНИЕ КАРТЫ ====================
    private fun selectWorkoutDayInSimplaFeed() {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val today = Calendar.getInstance()
        val isToday = (workout.dayOfMonth == today.get(Calendar.DAY_OF_MONTH) &&
            workout.monthIndex == today.get(Calendar.MONTH) &&
            workout.year == today.get(Calendar.YEAR))
        if (!isToday) {
            val root = rootInActiveWindow
            if (root != null) {
                val dm = resources.displayMetrics
                val dayNodes = findAllNodesByText(root, workout.dayOfMonth.toString(), exact = true)
                val headerDay = dayNodes.firstOrNull { node ->
                    val r = Rect()
                    node.getBoundsInScreen(r)
                    r.top < dm.heightPixels * 0.25
                }
                if (headerDay != null) {
                    clickNodeOrParent(headerDay)
                    LogRepository.add("📅 Выбрано число ${workout.dayOfMonth} в ленте Simpla")
                    handler.postDelayed({ findExactCardAndOpenMenu(0) }, 1400)
                    return
                }
            }
        }
        findExactCardAndOpenMenu(0)
    }

    private fun buildExpectedDistanceLabels(distanceKm: Double): List<String> {
        val rounded1 = (distanceKm * 10.0).roundToInt() / 10.0
        val dot1 = String.format(Locale.US, "%.1f", rounded1)
        val comma1 = dot1.replace('.', ',')
        val labels = mutableListOf("$dot1 км", "$comma1 км")
        if (dot1.endsWith(".0")) {
            val intPart = dot1.substringBefore(".")
            labels.add(0, "$intPart км")
        }
        return labels
    }

    private fun buildExpectedTimeLabels(startTime: String): List<String> {
        val unpadded = startTime.removePrefix("0")
        return if (unpadded == startTime) listOf(startTime) else listOf(startTime, unpadded)
    }
    private fun findExactCardAndOpenMenu(scrollAttempts: Int) {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val root = rootInActiveWindow ?: return retry({ findExactCardAndOpenMenu(scrollAttempts) })

        val distLabels = buildExpectedDistanceLabels(workout.distanceKm)
        val durLabel = formatDuration(workout.hours, workout.minutes, workout.seconds)

        val moreButtons = findAllNodesById(root, "com.simplerun.app:id/btnMore")
            .sortedBy { btn ->
                val r = Rect()
                btn.getBoundsInScreen(r)
                r.top
            }

        for (btn in moreButtons) {
            val joined = collectCardTextAroundButton(btn)
            val hasDistance = distLabels.any { lbl -> joined.contains(lbl, ignoreCase = true) }
            val hasDuration = joined.contains(durLabel)

            if (hasDistance && hasDuration) {
                LogRepository.add("🎯 Найдена карточка по дистанции (${distLabels.first()}) и длительности ($durLabel)")
                clickNodeOrParent(btn)
                handler.postDelayed({ clickEditInPopupMenu(0) }, 900)
                return
            }
        }

        if (scrollAttempts < 4) {
            LogRepository.add("🔽 Ищу карточку (${distLabels.first()}, $durLabel) — прокрутка ${scrollAttempts + 1}/4...")
            val scrollable = findVerticalScrollableNode(root)
            if (scrollable != null) {
                scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            } else {
                swipeVertical(0.5f, 0.78f, 0.35f)
            }
            handler.postDelayed({ findExactCardAndOpenMenu(scrollAttempts + 1) }, 1100)
        } else {
            LogRepository.add("❌ Не найдена карточка с дистанцией ${distLabels.first()} и длительностью $durLabel")
            isRunning = false
        }
    }

    private fun collectCardTextAroundButton(btn: AccessibilityNodeInfo): String {
        var cardRoot: AccessibilityNodeInfo? = btn.parent
        var depth = 0
        val texts = mutableSetOf<String>()
        while (cardRoot != null && depth < 5) {
            texts.addAll(collectAllTexts(cardRoot))
            cardRoot = cardRoot.parent
            depth++
        }
        return texts.joinToString(" | ")
    }

    private fun clickEditInPopupMenu(attempt: Int) {
        if (!isRunning) return
        val allRoots = getAllWindowRoots()
        for (r in allRoots) {
            val editBtn = findNodeByText(r, "Редактировать", exact = false)
            if (editBtn != null) {
                clickNodeOrParent(editBtn)
                LogRepository.add("✏️ Нажато «Редактировать»")
                handler.postDelayed({ clickAddPhotoCard(0) }, 1500)
                return
            }
        }
        if (attempt < 5) {
            handler.postDelayed({ clickEditInPopupMenu(attempt + 1) }, 700)
        } else {
            LogRepository.add("❌ Пункт «Редактировать» не найден")
            isRunning = false
        }
    }

    private fun clickAddPhotoCard(attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ clickAddPhotoCard(attempt) })
        val photoBtn = findNodeById(root, "com.simplerun.app:id/cvTrainingImage")
            ?: findNodeByText(root, "Добавить фото", exact = false)
        if (photoBtn != null) {
            clickNodeOrParent(photoBtn)
            LogRepository.add("🖼️ Нажато «Добавить фото»")
            handler.postDelayed({ clickGallerySource(0) }, 1300)
        } else if (attempt < 5) {
            handler.postDelayed({ clickAddPhotoCard(attempt + 1) }, 800)
        } else {
            LogRepository.add("❌ Кнопка «Добавить фото» не найдена")
            isRunning = false
        }
    }
    private fun clickGallerySource(attempt: Int) {
        if (!isRunning) return
        val allRoots = getAllWindowRoots()
        for (r in allRoots) {
            val galleryBtn = findNodeByText(r, "Галерея", exact = false)
            if (galleryBtn != null) {
                clickNodeOrParent(galleryBtn)
                LogRepository.add("📁 Выбрана «Галерея»")
                handler.postDelayed({ selectFirstGalleryImage(0) }, 1500)
                return
            }
        }
        if (attempt < 5) {
            handler.postDelayed({ clickGallerySource(attempt + 1) }, 700)
        } else {
            LogRepository.add("❌ Пункт «Галерея» не найден")
            isRunning = false
        }
    }

    private fun selectFirstGalleryImage(attempt: Int) {
        if (!isRunning) return
        val dm = resources.displayMetrics
        val allRoots = getAllWindowRoots()
        var candidateNode: AccessibilityNodeInfo? = null
        var bestTop = Int.MAX_VALUE
        var bestLeft = Int.MAX_VALUE
        for (r in allRoots) {
            val allNodes = mutableListOf<AccessibilityNodeInfo>()
            collectAllNodes(r, allNodes)
            for (node in allNodes) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val w = rect.width()
                val h = rect.height()
                if (w in (dm.widthPixels / 5)..(dm.widthPixels / 2) &&
                    h in (dm.widthPixels / 5)..(dm.widthPixels / 2) &&
                    rect.top in (dm.heightPixels * 0.25).toInt()..(dm.heightPixels * 0.65).toInt() &&
                    rect.left < dm.widthPixels * 0.45
                ) {
                    if (rect.top < bestTop || (abs(rect.top - bestTop) < 30 && rect.left < bestLeft)) {
                        bestTop = rect.top
                        bestLeft = rect.left
                        candidateNode = node
                    }
                }
            }
        }
        if (candidateNode != null) {
            val rect = Rect()
            candidateNode.getBoundsInScreen(rect)
            tapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
            LogRepository.add("🖼️ Клик по первой фотографии в галерее (x=${rect.centerX()}, y=${rect.centerY()})")
            handler.postDelayed({ confirmGallerySelection(0) }, 1500)
            return
        }
        if (attempt < 4) {
            handler.postDelayed({ selectFirstGalleryImage(attempt + 1) }, 800)
            return
        }
        val tapX = dm.widthPixels * 0.165f
        val tapY = dm.heightPixels * 0.44f
        LogRepository.add("🖼️ Резервный клик по плитке галереи (x=${tapX.toInt()}, y=${tapY.toInt()})")
        tapAt(tapX, tapY)
        handler.postDelayed({ confirmGallerySelection(0) }, 1500)
    }

    private fun confirmGallerySelection(attempt: Int) {
        if (!isRunning) return
        val allRoots = getAllWindowRoots()
        val confirmWords = listOf("ГОТОВО", "Готово", "Добавить", "Выбрать", "DONE", "Done")
        for (r in allRoots) {
            if (r.packageName?.toString()?.contains("com.example.workoutsync") == true) continue
            for (word in confirmWords) {
                val nodes = findAllNodesByText(r, word, exact = false)
                for (n in nodes) {
                    val txt = n.text?.toString() ?: ""
                    if (txt.contains("Добавление фото", ignoreCase = true)) continue
                    if (txt.length > 20) continue
                    if (!n.isEnabled) {
                        LogRepository.add("⏳ Кнопка «$txt» пока неактивна, ждём...")
                        continue
                    }
                    clickNodeOrParent(n)
                    LogRepository.add("✅ Нажато «$txt» в галерее, жду экран предпросмотра в Simpla...")
                    handler.postDelayed({ confirmSimplaPhotoPreview(0) }, 2500)
                    return
                }
            }
        }
        if (attempt < 8) {
            handler.postDelayed({ confirmGallerySelection(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ℹ️ Кнопка «Готово» не найдена за 8 попыток, пробую продолжить")
            handler.postDelayed({ confirmSimplaPhotoPreview(0) }, 2200)
        }
    }
    private fun confirmSimplaPhotoPreview(attempt: Int) {
        if (!isRunning) return

        val root = rootInActiveWindow
        if (root == null) {
            if (attempt < 6) {
                handler.postDelayed({ confirmSimplaPhotoPreview(attempt + 1) }, 800)
            } else {
                LogRepository.add("⚠️ Simpla не загрузилась после галереи")
                isRunning = false
            }
            return
        }

        val pkg = root.packageName?.toString() ?: ""
        if (pkg != "com.simplerun.app") {
            if (attempt < 6) {
                handler.postDelayed({ confirmSimplaPhotoPreview(attempt + 1) }, 800)
            } else {
                LogRepository.add("⚠️ Не удалось вернуться в Simpla")
                isRunning = false
            }
            return
        }

        val dm = resources.displayMetrics
        val readyWords = listOf("Готово", "ГОТОВО", "Done", "DONE")
        for (word in readyWords) {
            val nodes = findAllNodesByText(root, word, exact = false)
            for (n in nodes) {
                val rect = Rect()
                n.getBoundsInScreen(rect)
                val isTopRight = rect.right > dm.widthPixels * 0.6 && rect.top < dm.heightPixels * 0.25
                if (isTopRight) {
                    clickNodeOrParent(n)
                    LogRepository.add("✅ Подтверждён предпросмотр фото в Simpla (кнопка «$word» в правом верхнем углу)")
                    currentWorkout?.let { workout ->
                        SyncedWorkoutsStore.markSynced(this, workout.id)
                        LogRepository.add("🎉 Тренировка с картой успешно перенесена! (${workout.dateText} ${workout.startTime})")
                    }
                    handler.postDelayed({ returnSimplaToMainScreen(1) }, 1500)
                    return
                }
            }
        }

        val checkNode = findNodeByDesc(root, "Готово")
            ?: findNodeByDesc(root, "Подтвердить")
            ?: findNodeByDesc(root, "Done")
        if (checkNode != null) {
            val rect = Rect()
            checkNode.getBoundsInScreen(rect)
            if (rect.right > dm.widthPixels * 0.6 && rect.top < dm.heightPixels * 0.25) {
                clickNodeOrParent(checkNode)
                LogRepository.add("✅ Подтверждён предпросмотр фото в Simpla (по описанию)")
                currentWorkout?.let { workout ->
                    SyncedWorkoutsStore.markSynced(this, workout.id)
                    LogRepository.add("🎉 Тренировка с картой успешно перенесена! (${workout.dateText} ${workout.startTime})")
                }
                handler.postDelayed({ returnSimplaToMainScreen(1) }, 1500)
                return
            }
        }

        if (attempt < 5) {
            LogRepository.add("🔍 Ищу кнопку «Готово» в правом верхнем углу Simpla (попытка ${attempt + 1}/5)...")
            handler.postDelayed({ confirmSimplaPhotoPreview(attempt + 1) }, 1000)
        } else {
            val tapX = dm.widthPixels * 0.92f
            val tapY = dm.heightPixels * 0.08f
            LogRepository.add("🖼️ Резервный тап по правому верхнему углу (x=${tapX.toInt()}, y=${tapY.toInt()})")
            tapAt(tapX, tapY)
            currentWorkout?.let { workout ->
                SyncedWorkoutsStore.markSynced(this, workout.id)
                LogRepository.add("🎉 Тренировка с картой успешно перенесена! (${workout.dateText} ${workout.startTime})")
            }
            handler.postDelayed({ returnSimplaToMainScreen(1) }, 1500)
        }
    }

    private fun returnSimplaToMainScreen(attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow
        if (root == null) {
            if (attempt < 5) {
                handler.postDelayed({ returnSimplaToMainScreen(attempt + 1) }, 800)
            } else {
                LogRepository.add("⚠️ Simpla не отвечает, запускаю следующий цикл")
                runNextCycle()
            }
            return
        }
        val pkg = root.packageName?.toString() ?: ""
        if (pkg != "com.simplerun.app") {
            runNextCycle()
            return
        }
        val isMainScreen = findNodeById(root, "com.simplerun.app:id/addEvent") != null ||
            findNodeById(root, "com.simplerun.app:id/main_my_day_events") != null ||
            findNodeByText(root, "Мой день", exact = true) != null
        if (isMainScreen) {
            LogRepository.add("✅ Simpla на главном экране")
            handler.postDelayed({ runNextCycle() }, 500)
        } else {
            if (attempt < 8) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                handler.postDelayed({ returnSimplaToMainScreen(attempt + 1) }, 800)
            } else {
                LogRepository.add("⚠️ Не удалось вернуться на главный экран Simpla, запускаю следующий цикл")
                runNextCycle()
            }
        }
    }

    // ==================== ПАРСИНГ И ВСПОМОГАТЕЛЬНЫЕ МЕТОДЫ ====================
    private fun parseSamsungWorkoutDescription(desc: String): WorkoutData? {
        val distRegex = Regex("""(\d+[.,]\d+)\s*км""", RegexOption.IGNORE_CASE)
        val distMatch = distRegex.find(desc) ?: return null
        val distanceKm = distMatch.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        val timeRegex = Regex("""\b([01]?\d|2[0-3]):([0-5]\d)\b""")
        val timeMatch = timeRegex.find(desc) ?: return null
        val startTime = String.format(
            Locale.US,
            "%02d:%02d",
            timeMatch.groupValues[1].toInt(),
            timeMatch.groupValues[2].toInt()
        )
        val (hours, minutes, seconds) = parseDurationRussian(desc)
        if (hours == 0 && minutes == 0 && seconds == 0) return null
        val parsedDate = parseRussianDateFromSamsung(desc)
        val type = when {
            desc.contains("Бег", ignoreCase = true) -> "Бег"
            desc.contains("Велосипед", ignoreCase = true) -> "Велосипед"
            else -> "Ходьба"
        }
        val uniqueId = "${parsedDate.year}-${parsedDate.monthIndex + 1}-${parsedDate.day}_${startTime}_${String.format(Locale.US, "%.2f", distanceKm)}"
        return WorkoutData(
            id = uniqueId,
            type = type,
            distanceKm = distanceKm,
            dateText = parsedDate.label,
            dayOfMonth = parsedDate.day,
            monthIndex = parsedDate.monthIndex,
            year = parsedDate.year,
            startTime = startTime,
            hours = hours,
            minutes = minutes,
            seconds = seconds
        )
    }

    private fun parseDurationRussian(text: String): Triple<Int, Int, Int> {
        var h = 0
        var m = 0
        var s = 0
        Regex("""(\d+)\s*ч""").find(text)?.let { h = it.groupValues[1].toIntOrNull() ?: 0 }
        Regex("""(\d+)\s*мин""").find(text)?.let { m = it.groupValues[1].toIntOrNull() ?: 0 }
        Regex("""(\d+)\s*с""").find(text)?.let { s = it.groupValues[1].toIntOrNull() ?: 0 }
        return Triple(h, m, s)
    }

    private fun parseRussianDateFromSamsung(desc: String): ParsedDate {
        val cal = Calendar.getInstance()
        if (desc.contains("Сегодня", ignoreCase = true)) {
            return ParsedDate(cal.get(Calendar.DAY_OF_MONTH), cal.get(Calendar.MONTH), cal.get(Calendar.YEAR), "Сегодня")
        }
        if (desc.contains("Вчера", ignoreCase = true)) {
            cal.add(Calendar.DAY_OF_YEAR, -1)
            return ParsedDate(cal.get(Calendar.DAY_OF_MONTH), cal.get(Calendar.MONTH), cal.get(Calendar.YEAR), "Вчера")
        }
        val months = mapOf(
            "янв" to 0, "фев" to 1, "мар" to 2, "апр" to 3,
            "мая" to 4, "май" to 4, "июн" to 5, "июл" to 6,
            "авг" to 7, "сен" to 8, "окт" to 9, "ноя" to 10, "дек" to 11
        )
        val dateRegex = Regex("""(\d{1,2})\s+(янв|фев|мар|апр|мая|май|июн|июл|авг|сен|окт|ноя|дек)[а-я]*""", RegexOption.IGNORE_CASE)
        val match = dateRegex.find(desc)
        if (match != null) {
            val day = match.groupValues[1].toIntOrNull() ?: cal.get(Calendar.DAY_OF_MONTH)
            val mKey = match.groupValues[2].lowercase(Locale("ru"))
            val monthIdx = months[mKey] ?: cal.get(Calendar.MONTH)
            var year = cal.get(Calendar.YEAR)
            if (monthIdx > cal.get(Calendar.MONTH) + 1) {
                year -= 1
            }
            return ParsedDate(day, monthIdx, year, match.value)
        }
        return ParsedDate(cal.get(Calendar.DAY_OF_MONTH), cal.get(Calendar.MONTH), cal.get(Calendar.YEAR), "Сегодня")
    }
    private fun isWithinPeriod(workout: WorkoutData, days: Int): Boolean {
        val now = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 23)
            set(Calendar.MINUTE, 59)
            set(Calendar.SECOND, 59)
        }
        val wCal = Calendar.getInstance().apply {
            set(workout.year, workout.monthIndex, workout.dayOfMonth, 12, 0, 0)
        }
        val diffMillis = now.timeInMillis - wCal.timeInMillis
        val diffDays = diffMillis / (1000L * 60 * 60 * 24)
        return diffDays in 0 until days
    }

    private fun formatDuration(h: Int, m: Int, s: Int): String {
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%d:%02d", m, s)
        }
    }

    private fun findVerticalScrollableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val dm = resources.displayMetrics
        val list = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, list)
        return list.firstOrNull { node ->
            if (!node.isScrollable) return@firstOrNull false
            val cls = node.className?.toString() ?: ""
            if (cls.contains("ViewPager", ignoreCase = true) || cls.contains("HorizontalScrollView", ignoreCase = true)) {
                return@firstOrNull false
            }
            val r = Rect()
            node.getBoundsInScreen(r)
            r.height() > dm.heightPixels * 0.35 && r.top >= dm.heightPixels * 0.15
        }
    }

    private fun findNodeById(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? {
        return root.findAccessibilityNodeInfosByViewId(id)?.firstOrNull()
    }

    private fun findAllNodesById(root: AccessibilityNodeInfo, id: String): List<AccessibilityNodeInfo> {
        return root.findAccessibilityNodeInfosByViewId(id) ?: emptyList()
    }

    private fun findNodeByText(root: AccessibilityNodeInfo, text: String, exact: Boolean): AccessibilityNodeInfo? {
        return findAllNodesByText(root, text, exact).firstOrNull()
    }

    private fun findAllNodesByText(root: AccessibilityNodeInfo, text: String, exact: Boolean): List<AccessibilityNodeInfo> {
        val all = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, all)
        return all.filter { node ->
            val t = node.text?.toString()?.trim() ?: return@filter false
            if (exact) t.equals(text, ignoreCase = true) else t.contains(text, ignoreCase = true)
        }
    }

    private fun findNodeByDesc(root: AccessibilityNodeInfo, desc: String): AccessibilityNodeInfo? {
        val all = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, all)
        return all.firstOrNull { node ->
            val d = node.contentDescription?.toString() ?: return@firstOrNull false
            d.contains(desc, ignoreCase = true)
        }
    }

    private fun findNodeByClass(root: AccessibilityNodeInfo, className: String): AccessibilityNodeInfo? {
        return findAllNodesByClass(root, className).firstOrNull()
    }

    private fun findAllNodesByClass(root: AccessibilityNodeInfo, className: String): List<AccessibilityNodeInfo> {
        val all = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, all)
        return all.filter { it.className?.toString() == className }
    }

    private fun dumpCurrentScreenToLog(reason: String) {
        val roots = getAllWindowRoots()
        val sb = StringBuilder("=== ДАМП ЭКРАНА ($reason) | окон: ${roots.size} ===\n")
        for ((wIdx, r) in roots.withIndex()) {
            sb.append("--- Окно #$wIdx pkg=${r.packageName} ---\n")
            val nodes = mutableListOf<AccessibilityNodeInfo>()
            collectAllNodes(r, nodes)
            for (n in nodes) {
                val rect = Rect()
                n.getBoundsInScreen(rect)
                if (rect.isEmpty) continue
                val txt = n.text?.toString()?.replace("\n", " ") ?: ""
                val desc = n.contentDescription?.toString()?.replace("\n", " ") ?: ""
                val id = n.viewIdResourceName?.substringAfterLast("/") ?: ""
                val cls = n.className?.toString()?.substringAfterLast(".") ?: ""
                if (txt.isNotEmpty() || desc.isNotEmpty() || id.isNotEmpty() || n.isClickable) {
                    sb.append("[$cls] id=$id click=${n.isClickable} sel=${n.isSelected} bounds=$rect txt='$txt' desc='$desc'\n")
                }
            }
        }
        LogRepository.add(sb.toString())
    }

    
    private fun collectAllNodes(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        if (node == null) return
        out.add(node)
        for (i in 0 until node.childCount) {
            collectAllNodes(node.getChild(i), out)
        }
    }

    private fun collectAllTexts(root: AccessibilityNodeInfo): List<String> {
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, nodes)
        val res = mutableListOf<String>()
        for (n in nodes) {
            n.text?.toString()?.takeIf { it.isNotBlank() }?.let { res.add(it) }
            n.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { res.add(it) }
        }
        return res
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 5) {
            if (cur.isClickable) {
                return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            cur = cur.parent
            depth++
        }
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!rect.isEmpty) {
            tapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
            return true
        }
        return false
    }

    private fun setNodeTextAndCommit(node: AccessibilityNodeInfo, text: String) {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        } else {
            try {
                Runtime.getRuntime().exec(arrayOf("input", "keyevent", "66")).waitFor()
            } catch (_: Exception) {
            }
        }
        node.performAction(AccessibilityNodeInfo.ACTION_CLEAR_FOCUS)
    }

    private fun tapAt(x: Float, y: Float, durationMs: Long = 80) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        dispatchGesture(gesture, null, null)
    }

    private fun swipeVertical(xRatio: Float, startYRatio: Float, endYRatio: Float) {
        val dm = resources.displayMetrics
        val x = dm.widthPixels * xRatio
        val path = Path().apply {
            moveTo(x, dm.heightPixels * startYRatio)
            lineTo(x, dm.heightPixels * endYRatio)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 350))
            .build()
        dispatchGesture(gesture, null, null)
    }

    private fun retry(block: () -> Unit) {
        if (!isRunning) return
        handler.postDelayed(block, 800)
    }

    companion object {
        private var instance: WorkoutSyncAccessibilityService? = null
        fun getInstance(): WorkoutSyncAccessibilityService? = instance
    }
}
