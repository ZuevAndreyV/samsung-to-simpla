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
        if (LogRepository.inspectorMode) {
            if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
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

    private fun waitForScreenReady(
        screenName: String,
        maxAttempts: Int = 12,
        intervalMs: Long = 600L,
        stabilizeDelayMs: Long = 500L,
        predicate: (AccessibilityNodeInfo) -> Boolean,
        onReady: () -> Unit,
        onTimeout: () -> Unit
    ) {
        fun check(attempt: Int) {
            if (!isRunning) return
            val root = rootInActiveWindow
            if (root != null && predicate(root)) {
                LogRepository.add("✅ Экран «$screenName» прогружен")
                handler.postDelayed({
                    if (isRunning) onReady()
                }, stabilizeDelayMs)
                return
            }
            if (attempt < maxAttempts) {
                handler.postDelayed({ check(attempt + 1) }, intervalMs)
            } else {
                LogRepository.add("⚠️ Таймаут ожидания экрана «$screenName»")
                onTimeout()
            }
        }
        check(1)
    }

    private fun runNextCycle() {
        if (!isRunning) return
        currentWorkout = null
        LogRepository.add("🔄 Новый цикл: открываю Samsung Health...")
        launchAppClean("com.sec.android.app.shealth")
        waitForScreenReady(
            screenName = "Главный экран Samsung Health",
            maxAttempts = 12,
            intervalMs = 600L,
            stabilizeDelayMs = 600L,
            predicate = { root ->
                root.packageName?.toString() == "com.sec.android.app.shealth" &&
                    collectAllTexts(root).isNotEmpty()
            },
            onReady = { openSamsungActivityTab(0) },
            onTimeout = { openSamsungActivityTab(0) }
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
            LogRepository.add("📂 Открыта верхняя вкладка Активность (по описанию)")
            handler.postDelayed({ openWorkoutsCard() }, 1400)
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
            LogRepository.add("📋 Открываю список тренировок...")
            waitForScreenReady(
                screenName = "Список тренировок Samsung Health",
                maxAttempts = 12,
                intervalMs = 600L,
                stabilizeDelayMs = 600L,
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
            waitForScreenReady(
                screenName = "Вкладка «Недели»",
                maxAttempts = 10,
                intervalMs = 500L,
                stabilizeDelayMs = 600L,
                predicate = { r ->
                    findAllNodesById(r, "com.sec.android.app.shealth:id/workout_total_view").isNotEmpty()
                },
                onReady = { switchToWeeksTabAndScan(0) },
                onTimeout = { switchToWeeksTabAndScan(0) }
            )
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
                screenName = "Детали тренировки Samsung Health",
                maxAttempts = 15,
                intervalMs = 600L,
                stabilizeDelayMs = 1200L,
                predicate = { r ->
                    val hasShareBtn = findNodeById(r, "com.sec.android.app.shealth:id/exercise_workout_result_share_button") != null ||
                        findNodeByDesc(r, "Поделиться") != null
                    val texts = collectAllTexts(r).joinToString(" ")
                    val hasLoadedMetrics = texts.contains("км", ignoreCase = true) ||
                        texts.contains("Темп", ignoreCase = true) ||
                        texts.contains("Скорость", ignoreCase = true) ||
                        texts.contains("Калории", ignoreCase = true)
                    hasShareBtn && hasLoadedMetrics
                },
                onReady = { clickSamsungShareButton(0) },
                onTimeout = { clickSamsungShareButton(0) }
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
        handler.postDelayed({ switchToWeeksTabAndScan(scrollAttempts + 1) }, 1400)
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
                screenName = "Окно выбора формата экспорта",
                maxAttempts = 12,
                intervalMs = 600L,
                stabilizeDelayMs = 800L,
                predicate = { r ->
                    findNodeByText(r, "Карта/график", exact = false) != null ||
                        findNodeByText(r, "Карта", exact = false) != null ||
                        findNodeByText(r, "Отмена", exact = true) != null
                },
                onReady = { switchToMapTabWithVerification(0) },
                onTimeout = { switchToMapTabWithVerification(0) }
            )
        } else if (attempt < 6) {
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
                LogRepository.add("🗺️ Вкладка «Карта/график» выбрана, жду прогрузки карты...")
                waitForMapPreviewAndSave(0)
                return
            }
            if (attempt < 5) {
                val rect = Rect()
                mapTab.getBoundsInScreen(rect)
                clickNodeOrParent(mapTab)
                if (!rect.isEmpty) {
                    tapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
                }
                LogRepository.add("🗺️ Нажимаю вкладку «Карта/график» (проверка ${attempt + 1}/5)...")
                handler.postDelayed({ switchToMapTabWithVerification(attempt + 1) }, 1300)
                return
            }
        } else if (attempt < 3) {
            val dm = resources.displayMetrics
            tapAt(dm.widthPixels * 0.65f, dm.heightPixels * 0.14f)
            LogRepository.add("🗺️ Тап по области вкладки «Карта/график» (попытка ${attempt + 1})...")
            handler.postDelayed({ switchToMapTabWithVerification(attempt + 1) }, 1300)
            return
        }
        LogRepository.add("⚠️ Перехожу к ожиданию и сохранению изображения карты")
        waitForMapPreviewAndSave(0)
    }

    private fun waitForMapPreviewAndSave(attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow
        val dm = resources.displayMetrics
        var hasPreviewImage = false
        if (root != null) {
            val allNodes = mutableListOf<AccessibilityNodeInfo>()
            collectAllNodes(root, allNodes)
            hasPreviewImage = allNodes.any { node ->
                val r = Rect()
                node.getBoundsInScreen(r)
                val cls = node.className?.toString() ?: ""
                (cls.contains("ImageView") || cls.contains("ViewGroup")) &&
                    r.width() > dm.widthPixels * 0.45 &&
                    r.height() > dm.heightPixels * 0.25 &&
                    r.top > dm.heightPixels * 0.15
            }
        }
        if (hasPreviewImage || attempt >= 4) {
            handler.postDelayed({ saveSamsungShareImage() }, 1200)
        } else {
            LogRepository.add("⏳ Ожидание отрисовки превью карты (${attempt + 1}/4)...")
            handler.postDelayed({ waitForMapPreviewAndSave(attempt + 1) }, 800)
        }
    }

    private fun saveSamsungShareImage() {
        if (!isRunning) return
        val root = rootInActiveWindow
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
        handler.postDelayed({ startSimplaEntry() }, 2400)
    }
    // ==================== ЭТАП 2: SIMPLA (СОЗДАНИЕ ЗАПИСИ) ====================
    private fun startSimplaEntry() {
        if (!isRunning) return
        LogRepository.add("📲 Запускаю Simpla...")
        launchAppClean("com.simplerun.app")
        waitForScreenReady(
            screenName = "Главный экран Simpla",
            maxAttempts = 14,
            intervalMs = 600L,
            stabilizeDelayMs = 600L,
            predicate = { root ->
                root.packageName?.toString() == "com.simplerun.app" &&
                    (findNodeById(root, "com.simplerun.app:id/main_my_day_events") != null ||
                        findNodeByText(root, "Мой день", exact = true) != null ||
                        findNodeById(root, "com.simplerun.app:id/addEvent") != null)
            },
            onReady = { openSimplaMyDay(0) },
            onTimeout = { openSimplaMyDay(0) }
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
            handler.postDelayed({ clickSimplaAddPlus(0) }, 1100)
        } else if (attempt < 5) {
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
            waitForScreenReady(
                screenName = "Меню добавления тренировки Simpla",
                maxAttempts = 10,
                intervalMs = 500L,
                stabilizeDelayMs = 400L,
                predicate = { r ->
                    findNodeById(r, "com.simplerun.app:id/chAddCompleted") != null ||
                        findNodeByText(r, "Добавить выполненную", exact = false) != null
                },
                onReady = { clickSimplaAddCompleted(0) },
                onTimeout = { clickSimplaAddCompleted(0) }
            )
        } else if (attempt < 5) {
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
                screenName = "Форма тренировки Simpla",
                maxAttempts = 12,
                intervalMs = 500L,
                stabilizeDelayMs = 500L,
                predicate = { r ->
                    findNodeById(r, "com.simplerun.app:id/llTrainingTime") != null ||
                        findNodeById(r, "com.simplerun.app:id/llTrainingDuration") != null ||
                        findNodeByText(r, "Длительность", exact = false) != null
                },
                onReady = { checkAndSetSimplaDate() },
                onTimeout = { checkAndSetSimplaDate() }
            )
        } else if (attempt < 5) {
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
            handler.postDelayed({ enterStartTimeInInputs(workout.startTime) }, 900)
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
                handler.postDelayed({ openSimplaDurationPicker() }, 1000)
            }, 600)
        } else {
            LogRepository.add("⚠️ Поля ввода времени не найдены, перехожу к длительности")
            val okBtn = findNodeByText(root, "OK", exact = true) ?: findNodeByText(root, "ОК", exact = true)
            if (okBtn != null) clickNodeOrParent(okBtn)
            handler.postDelayed({ openSimplaDurationPicker() }, 1000)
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
                maxAttempts = 10,
                intervalMs = 500L,
                stabilizeDelayMs = 400L,
                predicate = { r -> findAllNodesByClass(r, "android.widget.NumberPicker").size >= 3 },
                onReady = { setDurationPickersPrecisely() },
                onTimeout = { setDurationPickersPrecisely() }
            )
        } else {
            LogRepository.add("❌ Не найдено поле длительности")
            isRunning = false
        }
    }

    private fun setDurationPickersPrecisely() {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val root = rootInActiveWindow ?: return retry({ setDurationPickersPrecisely() })
        val pickers = findAllNodesByClass(root, "android.widget.NumberPicker")
        if (pickers.size >= 3) {
            LogRepository.add("🎯 Выставляю точную длительность: ${workout.hours}ч ${workout.minutes}м ${workout.seconds}с")
            setPickerToExactValue(pickers[0], workout.hours, "Часы") {
                setPickerToExactValue(pickers[1], workout.minutes, "Минуты") {
                    setPickerToExactValue(pickers[2], workout.seconds, "Секунды") {
                        handler.postDelayed({
                            val okBtn = rootInActiveWindow?.let {
                                findNodeByText(it, "OK", exact = true) ?: findNodeByText(it, "ОК", exact = true)
                            }
                            if (okBtn != null) clickNodeOrParent(okBtn)
                            LogRepository.add("✅ Длительность подтверждена (${workout.hours}ч ${workout.minutes}м ${workout.seconds}с)")
                            handler.postDelayed({ openSimplaDistanceInput() }, 1000)
                        }, 500)
                    }
                }
            }
        } else {
            LogRepository.add("❌ Барабаны длительности не найдены (${pickers.size})")
            isRunning = false
        }
    }

    private fun readCenterPickerValue(picker: AccessibilityNodeInfo): Int? {
        picker.refresh()
        val pickerRect = Rect()
        picker.getBoundsInScreen(pickerRect)
        val pickerCenterY = pickerRect.centerY()

        var bestValue: Int? = null
        var bestDistance = Int.MAX_VALUE

        val children = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(picker, children)
        for (node in children) {
            val txt = node.text?.toString()?.trim() ?: continue
            val num = txt.toIntOrNull() ?: continue
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.isEmpty) continue
            val dist = abs(r.centerY() - pickerCenterY)
            if (dist < bestDistance) {
                bestDistance = dist
                bestValue = num
            }
        }
        return bestValue
    }

    private fun tryDirectEditPickerValue(picker: AccessibilityNodeInfo, target: Int, label: String): Boolean {
        picker.refresh()
        val editNode = findNodeByClass(picker, "android.widget.EditText") ?: return false
        val formatted = String.format(Locale.US, "%02d", target)
        editNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, formatted)
        val setOk = editNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!setOk) return false
        picker.refresh()
        val verify = readCenterPickerValue(picker)
        if (verify == target) {
            LogRepository.add("⌨️ $label установлены прямым вводом: $formatted")
            return true
        }
        return false
    }

    private fun setPickerToExactValue(
        picker: AccessibilityNodeInfo,
        target: Int,
        label: String,
        onComplete: () -> Unit
    ) {
        if (!isRunning) return

        // 1. Сначала пробуем прямой ввод текста в центральное поле EditText барабана
        if (tryDirectEditPickerValue(picker, target, label)) {
            handler.postDelayed(onComplete, 250)
            return
        }

        // 2. Пошаговая прокрутка с контролем центрального значения после каждого шага (без инерционных проскоков)
        fun adjustStep(attempt: Int) {
            if (!isRunning) return
            val current = readCenterPickerValue(picker)
            if (current == target) {
                LogRepository.add("✔️ $label точно установлены: $target")
                handler.postDelayed(onComplete, 220)
                return
            }
            if (attempt >= 70) {
                LogRepository.add("⚠️ Достигнут лимит шагов для '$label' (текущее=$current, цель=$target)")
                handler.postDelayed(onComplete, 220)
                return
            }

            if (current == null) {
                if (attempt < target) {
                    picker.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    handler.postDelayed({ adjustStep(attempt + 1) }, 260)
                } else {
                    handler.postDelayed(onComplete, 220)
                }
                return
            }

            if (current < target) {
                picker.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            } else {
                picker.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            }
            handler.postDelayed({ adjustStep(attempt + 1) }, 260)
        }

        adjustStep(0)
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
            handler.postDelayed({ fillSimplaDistance() }, 1000)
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
                handler.postDelayed({ saveSimplaInitialCard() }, 1000)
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
            LogRepository.add("💾 Карточка тренировки сохранена, жду возврата в ленту...")
            waitForScreenReady(
                screenName = "Лента тренировок Simpla",
                maxAttempts = 14,
                intervalMs = 600L,
                stabilizeDelayMs = 800L,
                predicate = { r -> findAllNodesById(r, "com.simplerun.app:id/btnMore").isNotEmpty() },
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

        val moreButtons = findAllNodesById(root, "com.simplerun.app:id/btnMore")
        var fallbackByDistanceAndStart: AccessibilityNodeInfo? = null
        var fallbackByDistanceOnly: AccessibilityNodeInfo? = null

        for (btn in moreButtons) {
            var cardRoot: AccessibilityNodeInfo? = btn.parent
            var depth = 0
            while (cardRoot != null && depth < 6) {
                val texts = collectAllTexts(cardRoot)
                val joined = texts.joinToString(" | ")
                val hasDuration = durationVariants.any { joined.contains(it) }
                val hasDistance = joined.contains(roundedDist) ||
                    joined.contains(roundedDistComma) ||
                    joined.contains(exactDist) ||
                    joined.contains(exactDistComma)
                val hasStartTime = joined.contains(workout.startTime)

                if (hasDuration && hasDistance) {
                    LogRepository.add("🎯 Найдена нужная карточка ($roundedDist км, ${formatDuration(workout.hours, workout.minutes, workout.seconds)})")
                    clickNodeOrParent(btn)
                    handler.postDelayed({ clickEditInPopupMenu(0) }, 1100)
                    return
                }
                if (hasDistance && hasStartTime && fallbackByDistanceAndStart == null) {
                    fallbackByDistanceAndStart = btn
                }
                if (hasDistance && fallbackByDistanceOnly == null) {
                    fallbackByDistanceOnly = btn
                }
                cardRoot = cardRoot.parent
                depth++
            }
        }

        val fallbackBtn = fallbackByDistanceAndStart ?: fallbackByDistanceOnly
        if (fallbackBtn != null) {
            LogRepository.add("🎯 Найдена карточка по дистанции ($roundedDist км) и времени старта (${workout.startTime})")
            clickNodeOrParent(fallbackBtn)
            handler.postDelayed({ clickEditInPopupMenu(0) }, 1100)
            return
        }

        if (scrollAttempts < 5) {
            LogRepository.add("🔽 Ищу карточку в списке (прокрутка ${scrollAttempts + 1}/5)...")
            val scrollable = findVerticalScrollableNode(root)
            if (scrollable != null) {
                scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            } else {
                swipeVertical(0.5f, 0.78f, 0.35f)
            }
            handler.postDelayed({ findExactCardAndOpenMenu(scrollAttempts + 1) }, 1300)
        } else {
            LogRepository.add("❌ Карточка тренировки не найдена в ленте Simpla")
            isRunning = false
        }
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
                    screenName = "Редактирование тренировки Simpla",
                    maxAttempts = 12,
                    intervalMs = 500L,
                    stabilizeDelayMs = 600L,
                    predicate = { root ->
                        findNodeById(root, "com.simplerun.app:id/cvTrainingImage") != null ||
                            findNodeByText(root, "Добавить фото", exact = false) != null
                    },
                    onReady = { clickAddPhotoCard(0) },
                    onTimeout = { clickAddPhotoCard(0) }
                )
                return
            }
        }
        if (attempt < 4) {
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
            handler.postDelayed({ clickGallerySource(0) }, 1200)
        } else if (attempt < 4) {
            handler.postDelayed({ clickAddPhotoCard(attempt + 1) }, 800)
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
                waitForScreenReady(
                    screenName = "Системная галерея",
                    maxAttempts = 12,
                    intervalMs = 600L,
                    stabilizeDelayMs = 900L,
                    predicate = { root ->
                        root.packageName?.toString() != "com.simplerun.app" ||
                            collectAllTexts(root).any {
                                it.contains("Недавние", ignoreCase = true) ||
                                    it.contains("Фото", ignoreCase = true) ||
                                    it.contains("Галерея", ignoreCase = true)
                            }
                    },
                    onReady = { selectFirstGalleryImage(0) },
                    onTimeout = { selectFirstGalleryImage(0) }
                )
                return
            }
        }
        if (attempt < 4) {
            handler.postDelayed({ clickGallerySource(attempt + 1) }, 700)
        } else {
            LogRepository.add("❌ Пункт «Галерея» не найдена")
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
            handler.postDelayed({ confirmGallerySelection(0) }, 1400)
            return
        }
        val tapX = dm.widthPixels * 0.165f
        val tapY = dm.heightPixels * 0.44f
        LogRepository.add("🖼️ Тап по первой плитке галереи (x=${tapX.toInt()}, y=${tapY.toInt()})")
        tapAt(tapX, tapY)
        handler.postDelayed({ confirmGallerySelection(0) }, 1400)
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
                    handler.postDelayed({ saveSimplaFinalWithPhoto(0) }, 1500)
                    return
                }
            }
        }
        if (attempt < 2) {
            handler.postDelayed({ confirmGallerySelection(attempt + 1) }, 900)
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
        } else if (attempt < 5) {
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
        val (day, monthIdx, year, dateLabel) = parseRussianDateFromSamsung(desc)
        val type = when {
            desc.contains("Бег", ignoreCase = true) -> "Бег"
            desc.contains("Велосипед", ignoreCase = true) -> "Велосипед"
            else -> "Ходьба"
        }
        val uniqueId = "${year}-${monthIdx + 1}-${day}_${startTime}_${String.format(Locale.US, "%.2f", distanceKm)}"
        return WorkoutData(
            id = uniqueId,
            type = type,
            distanceKm = distanceKm,
            dateText = dateLabel,
            dayOfMonth = day,
            monthIndex = monthIdx,
            year = year,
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

    private fun parseRussianDateFromSamsung(desc: String): Quadruple<Int, Int, Int, String> {
        val cal = Calendar.getInstance()
        if (desc.contains("Сегодня", ignoreCase = true)) {
            return Quadruple(cal.get(Calendar.DAY_OF_MONTH), cal.get(Calendar.MONTH), cal.get(Calendar.YEAR), "Сегодня")
        }
        if (desc.contains("Вчера", ignoreCase = true)) {
            cal.add(Calendar.DAY_OF_YEAR, -1)
            return Quadruple(cal.get(Calendar.DAY_OF_MONTH), cal.get(Calendar.MONTH), cal.get(Calendar.YEAR), "Вчера")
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
            return Quadruple(day, monthIdx, year, "$day ${match.groupValues[2]}")
        }
        return Quadruple(cal.get(Calendar.DAY_OF_MONTH), cal.get(Calendar.MONTH), cal.get(Calendar.YEAR), "Сегодня")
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

    
