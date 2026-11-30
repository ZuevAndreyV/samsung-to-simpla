package com.example.workoutsync

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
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
import kotlin.math.roundToInt

class WorkoutSyncAccessibilityService : AccessibilityService() {

    companion object {
        private var instance: WorkoutSyncAccessibilityService? = null

        private const val PKG_SAMSUNG_HEALTH = "com.sec.android.app.shealth"
        private const val PKG_SIMPLA = "com.simplerun.app"

        fun triggerSync(daysPeriod: Int) {
            val service = instance
            if (service == null) {
                LogRepository.log("❌ Служба специальных возможностей не активна! Включите её в настройках.")
                return
            }
            service.startSyncCycle(daysPeriod)
        }
    }

    data class WorkoutData(
        val key: String,
        val type: String,
        val distanceKm: Double,
        val durationSec: Int,
        val startHour: Int,
        val startMinute: Int,
        val year: Int,
        val month: Int, // 0..11
        val dayOfMonth: Int,
        val isToday: Boolean
    )

    private val handler = Handler(Looper.getMainLooper())
    private var isRunning = false
    private var scanDaysPeriod = 2
    private var currentWorkout: WorkoutData? = null
    private val scrolledContainers = mutableListOf<String>()
    private var scrollAttempts = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        LogRepository.log("✅ Служба WorkoutSync подключена и готова к работе.")
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!LogRepository.isInspectorEnabled || event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            val src = event.source ?: return
            val bounds = Rect()
            src.getBoundsInScreen(bounds)
            val info = buildString {
                appendLine("=== ЭЛЕМЕНТ ===")
                appendLine("Пакет: ${src.packageName}")
                appendLine("Класс: ${src.className}")
                appendLine("ID: ${src.viewIdResourceName}")
                appendLine("Текст: ${src.text}")
                appendLine("Описание: ${src.contentDescription}")
                appendLine("Координаты: $bounds")
            }
            LogRepository.log(info)
        }
    }

    override fun onInterrupt() {
        isRunning = false
        LogRepository.log("⚠️ Служба прервана системой.")
    }

    fun startSyncCycle(daysPeriod: Int) {
        if (isRunning) {
            LogRepository.log("⚠️ Синхронизация уже выполняется.")
            return
        }
        scanDaysPeriod = daysPeriod.coerceIn(1, 30)
        isRunning = true
        currentWorkout = null
        scrollAttempts = 0
        LogRepository.log("🚀 Запуск цикла синхронизации за последние $scanDaysPeriod дн...")
        resetAppsAndLaunchSamsungHealth()
    }

    private fun stopWithError(msg: String) {
        isRunning = false
        LogRepository.log("❌ ОШИБКА: $msg")
    }

    private fun resetAppsAndLaunchSamsungHealth() {
        LogRepository.log("🔄 Открываем Samsung Health...")
        val intent = packageManager.getLaunchIntentForPackage(PKG_SAMSUNG_HEALTH)
        if (intent == null) {
            stopWithError("Приложение Samsung Health не найдено.")
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        startActivity(intent)

        handler.postDelayed({ openSamsungActivityTab() }, 2500)
    }

    private fun openSamsungActivityTab() {
        if (!isRunning) return
        val root = rootInActiveWindow
        if (root == null) {
            handler.postDelayed({ openSamsungActivityTab() }, 1000)
            return
        }

        val activityTab = findNodeByTextOrDesc(root, "Активность", exact = true)
            ?: findNodeByTextOrDesc(root, "Activity", exact = true)
        if (activityTab != null) {
            clickNodeOrParent(activityTab)
            LogRepository.log("📂 Перешли во вкладку «Активность».")
            handler.postDelayed({ openWorkoutsCardInSamsung() }, 1800)
        } else {
            openWorkoutsCardInSamsung()
        }
    }

    private fun openWorkoutsCardInSamsung() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return

        val weeklyCard = findNodeByTextOrDesc(root, "Тренировки на этой неделе", exact = false)
            ?: findNodeByTextOrDesc(root, "Workouts this week", exact = false)
            ?: findNodeByTextOrDesc(root, "Тренировки", exact = true)

        if (weeklyCard != null) {
            clickNodeOrParent(weeklyCard)
            LogRepository.log("📋 Открыли раздел тренировок в Samsung Health.")
            handler.postDelayed({ switchToWeeksTabAndScan() }, 2000)
        } else {
            swipeVertical(0.5f, 0.7f, 0.5f, 0.3f)
            handler.postDelayed({
                val r2 = rootInActiveWindow ?: return@postDelayed
                val card2 = findNodeByTextOrDesc(r2, "Тренировки", exact = false)
                if (card2 != null) {
                    clickNodeOrParent(card2)
                    handler.postDelayed({ switchToWeeksTabAndScan() }, 2000)
                } else {
                    stopWithError("Не удалось найти блок тренировок в Samsung Health.")
                }
            }, 1500)
        }
    }

    private fun switchToWeeksTabAndScan() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return

        val weeksTab = findNodeByTextOrDesc(root, "Недели", exact = true)
            ?: findNodeByTextOrDesc(root, "Weeks", exact = true)
        if (weeksTab != null && !weeksTab.isSelected) {
            clickNodeOrParent(weeksTab)
            LogRepository.log("📅 Переключились на вкладку «Недели».")
            handler.postDelayed({ scanWorkoutsList() }, 1800)
        } else {
            scanWorkoutsList()
        }
    }

    private fun scanWorkoutsList() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return

        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, allNodes)

        val workoutNodes = allNodes.filter {
            it.viewIdResourceName == "com.sec.android.app.shealth:id/workout_total_view" ||
                (it.contentDescription?.toString()?.contains("км") == true &&
                    it.contentDescription?.toString()?.contains(":") == true)
        }

        val cutoffCal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_YEAR, -(scanDaysPeriod - 1))
        }

        var reachedOlderThanPeriod = false

        for (node in workoutNodes) {
            val desc = node.contentDescription?.toString() ?: continue
            val parsed = parseWorkoutFromSamsungDesc(desc) ?: continue

            val wCal = Calendar.getInstance().apply {
                set(parsed.year, parsed.month, parsed.dayOfMonth, 0, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }

            if (wCal.before(cutoffCal)) {
                reachedOlderThanPeriod = true
                continue
            }

            if (SyncedWorkoutsStore.isSynced(this, parsed.key)) {
                LogRepository.log("⏭ Пропуск дубля: ${parsed.key}")
                continue
            }

            currentWorkout = parsed
            LogRepository.log("🎯 Найдена новая тренировка: ${parsed.type}, ${parsed.distanceKm} км, дата ${parsed.dayOfMonth}.${parsed.month + 1}.${parsed.year} в %02d:%02d".format(parsed.startHour, parsed.startMinute))
            clickNodeOrParent(node)
            handler.postDelayed({ clickShareInSamsungWorkout() }, 2000)
            return
        }

        if (!reachedOlderThanPeriod && scrollAttempts < 6) {
            scrollAttempts++
            LogRepository.log("⏬ Листаем список тренировок вниз (попытка $scrollAttempts)...")
            swipeVertical(0.5f, 0.78f, 0.5f, 0.25f)
            handler.postDelayed({ scanWorkoutsList() }, 1800)
        } else {
            isRunning = false
            LogRepository.log("🏁 Новых тренировок за последние $scanDaysPeriod дн. больше нет! Синхронизация завершена.")
        }
    }

    private fun parseWorkoutFromSamsungDesc(desc: String): WorkoutData? {
        val distRegex = Regex("""(\d+[.,]\d+)\s*км""", RegexOption.IGNORE_CASE)
        val distMatch = distRegex.find(desc) ?: return null
        val distanceKm = distMatch.groupValues[1].replace(",", ".").toDoubleOrNull() ?: return null

        val timeRegex = Regex("""(\d{1,2}):(\d{2})""")
        val timeMatches = timeRegex.findAll(desc).toList()
        if (timeMatches.isEmpty()) return null

        val startHour = timeMatches.first().groupValues[1].toIntOrNull() ?: 12
        val startMinute = timeMatches.first().groupValues[2].toIntOrNull() ?: 0

        var durationSec = 0
        val hmsRegex = Regex("""(\d{1,2}):(\d{2}):(\d{2})""")
        val hmsMatch = hmsRegex.find(desc)
        if (hmsMatch != null) {
            val h = hmsMatch.groupValues[1].toIntOrNull() ?: 0
            val m = hmsMatch.groupValues[2].toIntOrNull() ?: 0
            val s = hmsMatch.groupValues[3].toIntOrNull() ?: 0
            durationSec = h * 3600 + m * 60 + s
        } else if (timeMatches.size >= 2) {
            val m = timeMatches.last().groupValues[1].toIntOrNull() ?: 0
            val s = timeMatches.last().groupValues[2].toIntOrNull() ?: 0
            durationSec = m * 60 + s
        }
        if (durationSec <= 0) return null

        val type = when {
            desc.contains("Бег", ignoreCase = true) -> "Бег"
            desc.contains("Велосипед", ignoreCase = true) -> "Велосипед"
            else -> "Ходьба"
        }

        val cal = parseRussianDateFromSamsung(desc)
        val now = Calendar.getInstance()
        val isToday = cal.get(Calendar.YEAR) == now.get(Calendar.YEAR) &&
            cal.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)

        val key = String.format(
            Locale.US,
            "%04d-%02d-%02d_%02d:%02d_%.2f_%d",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
            startHour,
            startMinute,
            distanceKm,
            durationSec
        )

        return WorkoutData(
            key = key,
            type = type,
            distanceKm = distanceKm,
            durationSec = durationSec,
            startHour = startHour,
            startMinute = startMinute,
            year = cal.get(Calendar.YEAR),
            month = cal.get(Calendar.MONTH),
            dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
            isToday = isToday
        )
    }

    private fun parseRussianDateFromSamsung(desc: String): Calendar {
        val cal = Calendar.getInstance()
        if (desc.contains("Вчера", ignoreCase = true)) {
            cal.add(Calendar.DAY_OF_YEAR, -1)
            return cal
        }
        if (desc.contains("Сегодня", ignoreCase = true)) {
            return cal
        }

        val months = mapOf(
            "янв" to Calendar.JANUARY,
            "фев" to Calendar.FEBRUARY,
            "мар" to Calendar.MARCH,
            "апр" to Calendar.APRIL,
            "мая" to Calendar.MAY,
            "май" to Calendar.MAY,
            "июн" to Calendar.JUNE,
            "июл" to Calendar.JULY,
            "авг" to Calendar.AUGUST,
            "сен" to Calendar.SEPTEMBER,
            "окт" to Calendar.OCTOBER,
            "ноя" to Calendar.NOVEMBER,
            "дек" to Calendar.DECEMBER
        )

        val dateRegex = Regex("""(\d{1,2})\s+([а-яА-Я]{3,})""")
        val match = dateRegex.find(desc)
        if (match != null) {
            val day = match.groupValues[1].toIntOrNull()
            val monPrefix = match.groupValues[2].lowercase(Locale.getDefault()).take(3)
            val mon = months[monPrefix]
            if (day != null && mon != null) {
                val nowMonth = cal.get(Calendar.MONTH)
                if (mon > nowMonth + 1) {
                    cal.add(Calendar.YEAR, -1)
                }
                cal.set(Calendar.MONTH, mon)
                cal.set(Calendar.DAY_OF_MONTH, day)
            }
        }
        return cal
    }

    private fun clickShareInSamsungWorkout() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return

        val shareBtn = findNodeById(root, "com.sec.android.app.shealth:id/exercise_workout_result_share_button")
            ?: findNodeByTextOrDesc(root, "Поделиться", exact = false)

        if (shareBtn != null) {
            clickNodeOrParent(shareBtn)
            LogRepository.log("📤 Нажали «Поделиться» в карточке тренировки.")
            handler.postDelayed({ selectMapTabAndSaveImage() }, 2000)
        } else {
            stopWithError("Не найдена кнопка «Поделиться» в Samsung Health.")
        }
    }

    private fun selectMapTabAndSaveImage() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return

        val mapTab = findNodeByTextOrDesc(root, "Карта", exact = false)
            ?: findNodeByTextOrDesc(root, "Map", exact = false)
        if (mapTab != null) {
            clickNodeOrParent(mapTab)
            LogRepository.log("🗺 Выбрали вкладку «Карта/график».")
        }

        handler.postDelayed({
            val r2 = rootInActiveWindow
            val saveBtn = if (r2 != null) {
                findNodeByTextOrDesc(r2, "Сохранить", exact = false)
                    ?: findNodeByTextOrDesc(r2, "Загрузить", exact = false)
            } else null

            if (saveBtn != null) {
                clickNodeOrParent(saveBtn)
            } else {
                val cancelBtn = if (r2 != null) findNodeByTextOrDesc(r2, "Отмена", exact = false) else null
                if (cancelBtn != null) {
                    val b = Rect()
                    cancelBtn.getBoundsInScreen(b)
                    val dm = resources.displayMetrics
                    tapScreen(dm.widthPixels * 0.5f, b.centerY().toFloat())
                } else {
                    val dm = resources.displayMetrics
                    tapScreen(dm.widthPixels * 0.5f, dm.heightPixels * 0.92f)
                }
            }
            LogRepository.log("💾 Сохранили скриншот маршрута в галерею.")
            handler.postDelayed({ launchSimplaClean() }, 2200)
        }, 1500)
    }

    private fun launchSimplaClean() {
        if (!isRunning) return
        LogRepository.log("🏃 Запускаем Simpla...")
        val intent = packageManager.getLaunchIntentForPackage(PKG_SIMPLA)
        if (intent == null) {
            stopWithError("Приложение Simpla (com.simplerun.app) не найдено.")
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        startActivity(intent)

        handler.postDelayed({ openSimplaMyDayTab() }, 3000)
    }

    private fun openSimplaMyDayTab() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return

        val myDay = findNodeById(root, "com.simplerun.app:id/main_my_day_events")
            ?: findNodeByTextOrDesc(root, "Мой день", exact = false)

        if (myDay != null) {
            clickNodeOrParent(myDay)
            LogRepository.log("📆 Открыли вкладку «Мой день» в Simpla.")
            handler.postDelayed({ clickAddEventInSimpla() }, 1500)
        } else {
            clickAddEventInSimpla()
        }
    }

    private fun clickAddEventInSimpla() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return

        val addBtn = findNodeById(root, "com.simplerun.app:id/addEvent")
            ?: findNodeByTextOrDesc(root, "Добавить", exact = false)

        if (addBtn != null) {
            clickNodeOrParent(addBtn)
            LogRepository.log("➕ Нажали кнопку «+» в Simpla.")
            handler.postDelayed({ clickAddCompletedInSimpla() }, 1500)
        } else {
            stopWithError("Не найдена кнопка «+» (addEvent) в Simpla.")
        }
    }

    private fun clickAddCompletedInSimpla() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return

        val completedBtn = findNodeById(root, "com.simplerun.app:id/chAddCompleted")
            ?: findNodeByTextOrDesc(root, "Добавить выполненную", exact = false)

        if (completedBtn != null) {
            clickNodeOrParent(completedBtn)
            LogRepository.log("✍️ Выбрали «Добавить выполненную».")
            handler.postDelayed({ setWorkoutDateIfNeeded() }, 1800)
        } else {
            stopWithError("Не найдена кнопка «Добавить выполненную».")
        }
    }

    private fun setWorkoutDateIfNeeded() {
        if (!isRunning) return
        val workout = currentWorkout ?: return

        if (workout.isToday) {
            openStartTimePickerInSimpla()
            return
        }

        val root = rootInActiveWindow ?: return
        val dateRow = findNodeById(root, "com.simplerun.app:id/llTrainingDate")
            ?: findNodeByTextOrDesc(root, "Дата", exact = false)

        if (dateRow != null) {
            clickNodeOrParent(dateRow)
            LogRepository.log("📅 Открыли выбор даты тренировки (${workout.dayOfMonth}.${workout.month + 1}.${workout.year}).")
            handler.postDelayed({ pickDayInCalendarDialog(workout) }, 1500)
        } else {
            LogRepository.log("⚠️ Поле даты не найдено, продолжаем с текущей датой.")
            openStartTimePickerInSimpla()
        }
    }

    private fun pickDayInCalendarDialog(workout: WorkoutData) {
        if (!isRunning) return
        val now = Calendar.getInstance()
        val monthDiff = (now.get(Calendar.YEAR) - workout.year) * 12 + (now.get(Calendar.MONTH) - workout.month)

        if (monthDiff > 0) {
            stepCalendarMonthsBack(monthDiff) {
                selectDayNumberAndConfirm(workout.dayOfMonth)
            }
        } else {
            selectDayNumberAndConfirm(workout.dayOfMonth)
        }
    }

    private fun stepCalendarMonthsBack(remaining: Int, onDone: () -> Unit) {
        if (!isRunning) return
        if (remaining <= 0) {
            onDone()
            return
        }
        val root = rootInActiveWindow ?: return
        val prevBtn = findNodeById(root, "android:id/prev")
            ?: findNodeByTextOrDesc(root, "Предыдущий месяц", exact = false)
        if (prevBtn != null) {
            clickNodeOrParent(prevBtn)
            handler.postDelayed({ stepCalendarMonthsBack(remaining - 1, onDone) }, 700)
        } else {
            onDone()
        }
    }

    private fun selectDayNumberAndConfirm(day: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return
        val dayNode = findNodeByTextOrDesc(root, day.toString(), exact = true)
        if (dayNode != null) {
            clickNodeOrParent(dayNode)
            LogRepository.log("✅ Выбрали число $day в календаре.")
        }
        handler.postDelayed({
            val r2 = rootInActiveWindow
            val okBtn = if (r2 != null) findNodeByTextOrDesc(r2, "OK", exact = true) ?: findNodeByTextOrDesc(r2, "ОК", exact = true) else null
            if (okBtn != null) {
                clickNodeOrParent(okBtn)
            }
            handler.postDelayed({ openStartTimePickerInSimpla() }, 1200)
        }, 800)
    }

    private fun openStartTimePickerInSimpla() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return

        val timeRow = findNodeById(root, "com.simplerun.app:id/llTrainingTime")
            ?: findNodeByTextOrDesc(root, "Время", exact = false)

        if (timeRow != null) {
            clickNodeOrParent(timeRow)
            LogRepository.log("⏰ Открыли выбор времени начала.")
            handler.postDelayed({ enterStartTimeViaKeyboard() }, 1500)
        } else {
            stopWithError("Не найдено поле времени начала тренировки.")
        }
    }

    private fun enterStartTimeViaKeyboard() {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val root = rootInActiveWindow ?: return

        val toggleBtn = findNodeById(root, "android:id/toggle_mode")
        if (toggleBtn != null) {
            clickNodeOrParent(toggleBtn)
            handler.postDelayed({ fillTimeEditTexts(workout.startHour, workout.startMinute) }, 1000)
        } else {
            fillTimeEditTexts(workout.startHour, workout.startMinute)
        }
    }

    private fun fillTimeEditTexts(hour: Int, minute: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return

        val edits = mutableListOf<AccessibilityNodeInfo>()
        collectNodesByClass(root, "android.widget.EditText", edits)

        if (edits.size >= 2) {
            setNodeText(edits[0], String.format(Locale.US, "%02d", hour))
            setNodeText(edits[1], String.format(Locale.US, "%02d", minute))
            LogRepository.log("⌨️ Ввели время старта: %02d:%02d".format(hour, minute))
        }

        handler.postDelayed({
            val r2 = rootInActiveWindow
            val okBtn = if (r2 != null) findNodeByTextOrDesc(r2, "OK", exact = true) ?: findNodeByTextOrDesc(r2, "ОК", exact = true) else null
            if (okBtn != null) {
                clickNodeOrParent(okBtn)
            }
            handler.postDelayed({ openDurationPickerInSimpla() }, 1200)
        }, 800)
    }

    private fun openDurationPickerInSimpla() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return

        val durRow = findNodeById(root, "com.simplerun.app:id/llTrainingDuration")
            ?: findNodeByTextOrDesc(root, "Длительность", exact = false)

        if (durRow != null) {
            clickNodeOrParent(durRow)
            LogRepository.log("⏱ Открыли выбор длительности.")
            handler.postDelayed({ setDurationNumberPickers() }, 1500)
        } else {
            stopWithError("Не найдено поле длительности.")
        }
    }

    private fun setDurationNumberPickers() {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val root = rootInActiveWindow ?: return

        val hours = workout.durationSec / 3600
        val minutes = (workout.durationSec % 3600) / 60
        val seconds = workout.durationSec % 60

        val pickers = mutableListOf<AccessibilityNodeInfo>()
        collectNodesByClass(root, "android.widget.NumberPicker", pickers)
        pickers.sortBy {
            val r = Rect()
            it.getBoundsInScreen(r)
            r.left
        }

        if (pickers.size >= 3) {
            scrollPickerSteps(pickers[0], hours) {
                scrollPickerSteps(pickers[1], minutes) {
                    scrollPickerSteps(pickers[2], seconds) {
                        confirmDurationPicker()
                    }
                }
            }
        } else {
            confirmDurationPicker()
        }
    }

    private fun scrollPickerSteps(picker: AccessibilityNodeInfo, steps: Int, onDone: () -> Unit) {
        if (!isRunning) return
        if (steps <= 0) {
            onDone()
            return
        }
        picker.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        handler.postDelayed({ scrollPickerSteps(picker, steps - 1, onDone) }, 140)
    }

    private fun confirmDurationPicker() {
        if (!isRunning) return
        val root = rootInActiveWindow
        val okBtn = if (root != null) findNodeByTextOrDesc(root, "OK", exact = true) ?: findNodeByTextOrDesc(root, "ОК", exact = true) else null
        if (okBtn != null) {
            clickNodeOrParent(okBtn)
        }
        LogRepository.log("✅ Подтвердили длительность тренировки.")
        handler.postDelayed({ openDistanceFieldInSimpla() }, 1200)
    }

    private fun openDistanceFieldInSimpla() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return

        val distLabel = findNodeByTextOrDesc(root, "Дистанция", exact = false)
        if (distLabel != null) {
            val parent = distLabel.parent
            val valNode = if (parent != null) findNodeById(parent, "com.simplerun.app:id/tvFieldValue") else null
            if (valNode != null) {
                clickNodeOrParent(valNode)
            } else {
                clickNodeOrParent(distLabel)
            }
            LogRepository.log("📏 Открыли поле дистанции.")
            handler.postDelayed({ enterDistanceValue() }, 1200)
        } else {
            stopWithError("Не найдено поле «Дистанция, км».")
        }
    }

    private fun enterDistanceValue() {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val root = rootInActiveWindow ?: return

        val edits = mutableListOf<AccessibilityNodeInfo>()
        collectNodesByClass(root, "android.widget.EditText", edits)

        val formattedDist = String.format(Locale.US, "%.2f", workout.distanceKm)
        if (edits.isNotEmpty()) {
            setNodeText(edits[0], formattedDist)
            LogRepository.log("⌨️ Ввели дистанцию: $formattedDist км.")
        }

        handler.postDelayed({
            val r2 = rootInActiveWindow
            val okBtn = if (r2 != null) findNodeByTextOrDesc(r2, "OK", exact = true) ?: findNodeByTextOrDesc(r2, "ОК", exact = true) else null
            if (okBtn != null) {
                clickNodeOrParent(okBtn)
            }
            handler.postDelayed({ saveInitialWorkoutInSimpla() }, 1200)
        }, 800)
    }

    private fun saveInitialWorkoutInSimpla() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return

        val saveBtn = findNodeById(root, "com.simplerun.app:id/save")
            ?: findNodeByTextOrDesc(root, "СОХРАНИТЬ", exact = false)

        if (saveBtn != null) {
            clickNodeOrParent(saveBtn)
            LogRepository.log("💾 Сохранили черновик тренировки в Simpla.")
            handler.postDelayed({ prepareFeedForPhotoAttachment() }, 2500)
        } else {
            stopWithError("Не найдена кнопка «СОХРАНИТЬ» в Simpla.")
        }
    }

    private fun prepareFeedForPhotoAttachment() {
        if (!isRunning) return
        val workout = currentWorkout ?: return

        if (!workout.isToday) {
            val root = rootInActiveWindow
            if (root != null) {
                val dayNode = findDayInTopStrip(root, workout.dayOfMonth)
                if (dayNode != null) {
                    clickNodeOrParent(dayNode)
                    LogRepository.log("📅 Переключили верхнюю ленту Simpla на ${workout.dayOfMonth}-е число.")
                    handler.postDelayed({ findExactCardAndOpenMenu(0) }, 1500)
                    return
                }
            }
        }
        findExactCardAndOpenMenu(0)
    }

    private fun findDayInTopStrip(root: AccessibilityNodeInfo, dayOfMonth: Int): AccessibilityNodeInfo? {
        val dm = resources.displayMetrics
        val maxTopY = (dm.heightPixels * 0.28f).toInt()
        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, allNodes)

        val targetText = dayOfMonth.toString()
        for (node in allNodes) {
            if (node.text?.toString()?.trim() == targetText) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.top in 1 until maxTopY && r.width() > 10) {
                    return node
                }
            }
        }
        return null
    }

    private fun findExactCardAndOpenMenu(attempt: Int) {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val root = rootInActiveWindow ?: return

        val roundedDist = String.format(Locale.US, "%.1f", (workout.distanceKm * 10.0).roundToInt() / 10.0)
        val roundedDistComma = roundedDist.replace(".", ",")
        val mins = workout.durationSec / 60
        val secs = workout.durationSec % 60
        val durFormatted = String.format(Locale.US, "%d:%02d", mins, secs)

        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, allNodes)

        val moreButtons = allNodes.filter { it.viewIdResourceName == "com.simplerun.app:id/btnMore" }
        for (btn in moreButtons) {
            var container = btn.parent
            var depth = 0
            while (container != null && depth < 4) {
                val texts = mutableListOf<String>()
                collectAllTexts(container, texts)
                val joined = texts.joinToString(" ")
                val hasDist = joined.contains(roundedDist) || joined.contains(roundedDistComma)
                val hasDur = joined.contains(durFormatted)
                if (hasDist && hasDur) {
                    clickNodeOrParent(btn)
                    LogRepository.log("⋮ Нашли карточку ($roundedDist км, $durFormatted) и нажали меню.")
                    handler.postDelayed({ clickEditInPopupMenu() }, 1500)
                    return
                }
                container = container.parent
                depth++
            }
        }

        if (attempt < 5) {
            LogRepository.log("⏬ Прокручиваем список тренировок вниз (попытка ${attempt + 1})...")
            val listNode = findVerticalScrollableNode(root)
            if (listNode != null) {
                listNode.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            } else {
                swipeVertical(0.5f, 0.78f, 0.5f, 0.35f)
            }
            handler.postDelayed({ findExactCardAndOpenMenu(attempt + 1) }, 1600)
        } else {
            stopWithError("Не найдена карточка тренировки ($roundedDist км, $durFormatted) для добавления фото.")
        }
    }

    private fun findVerticalScrollableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val dm = resources.displayMetrics
        val minTop = (dm.heightPixels * 0.25f).toInt()
        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, allNodes)

        for (node in allNodes) {
            if (!node.isScrollable) continue
            val cls = node.className?.toString() ?: ""
            if (cls.contains("ViewPager") || cls.contains("HorizontalScrollView")) continue
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.top >= minTop && r.height() > dm.heightPixels * 0.35f) {
                return node
            }
        }
        return null
    }

    private fun clickEditInPopupMenu() {
        if (!isRunning) return
        val allWindows = windows
        for (win in allWindows) {
            val wRoot = win.root ?: continue
            val editItem = findNodeByTextOrDesc(wRoot, "Редактировать", exact = false)
                ?: findNodeByTextOrDesc(wRoot, "Edit", exact = false)
            if (editItem != null) {
                clickNodeOrParent(editItem)
                LogRepository.log("✏️ Нажали «Редактировать» во всплывающем меню.")
                handler.postDelayed({ clickAddPhotoInSimpla() }, 1800)
                return
            }
        }

        val root = rootInActiveWindow
        val editFallback = if (root != null) findNodeByTextOrDesc(root, "Редактировать", exact = false) else null
        if (editFallback != null) {
            clickNodeOrParent(editFallback)
            LogRepository.log("✏️ Нажали «Редактировать».")
            handler.postDelayed({ clickAddPhotoInSimpla() }, 1800)
        } else {
            stopWithError("Не найден пункт «Редактировать» в меню карточки.")
        }
    }

    private fun clickAddPhotoInSimpla() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return

        val photoBox = findNodeById(root, "com.simplerun.app:id/cvTrainingImage")
            ?: findNodeByTextOrDesc(root, "Добавить фото", exact = false)

        if (photoBox != null) {
            clickNodeOrParent(photoBox)
            LogRepository.log("🖼 Нажали «Добавить фото».")
            handler.postDelayed({ clickGallerySource() }, 1500)
        } else {
            stopWithError("Не найдена кнопка «Добавить фото».")
        }
    }

    private fun clickGallerySource() {
        if (!isRunning) return
        val allWindows = windows
        for (win in allWindows) {
            val wRoot = win.root ?: continue
            val galleryBtn = findNodeByTextOrDesc(wRoot, "Галерея", exact = false)
                ?: findNodeByTextOrDesc(wRoot, "Gallery", exact = false)
            if (galleryBtn != null) {
                clickNodeOrParent(galleryBtn)
                LogRepository.log("📁 Выбрали источник «Галерея».")
                handler.postDelayed({ selectFirstGalleryImage() }, 2200)
                return
            }
        }

        val root = rootInActiveWindow
        val galleryFallback = if (root != null) findNodeByTextOrDesc(root, "Галерея", exact = false) else null
        if (galleryFallback != null) {
            clickNodeOrParent(galleryFallback)
            LogRepository.log("📁 Выбрали источник «Галерея».")
            handler.postDelayed({ selectFirstGalleryImage() }, 2200)
        } else {
            stopWithError("Не найден пункт «Галерея» в окне выбора источника.")
        }
    }

    private fun selectFirstGalleryImage() {
        if (!isRunning) return
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels

        val allWindows = windows
        val candidates = mutableListOf<AccessibilityNodeInfo>()

        for (win in allWindows) {
            val wRoot = win.root ?: continue
            val nodes = mutableListOf<AccessibilityNodeInfo>()
            collectAllNodes(wRoot, nodes)
            for (n in nodes) {
                val r = Rect()
                n.getBoundsInScreen(r)
                val desc = n.contentDescription?.toString() ?: ""
                val id = n.viewIdResourceName ?: ""
                val cls = n.className?.toString() ?: ""

                val isSquareTile = r.width() in (screenW / 5)..(screenW / 2) &&
                    r.height() in (screenW / 5)..(screenW / 2) &&
                    r.top in (screenH * 0.25f).toInt()..(screenH * 0.65f).toInt()

                val isPhotoDesc = desc.contains("Фото", ignoreCase = true) ||
                    desc.contains("Снимок", ignoreCase = true) ||
                    desc.contains("Изображение", ignoreCase = true) ||
                    desc.contains("Photo", ignoreCase = true) ||
                    id.contains("icon_thumbnail", ignoreCase = true)

                if ((isSquareTile || isPhotoDesc) && !cls.contains("Button") && !cls.contains("TextView")) {
                    candidates.add(n)
                }
            }
        }

        val firstTile = candidates.minByOrNull {
            val r = Rect()
            it.getBoundsInScreen(r)
            r.top * 10000 + r.left
        }

        if (firstTile != null) {
            val r = Rect()
            firstTile.getBoundsInScreen(r)
            val clicked = clickNodeOrParent(firstTile)
            if (!clicked) {
                tapScreen(r.centerX().toFloat(), r.centerY().toFloat())
            }
            LogRepository.log("📸 Выбрали первую миниатюру в фотовыборщике ($r).")
        } else {
            // Точные координаты первой левой плитки системного Photo Picker (по скриншоту: ~16.5% по X, ~44% по Y)
            val tapX = screenW * 0.165f
            val tapY = screenH * 0.44f
            tapScreen(tapX, tapY)
            LogRepository.log("📸 Нажали по координатам первой фотографии (${tapX.toInt()}, ${tapY.toInt()}).")
        }

        handler.postDelayed({ confirmGallerySelection() }, 1800)
    }

    private fun confirmGallerySelection() {
        if (!isRunning) return
        val allWindows = windows
        for (win in allWindows) {
            val wRoot = win.root ?: continue
            val doneBtn = findNodeByTextOrDesc(wRoot, "Готово", exact = false)
                ?: findNodeByTextOrDesc(wRoot, "Добавить", exact = false)
                ?: findNodeByTextOrDesc(wRoot, "Выбрать", exact = false)
                ?: findNodeByTextOrDesc(wRoot, "Done", exact = false)
            if (doneBtn != null) {
                val r = Rect()
                doneBtn.getBoundsInScreen(r)
                // Игнорируем заголовок экрана «Добавление фото» вверху
                if (r.top > resources.displayMetrics.heightPixels * 0.25f) {
                    clickNodeOrParent(doneBtn)
                    LogRepository.log("✔️ Подтвердили выбор фото в галерее.")
                    handler.postDelayed({ finalSaveWorkoutWithPhoto() }, 2000)
                    return
                }
            }
        }

        // Если фотовыборщик закрылся автоматически сразу после нажатия на миниатюру — переходим к сохранению
        LogRepository.log("✔️ Переходим к финальному сохранению карточки.")
        handler.postDelayed({ finalSaveWorkoutWithPhoto() }, 1500)
    }

    private fun finalSaveWorkoutWithPhoto() {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val root = rootInActiveWindow ?: return

        val saveBtn = findNodeById(root, "com.simplerun.app:id/save")
            ?: findNodeByTextOrDesc(root, "СОХРАНИТЬ", exact = false)

        if (saveBtn != null) {
            clickNodeOrParent(saveBtn)
            SyncedWorkoutsStore.markSynced(this, workout.key)
            LogRepository.log("🎉 Тренировка с картой маршрута успешно сохранена! Записана в базу: ${workout.key}")
            isRunning = false
            handler.postDelayed({
                LogRepository.log("🔄 Запускаем поиск следующей тренировки за период...")
                startSyncCycle(scanDaysPeriod)
            }, 2500)
        } else {
            stopWithError("Не найдена финальная кнопка «СОХРАНИТЬ» после добавления фото.")
        }
    }

    private fun collectAllNodes(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        if (node == null) return
        out.add(node)
        for (i in 0 until node.childCount) {
            collectAllNodes(node.getChild(i), out)
        }
    }

    private fun collectAllTexts(node: AccessibilityNodeInfo?, out: MutableList<String>) {
        if (node == null) return
        node.text?.toString()?.let { if (it.isNotBlank()) out.add(it) }
        node.contentDescription?.toString()?.let { if (it.isNotBlank()) out.add(it) }
        for (i in 0 until node.childCount) {
            collectAllTexts(node.getChild(i), out)
        }
    }

    private fun collectNodesByClass(node: AccessibilityNodeInfo?, className: String, out: MutableList<AccessibilityNodeInfo>) {
        if (node == null) return
        if (node.className?.toString() == className) {
            out.add(node)
        }
        for (i in 0 until node.childCount) {
            collectNodesByClass(node.getChild(i), className, out)
        }
    }

    private fun findNodeById(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? {
        val list = root.findAccessibilityNodeInfosByViewId(id)
        return list?.firstOrNull()
    }

    private fun findNodeByTextOrDesc(root: AccessibilityNodeInfo, query: String, exact: Boolean): AccessibilityNodeInfo? {
        val all = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, all)
        for (n in all) {
            val t = n.text?.toString()?.trim() ?: ""
            val d = n.contentDescription?.toString()?.trim() ?: ""
            if (exact) {
                if (t.equals(query, ignoreCase = true) || d.equals(query, ignoreCase = true)) return n
            } else {
                if (t.contains(query, ignoreCase = true) || d.contains(query, ignoreCase = true)) return n
            }
        }
        return null
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo?): Boolean {
        var cur = node
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur.isClickable) {
                return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            cur = cur.parent
            depth++
        }
        return false
    }

    private fun setNodeText(node: AccessibilityNodeInfo, text: String) {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun tapScreen(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 80)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    private fun swipeVertical(x1Ratio: Float, y1Ratio: Float, x2Ratio: Float, y2Ratio: Float) {
        val dm = resources.displayMetrics
        val path = Path().apply {
            moveTo(dm.widthPixels * x1Ratio, dm.heightPixels * y1Ratio)
            lineTo(dm.widthPixels * x2Ratio, dm.heightPixels * y2Ratio)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 450)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }
}
