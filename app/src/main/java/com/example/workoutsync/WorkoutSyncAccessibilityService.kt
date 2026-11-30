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
        scanDaysPeriod = daysPeriod.coerceIn(1, 60)
        isRunning = true
        LogRepository.add("🚀 Старт переноса за последние $scanDaysPeriod дн.")
        runNextCycle()
    }

    fun stopSync() {
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        LogRepository.add("🛑 Перенос остановлен пользователем")
    }

    fun dumpActiveWindowTree() {
        val root = rootInActiveWindow ?: run {
            LogRepository.add("⚠️ Дерево недоступно (rootInActiveWindow == null)")
            return
        }
        val sb = StringBuilder()
        fun dump(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 15) return
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val indent = "  ".repeat(depth)
            sb.append("${indent}${node.className} | id=${node.viewIdResourceName} | text='${node.text}' | desc='${node.contentDescription}' | bounds=$rect\n")
            for (i in 0 until node.childCount) {
                dump(node.getChild(i), depth + 1)
            }
        }
        dump(root, 0)
        LogRepository.add("=== ДАМП ДЕРЕВА ===\n$sb")
    }

    private fun runNextCycle() {
        if (!isRunning) return
        currentWorkout = null
        LogRepository.add("🔄 Новый цикл: открываю Samsung Health...")
        launchAppClean("com.sec.android.app.shealth")
        waitForScreenReady(
            screenName = "Главный экран Samsung Health",
            maxAttempts = 12,
            check = { root ->
                root.packageName?.toString() == "com.sec.android.app.shealth" &&
                    (findNodeByText(root, "Samsung Health", exact = false) != null ||
                        findNodeByText(root, "Тренировки", exact = false) != null)
            },
            onReady = { openSamsungActivityTab(0) },
            onTimeout = {
                LogRepository.add("❌ Не удалось дождаться загрузки Samsung Health")
                isRunning = false
            }
        )
    }

    private fun launchAppClean(packageName: String) {
        try {
            val intent = packageManager.getLaunchIntentForPackage(packageName)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                startActivity(intent)
            } else {
                LogRepository.add("❌ Приложение не найдено: $packageName")
                isRunning = false
            }
        } catch (e: Exception) {
            LogRepository.add("❌ Ошибка запуска $packageName: ${e.message}")
            isRunning = false
        }
    }

    private fun waitForScreenReady(
        screenName: String,
        maxAttempts: Int = 10,
        intervalMs: Long = 700L,
        attempt: Int = 0,
        check: (AccessibilityNodeInfo) -> Boolean,
        onReady: () -> Unit,
        onTimeout: () -> Unit
    ) {
        if (!isRunning) return
        val root = rootInActiveWindow
        if (root != null && check(root)) {
            onReady()
            return
        }
        if (attempt < maxAttempts) {
            handler.postDelayed({
                waitForScreenReady(screenName, maxAttempts, intervalMs, attempt + 1, check, onReady, onTimeout)
            }, intervalMs)
        } else {
            LogRepository.add("⚠️ Таймаут ожидания экрана: $screenName")
            onTimeout()
        }
    }

    // ==================== ЭТАП 1: SAMSUNG HEALTH ====================
    private fun openSamsungActivityTab(attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ openSamsungActivityTab(attempt) })

        val dm = resources.displayMetrics
        val topMinY = (dm.heightPixels * 0.12f).toInt()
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
            LogRepository.add("📂 Открыта верхняя вкладка Активность")
            handler.postDelayed({ openWorkoutsCard(0) }, 1200)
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
            handler.postDelayed({ openWorkoutsCard(0) }, 1200)
            return
        }

        if (attempt < 5) {
            handler.postDelayed({ openSamsungActivityTab(attempt + 1) }, 800)
        } else {
            LogRepository.add("⚠️ Верхняя панель не найдена, ищу карточку тренировок напрямую")
            openWorkoutsCard(0)
        }
    }

    private fun openWorkoutsCard(scrollAttempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ openWorkoutsCard(scrollAttempt) })
        val card = findNodeByText(root, "Тренировки на этой неделе", exact = false)
            ?: findNodeByText(root, "Тренировки", exact = false)
        if (card != null) {
            clickNodeOrParent(card)
            LogRepository.add("📋 Нажата карточка «Тренировки»")
            waitForScreenReady(
                screenName = "Список тренировок Samsung Health",
                maxAttempts = 10,
                check = { r ->
                    findNodeByText(r, "Недели", exact = true) != null ||
                        findAllNodesById(r, "com.sec.android.app.shealth:id/workout_total_view").isNotEmpty()
                },
                onReady = { switchToWeeksTabAndScan(0) },
                onTimeout = {
                    LogRepository.add("❌ Список тренировок не открылся")
                    isRunning = false
                }
            )
        } else if (scrollAttempt < 5) {
            swipeVertical(0.5f, 0.75f, 0.35f)
            handler.postDelayed({ openWorkoutsCard(scrollAttempt + 1) }, 900)
        } else {
            LogRepository.add("❌ Карточка «Тренировки» не найдена")
            isRunning = false
        }
    }

    private fun switchToWeeksTabAndScan(scrollAttempts: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ switchToWeeksTabAndScan(scrollAttempts) })
        val weeksTab = findNodeByText(root, "Недели", exact = true)
        if (weeksTab != null && !weeksTab.isSelected) {
            clickNodeOrParent(weeksTab)
            LogRepository.add("📅 Переключено на вкладку «Недели»")
            handler.postDelayed({ switchToWeeksTabAndScan(0) }, 1200)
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
                "🏃 Найдена тренировка: ${workout.type}, ${workout.distanceKm} км, " +
                    "${workout.dateText} ${workout.startTime}, длит. ${formatDuration(workout.hours, workout.minutes, workout.seconds)}"
            )
            clickNodeOrParent(node)
            waitForScreenReady(
                screenName = "Детали тренировки Samsung Health",
                maxAttempts = 14,
                intervalMs = 750L,
                check = { r ->
                    val hasShare = findNodeById(r, "com.sec.android.app.shealth:id/exercise_workout_result_share_button") != null ||
                        findNodeByDesc(r, "Поделиться") != null
                    val texts = collectAllTexts(r)
                    val hasMetrics = texts.any { it.contains("км", ignoreCase = true) } &&
                        texts.any { it.contains("мин", ignoreCase = true) || it.contains(":") }
                    hasShare && hasMetrics
                },
                onReady = {
                    // Даем карте маршрута и графикам полностью дорисоваться перед нажатием «Поделиться»
                    LogRepository.add("📊 Детали тренировки загружены, жду стабилизации карты...")
                    handler.postDelayed({ clickSamsungShareButton(0) }, 1400)
                },
                onTimeout = {
                    LogRepository.add("❌ Экран деталей тренировки не успел прогрузиться")
                    isRunning = false
                }
            )
            return
        }
        if (reachedOlderThanPeriod || scrollAttempts >= 8) {
            LogRepository.add("✅ Все тренировки за последние $scanDaysPeriod дн. уже перенесены!")
            isRunning = false
            return
        }
        LogRepository.add("🔽 Листаю список тренировок вниз (попытка ${scrollAttempts + 1})...")
        swipeVertical(0.5f, 0.78f, 0.28f)
        handler.postDelayed({ switchToWeeksTabAndScan(scrollAttempts + 1) }, 1200)
    }

    private fun clickSamsungShareButton(attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ clickSamsungShareButton(attempt) })
        val shareBtn = findNodeById(root, "com.sec.android.app.shealth:id/exercise_workout_result_share_button")
            ?: findNodeByDesc(root, "Поделиться")
        if (shareBtn != null) {
            clickNodeOrParent(shareBtn)
            LogRepository.add("📤 Нажата кнопка «Поделиться»")
            waitForScreenReady(
                screenName = "Окно «Поделиться» Samsung Health",
                maxAttempts = 12,
                check = { r ->
                    findNodeByText(r, "Карта/график", exact = false) != null ||
                        findNodeByText(r, "Карта", exact = false) != null ||
                        findNodeByText(r, "Отмена", exact = true) != null
                },
                onReady = { switchToMapTabWithVerification(0) },
                onTimeout = {
                    LogRepository.add("❌ Экран «Поделиться» не открылся")
                    isRunning = false
                }
            )
        } else if (attempt < 5) {
            handler.postDelayed({ clickSamsungShareButton(attempt + 1) }, 800)
        } else {
            LogRepository.add("❌ Не найдена кнопка «Поделиться»")
            isRunning = false
        }
    }

    private fun switchToMapTabWithVerification(attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ switchToMapTabWithVerification(attempt) })
        val mapTab = findNodeByText(root, "Карта/график", exact = false)
            ?: findNodeByText(root, "Карта", exact = false)
        if (mapTab != null) {
            val isAlreadySelected = mapTab.isSelected || (mapTab.parent?.isSelected == true)
            if (isAlreadySelected) {
                LogRepository.add("🗺️ Вкладка «Карта/график» открыта, жду рендер превью...")
                handler.postDelayed({ saveSamsungShareImage() }, 1500)
                return
            }
            if (attempt < 4) {
                val rect = Rect()
                mapTab.getBoundsInScreen(rect)
                clickNodeOrParent(mapTab)
                if (!rect.isEmpty) {
                    tapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
                }
                LogRepository.add("🗺️ Переключаю на «Карта/график» (попытка ${attempt + 1}/4)...")
                handler.postDelayed({ switchToMapTabWithVerification(attempt + 1) }, 1200)
                return
            }
        } else if (attempt < 3) {
            val dm = resources.displayMetrics
            tapAt(dm.widthPixels * 0.65f, dm.heightPixels * 0.14f)
            handler.postDelayed({ switchToMapTabWithVerification(attempt + 1) }, 1200)
            return
        }
        LogRepository.add("⚠️ Перехожу к сохранению изображения карты")
        handler.postDelayed({ saveSamsungShareImage() }, 1000)
    }

    private fun saveSamsungShareImage() {
        if (!isRunning) return
        val root = rootInActiveWindow
        val saveBtn = root?.let {
            findNodeByText(it, "Сохранить", exact = true) ?: findNodeByDesc(it, "Сохранить")
        }
        if (saveBtn != null) {
            clickNodeOrParent(saveBtn)
            LogRepository.add("💾 Нажата кнопка «Сохранить»")
        } else {
            val cancelNode = root?.let { findNodeByText(it, "Отмена", exact = true) }
            val dm = resources.displayMetrics
            if (cancelNode != null) {
                val rect = Rect()
                cancelNode.getBoundsInScreen(rect)
                val saveX = dm.widthPixels * 0.50f
                val saveY = rect.centerY().toFloat()
                LogRepository.add("💾 Нажимаю «Сохранить» на панели (x=${saveX.toInt()}, y=${saveY.toInt()})")
                tapAt(saveX, saveY)
            } else {
                val saveX = dm.widthPixels * 0.50f
                val saveY = dm.heightPixels * 0.91f
                LogRepository.add("💾 Резервный тап «Сохранить» (x=${saveX.toInt()}, y=${saveY.toInt()})")
                tapAt(saveX, saveY)
            }
        }
        handler.postDelayed({ startSimplaEntry() }, 2200)
    }

    // ==================== ЭТАП 2: SIMPLA (СОЗДАНИЕ ЗАПИСИ) ====================
    private fun startSimplaEntry() {
        if (!isRunning) return
        LogRepository.add("📲 Запускаю Simpla...")
        launchAppClean("com.simplerun.app")
        waitForScreenReady(
            screenName = "Главный экран Simpla",
            maxAttempts = 12,
            check = { root ->
                root.packageName?.toString() == "com.simplerun.app" &&
                    (findNodeById(root, "com.simplerun.app:id/main_my_day_events") != null ||
                        findNodeById(root, "com.simplerun.app:id/addEvent") != null ||
                        findNodeByText(root, "Мой день", exact = true) != null)
            },
            onReady = { openSimplaMyDay(0) },
            onTimeout = {
                LogRepository.add("❌ Не удалось дождаться загрузки Simpla")
                isRunning = false
            }
        )
    }

    private fun openSimplaMyDay(attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ openSimplaMyDay(attempt) })
        val myDay = findNodeById(root, "com.simplerun.app:id/main_my_day_events")
            ?: findNodeByText(root, "Мой день", exact = true)
        if (myDay != null) {
            clickNodeOrParent(myDay)
            LogRepository.add("📅 Открыта вкладка «Мой день»")
            waitForScreenReady(
                screenName = "Вкладка «Мой день»",
                maxAttempts = 8,
                check = { r -> findNodeById(r, "com.simplerun.app:id/addEvent") != null },
                onReady = { clickSimplaAddPlus(0) },
                onTimeout = { clickSimplaAddPlus(0) }
            )
        } else if (attempt < 4) {
            handler.postDelayed({ openSimplaMyDay(attempt + 1) }, 700)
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
            waitForScreenReady(
                screenName = "Меню добавления тренировки",
                maxAttempts = 8,
                check = { r ->
                    findNodeById(r, "com.simplerun.app:id/chAddCompleted") != null ||
                        findNodeByText(r, "Добавить выполненную", exact = false) != null
                },
                onReady = { clickSimplaAddCompleted(0) },
                onTimeout = {
                    LogRepository.add("❌ Меню выбора действия в Simpla не открылось")
                    isRunning = false
                }
            )
        } else if (attempt < 5) {
            handler.postDelayed({ clickSimplaAddPlus(attempt + 1) }, 700)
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
                screenName = "Форма новой тренировки Simpla",
                maxAttempts = 10,
                check = { r ->
                    findNodeById(r, "com.simplerun.app:id/llTrainingTime") != null ||
                        findNodeById(r, "com.simplerun.app:id/llTrainingDuration") != null
                },
                onReady = { checkAndSetSimplaDate() },
                onTimeout = {
                    LogRepository.add("❌ Форма новой тренировки в Simpla не загрузилась")
                    isRunning = false
                }
            )
        } else if (attempt < 5) {
            handler.postDelayed({ clickSimplaAddCompleted(attempt + 1) }, 700)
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
            handler.postDelayed({ selectDayInSimplaCalendar(0) }, 1000)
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
                handler.postDelayed({ selectDayInSimplaCalendar(monthBackAttempts + 1) }, 800)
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
                handler.postDelayed({ openSimplaTimePicker() }, 900)
            }, 600)
        } else {
            val okBtn = findNodeByText(root, "OK", exact = true) ?: findNodeByText(root, "ОК", exact = true)
            if (okBtn != null) clickNodeOrParent(okBtn)
            handler.postDelayed({ openSimplaTimePicker() }, 900)
        }
    }

    private fun openSimplaTimePicker() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ openSimplaTimePicker() })
        val timeRow = findNodeById(root, "com.simplerun.app:id/llTrainingTime")
            ?: findNodeByText(root, "Время", exact = true)
        if (timeRow != null) {
            clickNodeOrParent(timeRow)
            LogRepository.add("⏰ Открыт выбор времени старта")
            handler.postDelayed({ fillSimplaStartTime() }, 1000)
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
            handler.postDelayed({ enterStartTimeInInputs(workout.startTime) }, 800)
        } else {
            enterStartTimeInInputs(workout.startTime)
        }
    }

    private fun enterStartTimeInInputs(startTime: String) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ enterStartTimeInInputs(startTime) })
        val parts = startTime.split(":")
        val hh = parts.getOrNull(0) ?: "12"
        val mm = parts.getOrNull(1) ?: "00"
        val edits = findAllNodesByClass(root, "android.widget.EditText")
        if (edits.size >= 2) {
            setNodeText(edits[0], hh)
            setNodeText(edits[1], mm)
            LogRepository.add("⌨️ Введено время старта: $hh:$mm")
            handler.postDelayed({
                val okBtn = rootInActiveWindow?.let { findNodeByText(it, "OK", exact = true) ?: findNodeByText(it, "ОК", exact = true) }
                if (okBtn != null) clickNodeOrParent(okBtn)
                handler.postDelayed({ openSimplaDurationPicker() }, 900)
            }, 600)
        } else {
            LogRepository.add("⚠️ Поля ввода времени не найдены, перехожу к длительности")
            val okBtn = findNodeByText(root, "OK", exact = true) ?: findNodeByText(root, "ОК", exact = true)
            if (okBtn != null) clickNodeOrParent(okBtn)
            handler.postDelayed({ openSimplaDurationPicker() }, 900)
        }
    }

    private fun openSimplaDurationPicker() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ openSimplaDurationPicker() })
        val durRow = findNodeById(root, "com.simplerun.app:id/llTrainingDuration")
            ?: findNodeByText(root, "Длительность", exact = false)
        if (durRow != null) {
            clickNodeOrParent(durRow)
            LogRepository.add("⏱️ Открыт выбор длительности")
            waitForScreenReady(
                screenName = "Диалог длительности (барабаны)",
                maxAttempts = 8,
                check = { r -> findAllNodesByClass(r, "android.widget.NumberPicker").size >= 3 },
                onReady = { configureDurationPickers() },
                onTimeout = {
                    LogRepository.add("❌ Барабаны длительности не открылись")
                    isRunning = false
                }
            )
        } else {
            LogRepository.add("❌ Не найдено поле длительности")
            isRunning = false
        }
    }

    private fun configureDurationPickers() {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val root = rootInActiveWindow ?: return retry({ configureDurationPickers() })
        val pickers = findAllNodesByClass(root, "android.widget.NumberPicker").sortedBy { node ->
            val r = Rect()
            node.getBoundsInScreen(r)
            r.left
        }
        if (pickers.size >= 3) {
            LogRepository.add("🎡 Устанавливаю точную длительность: ${workout.hours}ч ${workout.minutes}м ${workout.seconds}с")
            setPickerToExactValue(pickers[0], workout.hours, "Часы") {
                setPickerToExactValue(pickers[1], workout.minutes, "Минуты") {
                    setPickerToExactValue(pickers[2], workout.seconds, "Секунды") {
                        handler.postDelayed({
                            val okBtn = rootInActiveWindow?.let {
                                findNodeByText(it, "OK", exact = true) ?: findNodeByText(it, "ОК", exact = true)
                            }
                            if (okBtn != null) clickNodeOrParent(okBtn)
                            LogRepository.add("✅ Точная длительность подтверждена")
                            handler.postDelayed({ openSimplaDistanceInput() }, 900)
                        }, 500)
                    }
                }
            }
        } else {
            LogRepository.add("❌ Барабаны длительности не найдены (${pickers.size})")
            isRunning = false
        }
    }

    private fun readPickerCenterValue(picker: AccessibilityNodeInfo): Int? {
        picker.refresh()
        val pickerRect = Rect()
        picker.getBoundsInScreen(pickerRect)
        val centerY = pickerRect.centerY()

        val allChildren = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(picker, allChildren)

        var bestNum: Int? = null
        var bestDistance = Int.MAX_VALUE

        for (child in allChildren) {
            val txt = child.text?.toString()?.trim() ?: continue
            val num = txt.toIntOrNull() ?: continue
            val childRect = Rect()
            child.getBoundsInScreen(childRect)
            if (childRect.isEmpty) continue

            val dist = abs(childRect.centerY() - centerY)
            if (dist < bestDistance) {
                bestDistance = dist
                bestNum = num
            }
        }
        return bestNum
    }

    private fun tryDirectInputToPicker(picker: AccessibilityNodeInfo, targetValue: Int): Boolean {
        picker.refresh()
        val edit = findNodeByClass(picker, "android.widget.EditText") ?: return false
        if (!edit.isEditable) return false

        val formatted = String.format(Locale.US, "%02d", targetValue)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, formatted)
        }
        val ok = edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok) {
            edit.refresh()
            val check = edit.text?.toString()?.trim()?.toIntOrNull()
            if (check == targetValue) return true
        }
        return false
    }

    private fun setPickerToExactValue(
        picker: AccessibilityNodeInfo,
        targetValue: Int,
        label: String,
        onComplete: () -> Unit
    ) {
        if (!isRunning) return

        // Попытка №1: прямой текстовый ввод в EditText барабана без прокрутки
        if (tryDirectInputToPicker(picker, targetValue)) {
            LogRepository.add("⌨️ $label установлены напрямую: $targetValue")
            handler.postDelayed(onComplete, 200)
            return
        }

        // Попытка №2: пошаговая прокрутка с проверкой центрального элемента после каждого шага
        var stepGuard = 0
        fun adjustStep() {
            if (!isRunning) return
            val actual = readPickerCenterValue(picker)
            if (actual == targetValue) {
                LogRepository.add("🎯 $label: зафиксировано точное значение $actual")
                handler.postDelayed(onComplete, 220)
                return
            }

            if (stepGuard >= 75) {
                LogRepository.add("⚠️ $label: достигнут лимит шагов (текущее=$actual, цель=$targetValue)")
                onComplete()
                return
            }
            stepGuard++

            if (actual == null) {
                if (stepGuard <= targetValue) {
                    picker.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    handler.postDelayed({ adjustStep() }, 240)
                } else {
                    onComplete()
                }
                return
            }

            if (actual < targetValue) {
                picker.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            } else {
                picker.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            }
            // Ждем полного завершения анимации колеса перед повторным чтением центра
            handler.postDelayed({ adjustStep() }, 270)
        }

        adjustStep()
    }

    private fun openSimplaDistanceInput() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ openSimplaDistanceInput() })
        val distLabel = findNodeByText(root, "Дистанция", exact = false)
        var targetField: AccessibilityNodeInfo? = null
        if (distLabel != null && distLabel.parent != null) {
            targetField = findNodeById(distLabel.parent, "com.simplerun.app:id/tvFieldValue")
        }
        if (targetField == null) {
            targetField = findNodeById(root, "com.simplerun.app:id/tvFieldValue")
        }
        if (targetField != null) {
            clickNodeOrParent(targetField)
            LogRepository.add("📏 Открыт ввод дистанции")
            handler.postDelayed({ fillSimplaDistance() }, 900)
        } else {
            LogRepository.add("❌ Не найдено поле дистанции")
            isRunning = false
        }
    }

    private fun fillSimplaDistance() {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val root = rootInActiveWindow ?: return retry({ fillSimplaDistance() })
        val edit = findNodeByClass(root, "android.widget.EditText")
        if (edit != null) {
            val distStr = String.format(Locale.US, "%.2f", workout.distanceKm)
            setNodeText(edit, distStr)
            LogRepository.add("⌨️ Введена дистанция: $distStr км")
            handler.postDelayed({
                val okBtn = rootInActiveWindow?.let {
                    findNodeByText(it, "OK", exact = true) ?: findNodeByText(it, "ОК", exact = true)
                }
                if (okBtn != null) clickNodeOrParent(okBtn)
                handler.postDelayed({ saveSimplaInitialCard() }, 900)
            }, 600)
        } else {
            LogRepository.add("❌ Не найдено поле ввода дистанции")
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
            LogRepository.add("💾 Карточка тренировки сохранена, жду возврат в ленту...")
            waitForScreenReady(
                screenName = "Лента тренировок Simpla",
                maxAttempts = 12,
                check = { r ->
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

    // ==================== ЭТАП 3: ПРИКРЕПЛЕНИЕ СКРИНШОТА КАРТЫ ====================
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

    private fun findExactCardAndOpenMenu(scrollAttempts: Int) {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val root = rootInActiveWindow ?: return retry({ findExactCardAndOpenMenu(scrollAttempts) })

        val roundedDist = String.format(Locale.US, "%.1f", (workout.distanceKm * 10.0).roundToInt() / 10.0)
        val roundedDistComma = roundedDist.replace('.', ',')
        val exactDist = String.format(Locale.US, "%.2f", workout.distanceKm)
        val exactDistComma = exactDist.replace('.', ',')

        val totalSeconds = workout.hours * 3600 + workout.minutes * 60 + workout.seconds
        val durationVariants = mutableSetOf<String>()
        for (delta in -3..3) {
            val s = (totalSeconds + delta).coerceAtLeast(0)
            val h = s / 3600
            val m = (s % 3600) / 60
            val sec = s % 60
            durationVariants.add(formatDuration(h, m, sec))
        }

        val moreButtons = findAllNodesById(root, "com.simplerun.app:id/btnMore").sortedBy { btn ->
            val r = Rect()
            btn.getBoundsInScreen(r)
            r.top
        }

        // 1. Приоритет: точное совпадение дистанции и длительности
        for (btn in moreButtons) {
            val joined = extractCardSummary(btn)
            val hasDuration = durationVariants.any { joined.contains(it) }
            val hasDistance = joined.contains(roundedDist) || joined.contains(roundedDistComma) ||
                joined.contains(exactDist) || joined.contains(exactDistComma)
            if (hasDuration && hasDistance) {
                LogRepository.add("🎯 Найдена карточка по дистанции и длительности ($roundedDist км, ${formatDuration(workout.hours, workout.minutes, workout.seconds)})")
                openCardEditMenu(btn)
                return
            }
        }

        // 2. Резерв: совпадение дистанции и времени старта (если длительность отображается иначе)
        for (btn in moreButtons) {
            val joined = extractCardSummary(btn)
            val hasDistance = joined.contains(roundedDist) || joined.contains(roundedDistComma) ||
                joined.contains(exactDist) || joined.contains(exactDistComma)
            val hasStartTime = joined.contains(workout.startTime)
            if (hasDistance && hasStartTime) {
                LogRepository.add("🎯 Найдена карточка по дистанции и времени старта ($roundedDist км, ${workout.startTime})")
                openCardEditMenu(btn)
                return
            }
        }

        // 3. Резерв на последней попытке: если в выбранном дне всего одна новая карточка с нужной дистанцией
        if (scrollAttempts >= 3) {
            val distMatchBtn = moreButtons.firstOrNull { btn ->
                val joined = extractCardSummary(btn)
                joined.contains(roundedDist) || joined.contains(roundedDistComma) ||
                    joined.contains(exactDist) || joined.contains(exactDistComma)
            }
            if (distMatchBtn != null) {
                LogRepository.add("🎯 Найдена карточка по совпадению дистанции ($roundedDist км)")
                openCardEditMenu(distMatchBtn)
                return
            }
        }

        if (scrollAttempts < 5) {
            LogRepository.add("🔽 Ищу карточку в списке (прокрутка ${scrollAttempts + 1}/5)...")
            val scrollable = findVerticalScrollableNode(root)
            if (scrollable != null) {
                scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            } else {
                swipeVertical(0.5f, 0.78f, 0.35f)
            }
            handler.postDelayed({ findExactCardAndOpenMenu(scrollAttempts + 1) }, 1200)
        } else {
            LogRepository.add("❌ Карточка тренировки не найдена в ленте Simpla")
            isRunning = false
        }
    }

    private fun extractCardSummary(btnMore: AccessibilityNodeInfo): String {
        var cardRoot: AccessibilityNodeInfo? = btnMore.parent
        var depth = 0
        while (cardRoot != null && depth < 5) {
            val texts = collectAllTexts(cardRoot)
            if (texts.size >= 2) {
                return texts.joinToString(" | ")
            }
            cardRoot = cardRoot.parent
            depth++
        }
        return ""
    }

    private fun openCardEditMenu(btnMore: AccessibilityNodeInfo) {
        clickNodeOrParent(btnMore)
        waitForScreenReady(
            screenName = "Контекстное меню карточки",
            maxAttempts = 8,
            intervalMs = 500L,
            check = {
                val allRoots = windows.mapNotNull { w -> w.root }.toMutableList()
                rootInActiveWindow?.let { r -> allRoots.add(r) }
                allRoots.any { r -> findNodeByText(r, "Редактировать", exact = false) != null }
            },
            onReady = { clickEditInPopupMenu(0) },
            onTimeout = {
                LogRepository.add("❌ Меню «Редактировать» не открылось")
                isRunning = false
            }
        )
    }

    private fun clickEditInPopupMenu(attempt: Int) {
        if (!isRunning) return
        val allRoots = windows.mapNotNull { it.root }.toMutableList()
        rootInActiveWindow?.let { allRoots.add(it) }
        for (r in allRoots) {
            val editBtn = findNodeByText(r, "Редактировать", exact = false)
            if (editBtn != null) {
                clickNodeOrParent(editBtn)
                LogRepository.add("✏️ Нажато «Редактировать»")
                waitForScreenReady(
                    screenName = "Экран редактирования тренировки",
                    maxAttempts = 10,
                    check = { root ->
                        findNodeById(root, "com.simplerun.app:id/cvTrainingImage") != null ||
                            findNodeByText(root, "Добавить фото", exact = false) != null
                    },
                    onReady = { clickAddPhotoCard(0) },
                    onTimeout = {
                        LogRepository.add("❌ Экран редактирования не открылся")
                        isRunning = false
                    }
                )
                return
            }
        }
        if (attempt < 4) {
            handler.postDelayed({ clickEditInPopupMenu(attempt + 1) }, 600)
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
            waitForScreenReady(
                screenName = "Выбор источника фото",
                maxAttempts = 8,
                intervalMs = 500L,
                check = {
                    val allRoots = windows.mapNotNull { w -> w.root }.toMutableList()
                    rootInActiveWindow?.let { r -> allRoots.add(r) }
                    allRoots.any { r -> findNodeByText(r, "Галерея", exact = false) != null }
                },
                onReady = { clickGallerySource(0) },
                onTimeout = { clickGallerySource(0) }
            )
        } else if (attempt < 4) {
            handler.postDelayed({ clickAddPhotoCard(attempt + 1) }, 700)
        } else {
            LogRepository.add("❌ Кнопка «Добавить фото» не найдена")
            isRunning = false
        }
    }

    private fun clickGallerySource(attempt: Int) {
        if (!isRunning) return
        val allRoots = windows.mapNotNull { it.root }.toMutableList()
        rootInActiveWindow?.let { allRoots.add(it) }
        for (r in allRoots) {
            val galleryBtn = findNodeByText(r, "Галерея", exact = false)
            if (galleryBtn != null) {
                clickNodeOrParent(galleryBtn)
                LogRepository.add("📁 Выбрана «Галерея»")
                handler.postDelayed({ selectFirstGalleryImage(0) }, 1600)
                return
            }
        }
        if (attempt < 4) {
            handler.postDelayed({ clickGallerySource(attempt + 1) }, 600)
        } else {
            LogRepository.add("❌ Пункт «Галерея» не найден")
            isRunning = false
        }
    }

    private fun selectFirstGalleryImage(attempt: Int) {
        if (!isRunning) return
        val dm = resources.displayMetrics
        val allRoots = windows.mapNotNull { it.root }.toMutableList()
        rootInActiveWindow?.let { allRoots.add(it) }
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
            clickNodeOrParent(candidateNode)
            tapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
            LogRepository.add("🖼️ Выбрана первая карта маршрута в галерее (x=${rect.centerX()}, y=${rect.centerY()})")
            handler.postDelayed({ confirmGallerySelection(0) }, 1300)
            return
        }
        if (attempt < 2) {
            handler.postDelayed({ selectFirstGalleryImage(attempt + 1) }, 800)
            return
        }
        val tapX = dm.widthPixels * 0.165f
        val tapY = dm.heightPixels * 0.44f
        LogRepository.add("🖼️ Тап по первой плитке галереи (x=${tapX.toInt()}, y=${tapY.toInt()})")
        tapAt(tapX, tapY)
        handler.postDelayed({ confirmGallerySelection(0) }, 1300)
    }

    private fun confirmGallerySelection(attempt: Int) {
        if (!isRunning) return
        val allRoots = windows.mapNotNull { it.root }.toMutableList()
        rootInActiveWindow?.let { allRoots.add(it) }
        val confirmWords = listOf("ГОТОВО", "Готово", "Добавить", "Выбрать", "DONE", "Done")
        for (r in allRoots) {
            for (word in confirmWords) {
                val nodes = findAllNodesByText(r, word, exact = false)
                for (n in nodes) {
                    val txt = n.text?.toString() ?: ""
                    if (txt.contains("Добавление фото", ignoreCase = true)) continue
                    clickNodeOrParent(n)
                    LogRepository.add("✅ Нажато «$txt» в галерее")
                    handler.postDelayed({ saveSimplaFinalWithPhoto(0) }, 1400)
                    return
                }
            }
        }
        if (attempt < 2) {
            handler.postDelayed({ confirmGallerySelection(attempt + 1) }, 800)
        } else {
            LogRepository.add("ℹ️ Кнопка «Готово» не потребовалась, перехожу к сохранению")
            saveSimplaFinalWithPhoto(0)
        }
    }

    private fun saveSimplaFinalWithPhoto(attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ saveSimplaFinalWithPhoto(attempt) })
        val saveBtn = findNodeById(root, "com.simplerun.app:id/save")
            ?: findNodeByText(root, "СОХРАНИТЬ", exact = false)
        if (saveBtn != null) {
            clickNodeOrParent(saveBtn)
            currentWorkout?.let { workout ->
                SyncedWorkoutsStore.markSynced(this, workout.id)
                LogRepository.add("🎉 Тренировка с картой успешно перенесена! (${workout.dateText} ${workout.startTime})")
            }
            handler.postDelayed({ runNextCycle() }, 2500)
        } else if (attempt < 4) {
            handler.postDelayed({ saveSimplaFinalWithPhoto(attempt + 1) }, 800)
        } else {
            LogRepository.add("❌ Не найдена финальная кнопка СОХРАНИТЬ")
            isRunning = false
        }
    }

    // ==================== ПАРСИНГ И ВСПОМОГАТЕЛЬНЫЕ МЕТОДЫ ====================
    private fun parseSamsungWorkoutDescription(desc: String): WorkoutData? {
        val distRegex = Regex("""(\d+[.,]\d+)\s*км""", RegexOption.IGNORE_CASE)
        val distMatch = distRegex.find(desc) ?: return null
        val distanceKm = distMatch.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        val timeRegex = Regex("""\b([01]?\d|2[0-3]):([0-5]\d)\b""")
        val timeMatch = timeRegex.find(desc) ?: return null
        val startTime = String.format(Locale.US, "%02d:%02d", timeMatch.groupValues[1].toInt(), timeMatch.groupValues[2].toInt())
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
            return ParsedDate(day, monthIdx, year, "$day ${match.groupValues[2]}")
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

    private fun setNodeText(node: AccessibilityNodeInfo, text: String) {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun tapAt(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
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
