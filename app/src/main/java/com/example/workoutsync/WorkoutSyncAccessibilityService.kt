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
import java.time.LocalDate
import java.util.Locale

class WorkoutSyncAccessibilityService : AccessibilityService() {

    companion object {
        var instance: WorkoutSyncAccessibilityService? = null
        private const val PKG_SAMSUNG_HEALTH = "com.sec.android.app.shealth"
        private const val PKG_SIMPLA = "com.simplerun.app"
    }

    data class WorkoutData(
        val id: String,
        val type: String,
        val distanceKm: Double,
        val date: LocalDate,
        val startHour: Int,
        val startMinute: Int,
        val durationHours: Int,
        val durationMinutes: Int,
        val durationSeconds: Int,
        val rawDescription: String
    )

    private val handler = Handler(Looper.getMainLooper())
    private var isRunning = false
    private var daysBack = 2
    private var currentWorkout: WorkoutData? = null
    private var retryCount = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        LogRepository.add("✅ Служба WorkoutSync подключена")
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        isRunning = false
        handler.removeCallbacksAndMessages(null)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !InspectorState.isEnabled) return
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            val source = event.source ?: return
            val rect = Rect()
            source.getBoundsInScreen(rect)
            LogRepository.add(
                "=== ЭЛЕМЕНТ ===\n" +
                    "pkg=${event.packageName}\n" +
                    "id=${source.viewIdResourceName}\n" +
                    "cls=${source.className}\n" +
                    "text=${source.text}\n" +
                    "desc=${source.contentDescription}\n" +
                    "bounds=$rect"
            )
        }
    }

    override fun onInterrupt() {
        isRunning = false
        handler.removeCallbacksAndMessages(null)
    }

    fun startSync(days: Int) {
        if (isRunning) {
            LogRepository.add("⚠️ Синхронизация уже запущена")
            return
        }
        daysBack = days
        isRunning = true
        retryCount = 0
        LogRepository.add("🚀 Старт переноса за последние $days дн.")
        startNextCycle()
    }

    fun stopSync() {
        isRunning = false
        currentWorkout = null
        handler.removeCallbacksAndMessages(null)
        LogRepository.add("🛑 Перенос остановлен пользователем")
    }
    private fun retry(action: () -> Unit, delayMs: Long = 1000L) {
        if (!isRunning) return
        retryCount++
        if (retryCount > 15) {
            LogRepository.add("❌ Превышено число попыток ожидания экрана. Остановка.")
            isRunning = false
            return
        }
        handler.postDelayed(action, delayMs)
    }

    private fun resetRetry() {
        retryCount = 0
    }

    // ==================== ЭТАП 1: SAMSUNG HEALTH ====================

    private fun startNextCycle() {
        if (!isRunning) return
        currentWorkout = null
        resetRetry()
        LogRepository.add("🔄 Новый цикл: открываю Samsung Health...")
        val launchIntent = packageManager.getLaunchIntentForPackage(PKG_SAMSUNG_HEALTH)
        if (launchIntent == null) {
            LogRepository.add("❌ Samsung Health не установлен")
            isRunning = false
            return
        }
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        startActivity(launchIntent)
        handler.postDelayed({ navigateToSamsungWorkouts() }, 2000)
    }

    private fun navigateToSamsungWorkouts() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ navigateToSamsungWorkouts() })

        val weeksTab = findNodeByText(root, "Недели", exact = true)
        if (weeksTab != null && weeksTab.isSelected) {
            resetRetry()
            handler.postDelayed({ scanSamsungWorkoutList(0) }, 1000)
            return
        }

        if (weeksTab != null) {
            clickNodeOrParent(weeksTab)
            LogRepository.add("📅 Переключено на вкладку «Недели»")
            resetRetry()
            handler.postDelayed({ scanSamsungWorkoutList(0) }, 1500)
            return
        }

        val workoutsHeader = findNodeByText(root, "Тренировки", exact = false)
            ?: findNodeByText(root, "Журнал тренировок", exact = false)
        if (workoutsHeader != null) {
            clickNodeOrParent(workoutsHeader)
            LogRepository.add("📋 Открыт список тренировок")
            resetRetry()
            handler.postDelayed({ navigateToSamsungWorkouts() }, 1200)
            return
        }

        val activityTab = findNodeByText(root, "Активность", exact = true)
            ?: findNodeByText(root, "Фитнес", exact = true)
        if (activityTab != null && !activityTab.isSelected) {
            clickNodeOrParent(activityTab)
            LogRepository.add("📂 Открыта верхняя вкладка «Активность»")
            resetRetry()
            handler.postDelayed({ navigateToSamsungWorkouts() }, 1200)
            return
        }

        retry({ navigateToSamsungWorkouts() }, 1000)
    }

    private fun scanSamsungWorkoutList(scrollAttempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ scanSamsungWorkoutList(scrollAttempt) })

        val minDate = LocalDate.now().minusDays((daysBack - 1).coerceAtLeast(0).toLong())
        val allNodes = collectAllNodes(root)
        var foundOutdated = false

        for (node in allNodes) {
            val desc = node.contentDescription?.toString() ?: continue
            val parsed = parseSamsungWorkoutDescription(desc) ?: continue

            if (parsed.date.isBefore(minDate)) {
                foundOutdated = true
                continue
            }

            if (SyncedWorkoutsStore.isSynced(this, parsed.id)) {
                continue
            }
            currentWorkout = parsed
            LogRepository.add(
                "🏃 Найдена новая тренировка: ${parsed.type}, ${parsed.distanceKm} км, " +
                    "${parsed.date.dayOfMonth} ${getRussianMonthGenitive(parsed.date.monthValue)} " +
                    String.format(Locale.US, "%02d:%02d", parsed.startHour, parsed.startMinute) +
                    ", длит. ${formatDurationShort(parsed)}"
            )
            clickNodeOrParent(node)
            resetRetry()
            handler.postDelayed({ clickSamsungShareButton(0) }, 1500)
            return
        }

        if (!foundOutdated && scrollAttempt < 6) {
            swipeUp()
            handler.postDelayed({ scanSamsungWorkoutList(scrollAttempt + 1) }, 1200)
        } else {
            LogRepository.add("🏁 Все тренировки за выбранный период (${daysBack} дн.) уже перенесены!")
            isRunning = false
        }
    }

    private fun clickSamsungShareButton(attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ clickSamsungShareButton(attempt) })

        val shareBtn = findNodeByText(root, "Поделиться", exact = false)
            ?: findNodeByDesc(root, "Поделиться", exact = false)
            ?: findNodeById(root, "com.sec.android.app.shealth:id/share")

        if (shareBtn != null) {
            clickNodeOrParent(shareBtn)
            LogRepository.add("📤 Нажата кнопка «Поделиться», жду открытия экрана экспорта...")
            resetRetry()
            handler.postDelayed({ waitForExportAndSelectMap(0) }, 700)
        } else if (attempt < 8) {
            handler.postDelayed({ clickSamsungShareButton(attempt + 1) }, 600)
        } else {
            LogRepository.add("❌ Не найдена кнопка «Поделиться» в Samsung Health")
            isRunning = false
        }
    }

    private fun waitForExportAndSelectMap(attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ waitForExportAndSelectMap(attempt) })

        val saveBtn = findNodeByText(root, "Сохранить", exact = false)
            ?: findNodeByDesc(root, "Сохранить", exact = false)
        val exportHeader = findNodeByText(root, "Поделиться", exact = true)
            ?: findNodeByDesc(root, "Поделиться", exact = true)

        if (saveBtn != null || exportHeader != null) {
            val mapTab = findNodeByText(root, "Карта/график", exact = false)
                ?: findNodeByDesc(root, "Карта/график", exact = false)
                ?: findNodeByText(root, "Карта", exact = false)
                ?: findNodeByDesc(root, "Карта", exact = false)

            if (mapTab != null) {
                val rect = Rect()
                mapTab.getBoundsInScreen(rect)
                clickNodeOrParent(mapTab)
                LogRepository.add("🗺️ Экран экспорта открыт. Сразу нажимаю вкладку карты (x=${rect.centerX()}, y=${rect.centerY()})")
            } else {
                val dm = resources.displayMetrics
                val x = dm.widthPixels * 0.68f
                val y = dm.heightPixels * 0.566f
                tapAt(x, y)
                LogRepository.add("🗺️ Экран экспорта открыт. Сразу тапаю по вкладке «Карта/график» (x=${x.toInt()}, y=${y.toInt()})")
            }
            handler.postDelayed({ waitForMapRenderAndSave(0) }, 1200)
        } else if (attempt < 15) {
            handler.postDelayed({ waitForExportAndSelectMap(attempt + 1) }, 400)
        } else {
            LogRepository.add("❌ Экран экспорта не открылся")
            isRunning = false
        }
    }

    private fun waitForMapRenderAndSave(attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ waitForMapRenderAndSave(attempt) })

        if (attempt < 2) {
            handler.postDelayed({ waitForMapRenderAndSave(attempt + 1) }, 750)
            return
        }

        val saveBtn = findNodeByText(root, "Сохранить", exact = false)
            ?: findNodeByDesc(root, "Сохранить", exact = false)

        if (saveBtn != null) {
            val rect = Rect()
            saveBtn.getBoundsInScreen(rect)
            clickNodeOrParent(saveBtn)
            LogRepository.add("💾 Нажимаю «Сохранить» (x=${rect.centerX()}, y=${rect.centerY()})")
            handler.postDelayed({ launchSimpla() }, 1800)
        } else {
            LogRepository.add("❌ Не найдена кнопка «Сохранить»")
            isRunning = false
        }
    }
    // ==================== ЭТАП 2: SIMPLA ====================

    private fun launchSimpla() {
        if (!isRunning) return
        resetRetry()
        LogRepository.add("📲 Запускаю Simpla...")
        val intent = packageManager.getLaunchIntentForPackage(PKG_SIMPLA)
        if (intent == null) {
            LogRepository.add("❌ Приложение Simpla не установлено")
            isRunning = false
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        startActivity(intent)
        handler.postDelayed({ ensureSimplaHomeScreen(1) }, 2200)
    }

    private fun ensureSimplaHomeScreen(attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ ensureSimplaHomeScreen(attempt) })

        val myDayTab = findNodeById(root, "com.simplerun.app:id/main_my_day_events")
            ?: findNodeByDesc(root, "Мой день", exact = true)

        if (myDayTab != null) {
            LogRepository.add("✅ Мы на главном экране Simpla (попытка $attempt)")
            clickNodeOrParent(myDayTab)
            LogRepository.add("📅 Открыта вкладка «Мой день»")
            handler.postDelayed({ clickSimplaPlusButton() }, 1200)
        } else if (attempt <= 6) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            handler.postDelayed({ ensureSimplaHomeScreen(attempt + 1) }, 1200)
        } else {
            LogRepository.add("❌ Не удалось вернуться на главный экран Simpla")
            isRunning = false
        }
    }

    private fun clickSimplaPlusButton() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ clickSimplaPlusButton() })

        val plusBtn = findNodeById(root, "com.simplerun.app:id/fabAdd")
            ?: findNodeById(root, "com.simplerun.app:id/add")
            ?: findNodeByDesc(root, "Добавить", exact = false)

        if (plusBtn != null) {
            clickNodeOrParent(plusBtn)
        } else {
            val dm = resources.displayMetrics
            tapAt(dm.widthPixels * 0.90f, dm.heightPixels * 0.86f)
        }
        LogRepository.add("➕ Нажата кнопка +")
        handler.postDelayed({ clickSimplaAddCompleted() }, 1000)
    }

    private fun clickSimplaAddCompleted() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ clickSimplaAddCompleted() })

        val addCompletedBtn = findNodeById(root, "com.simplerun.app:id/chAddCompleted")
            ?: findNodeByText(root, "Добавить выполненную", exact = false)

        if (addCompletedBtn != null) {
            clickNodeOrParent(addCompletedBtn)
            LogRepository.add("✍️ Выбрано «Добавить выполненную»")
            handler.postDelayed({ selectSimplaActivityTypeAndDate() }, 1200)
        } else {
            retry({ clickSimplaAddCompleted() }, 800)
        }
    }

    private fun selectSimplaActivityTypeAndDate() {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val root = rootInActiveWindow ?: return retry({ selectSimplaActivityTypeAndDate() })

        if (workout.type != "Бег") {
            val typeSpinner = findNodeById(root, "com.simplerun.app:id/spSportType")
                ?: findNodeByText(root, "Бег", exact = true)
            if (typeSpinner != null) {
                clickNodeOrParent(typeSpinner)
                handler.postDelayed({
                    val r2 = rootInActiveWindow
                    val targetType = if (workout.type == "Велосипед") "Велосипед" else "Ходьба"
                    val typeItem = r2?.let { findNodeByText(it, targetType, exact = false) }
                    if (typeItem != null) {
                        clickNodeOrParent(typeItem)
                    }
                    handler.postDelayed({ handleSimplaDateSelection() }, 800)
                }, 800)
                return
            }
        }

        handleSimplaDateSelection()
    }
    private fun handleSimplaDateSelection() {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val root = rootInActiveWindow ?: return retry({ handleSimplaDateSelection() })

        if (workout.date == LocalDate.now()) {
            LogRepository.add("📆 Тренировка за сегодня — дату менять не нужно")
            openSimplaStartTimePicker()
            return
        }

        val dateRow = findNodeById(root, "com.simplerun.app:id/llTrainingDate")
            ?: findNodeByText(root, "Дата", exact = false)

        if (dateRow != null) {
            clickNodeOrParent(dateRow)
            LogRepository.add("📆 Открыт выбор даты (${workout.date})")
            handler.postDelayed({ pickDateInCalendar() }, 1000)
        } else {
            openSimplaStartTimePicker()
        }
    }

    private fun pickDateInCalendar() {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val dayStr = workout.date.dayOfMonth.toString()

        for (r in getAllWindowRoots()) {
            val dayNode = findNodeByText(r, dayStr, exact = true)
            if (dayNode != null) {
                clickNodeOrParent(dayNode)
                handler.postDelayed({
                    for (rOk in getAllWindowRoots()) {
                        val okBtn = findNodeByText(rOk, "OK", exact = true)
                            ?: findNodeByText(rOk, "ОК", exact = true)
                        if (okBtn != null) {
                            clickNodeOrParent(okBtn)
                            break
                        }
                    }
                    handler.postDelayed({ openSimplaStartTimePicker() }, 800)
                }, 600)
                return
            }
        }
        openSimplaStartTimePicker()
    }

    private fun openSimplaStartTimePicker() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ openSimplaStartTimePicker() })

        val timeRow = findNodeById(root, "com.simplerun.app:id/llTrainingTime")
            ?: findNodeByText(root, "Время старта", exact = false)
            ?: findNodeByText(root, "Время начала", exact = false)

        if (timeRow != null) {
            clickNodeOrParent(timeRow)
            LogRepository.add("⏰ Открыт выбор времени старта")
            handler.postDelayed({ switchTimePickerToKeyboard(0) }, 1000)
        } else {
            LogRepository.add("⚠️ Не найдена строка времени старта, перехожу к длительности")
            openSimplaDurationPicker()
        }
    }

    private fun switchTimePickerToKeyboard(attempt: Int) {
        if (!isRunning) return
        val roots = getAllWindowRoots()

        val edits = mutableListOf<AccessibilityNodeInfo>()
        for (r in roots) {
            edits.addAll(findAllNodesByClass(r, "android.widget.EditText"))
        }

        if (edits.size >= 2) {
            enterStartTimeViaKeyboard(edits)
            return
        }

        for (r in roots) {
            val toggleBtn = findNodeById(r, "com.simplerun.app:id/material_timepicker_mode_button")
                ?: findNodeByDesc(r, "Переключить в режим ввода текста", exact = false)
                ?: findNodeByDesc(r, "клавиатур", exact = false)
            if (toggleBtn != null) {
                clickNodeOrParent(toggleBtn)
                handler.postDelayed({
                    val newEdits = mutableListOf<AccessibilityNodeInfo>()
                    for (r2 in getAllWindowRoots()) {
                        newEdits.addAll(findAllNodesByClass(r2, "android.widget.EditText"))
                    }
                    enterStartTimeViaKeyboard(newEdits)
                }, 800)
                return
            }
        }
        if (attempt < 4) {
            handler.postDelayed({ switchTimePickerToKeyboard(attempt + 1) }, 700)
        } else {
            confirmTimePickerOk()
        }
    }

    private fun enterStartTimeViaKeyboard(edits: List<AccessibilityNodeInfo>) {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val hourStr = String.format(Locale.US, "%02d", workout.startHour)
        val minStr = String.format(Locale.US, "%02d", workout.startMinute)

        if (edits.size >= 2) {
            val hourEdit = edits
            val minEdit = edits

            hourEdit.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            hourEdit.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            setNodeTextAndCommit(hourEdit, hourStr)
            LogRepository.add("⌨️ Ввод часов: $hourStr (OK)")

            handler.postDelayed({
                minEdit.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                minEdit.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                setNodeTextAndCommit(minEdit, minStr)
                LogRepository.add("⌨️ Ввод минут: $minStr (OK)")

                handler.postDelayed({ confirmTimePickerOk() }, 500)
            }, 400)
        } else {
            confirmTimePickerOk()
        }
    }

    private fun confirmTimePickerOk() {
        for (r in getAllWindowRoots()) {
            val okBtn = findNodeById(r, "com.simplerun.app:id/material_timepicker_ok_button")
                ?: findNodeByText(r, "OK", exact = true)
                ?: findNodeByText(r, "ОК", exact = true)
            if (okBtn != null) {
                clickNodeOrParent(okBtn)
                LogRepository.add("✅ Нажали OK в TimePicker")
                break
            }
        }
        handler.postDelayed({ openSimplaDurationPicker() }, 1000)
    }

    private fun openSimplaDurationPicker() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ openSimplaDurationPicker() })

        val durRow = findNodeById(root, "com.simplerun.app:id/llTrainingDuration")
            ?: findNodeByText(root, "Длительность", exact = false)

        if (durRow != null) {
            clickNodeOrParent(durRow)
            LogRepository.add("⏱️ Открыт выбор длительности (барабаны)")
            handler.postDelayed({ setDurationWheels() }, 1000)
        } else {
            openSimplaDistanceInput()
        }
    }

    private fun setDurationWheels() {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        LogRepository.add("⌨️ Ввожу длительность: ${workout.durationHours}ч ${workout.durationMinutes}м ${workout.durationSeconds}с")

        val pickers = mutableListOf<AccessibilityNodeInfo>()
        for (r in getAllWindowRoots()) {
            pickers.addAll(findAllNodesByClass(r, "android.widget.NumberPicker"))
        }

        if (pickers.size >= 3) {
            LogRepository.add("🔄 Выставляю Часы через прокрутку барабана (цель: ${workout.durationHours})")
            adjustNumberPicker(pickers, workout.durationHours, 0) {
                LogRepository.add("✅ Часы выставлены: ${workout.durationHours}")
                LogRepository.add("🔄 Выставляю Минуты через прокрутку барабана (цель: ${workout.durationMinutes})")
                adjustNumberPicker(pickers, workout.durationMinutes, 0) {
                    LogRepository.add("✅ Минуты выставлены: ${workout.durationMinutes}")
                    LogRepository.add("🔄 Выставляю Секунды через прокрутку барабана (цель: ${workout.durationSeconds})")
                    adjustNumberPicker(pickers, workout.durationSeconds, 0) {
                        LogRepository.add("✅ Секунды выставлены: ${workout.durationSeconds}")
                        confirmDurationOk()
                    }
                }
            }
        } else {
            confirmDurationOk()
        }
    }
    private fun adjustNumberPicker(
        picker: AccessibilityNodeInfo,
        target: Int,
        step: Int,
        onDone: () -> Unit
    ) {
        if (!isRunning) return
        picker.refresh()
        val currentVal = extractNumberFromPicker(picker)
        if (currentVal == target || step >= 60) {
            onDone()
            return
        }

        val action = if (currentVal == null || target > currentVal) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }

        val scrolled = picker.performAction(action)
        if (!scrolled) {
            val rect = Rect()
            picker.getBoundsInScreen(rect)
            val cx = rect.centerX().toFloat()
            if (currentVal == null || target > currentVal) {
                swipeVertical(cx, rect.bottom - 20f, rect.top + 20f, 180)
            } else {
                swipeVertical(cx, rect.top + 20f, rect.bottom - 20f, 180)
            }
        }

        handler.postDelayed({ adjustNumberPicker(picker, target, step + 1, onDone) }, 160)
    }

    private fun extractNumberFromPicker(picker: AccessibilityNodeInfo): Int? {
        for (i in 0 until picker.childCount) {
            val child = picker.getChild(i) ?: continue
            val txt = child.text?.toString()?.trim()
            if (!txt.isNullOrEmpty() && txt.all { it.isDigit() }) {
                return txt.toIntOrNull()
            }
        }
        return null
    }

    private fun confirmDurationOk() {
        for (r in getAllWindowRoots()) {
            val okBtn = findNodeByText(r, "OK", exact = true)
                ?: findNodeByText(r, "ОК", exact = true)
            if (okBtn != null) {
                clickNodeOrParent(okBtn)
                LogRepository.add("✅ Длительность сохранена")
                break
            }
        }
        handler.postDelayed({ openSimplaDistanceInput() }, 900)
    }

    private fun openSimplaDistanceInput() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ openSimplaDistanceInput() })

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
            LogRepository.add("📏 Нажата строка «Дистанция», жду поле ввода...")
            handler.postDelayed({ fillSimplaDistance(0) }, 1100)
        } else {
            LogRepository.add("❌ Не найдена строка «Дистанция»")
            isRunning = false
        }
    }
    private fun fillSimplaDistance(attempt: Int) {
        if (!isRunning) return
        val workout = currentWorkout ?: return

        val allEdits = mutableListOf<AccessibilityNodeInfo>()
        for (r in getAllWindowRoots()) {
            allEdits.addAll(findAllNodesByClass(r, "android.widget.EditText"))
        }

        val targetEdit = allEdits.firstOrNull { it.isFocused } ?: allEdits.lastOrNull()

        if (targetEdit != null) {
            targetEdit.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            targetEdit.performAction(AccessibilityNodeInfo.ACTION_FOCUS)

            val distStr = String.format(Locale.US, "%.2f", workout.distanceKm)
            setNodeTextAndCommit(targetEdit, distStr)
            LogRepository.add("⌨️ Введена дистанция: $distStr км")

            handler.postDelayed({
                for (r in getAllWindowRoots()) {
                    val okBtn = findNodeByText(r, "OK", exact = true)
                        ?: findNodeByText(r, "ОК", exact = true)
                    if (okBtn != null) {
                        clickNodeOrParent(okBtn)
                        LogRepository.add("✅ Нажато OK в окне дистанции")
                        break
                    }
                }
                handler.postDelayed({ saveSimplaInitialCard() }, 900)
            }, 600)
        } else if (attempt < 5) {
            handler.postDelayed({ fillSimplaDistance(attempt + 1) }, 700)
        } else {
            LogRepository.add("❌ Не удалось найти EditText для ввода дистанции")
            isRunning = false
        }
    }

    private fun saveSimplaInitialCard() {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ saveSimplaInitialCard() })

        val saveBtn = findNodeById(root, "com.simplerun.app:id/action_save")
            ?: findNodeById(root, "com.simplerun.app:id/menu_save")
            ?: findNodeByDesc(root, "Сохранить", exact = false)
            ?: findNodeByText(root, "Сохранить", exact = false)

        if (saveBtn != null) {
            clickNodeOrParent(saveBtn)
            LogRepository.add("💾 Карточка тренировки сохранена в ленте")
            handler.postDelayed({ findAndEditSavedSimplaCard(1) }, 1400)
        } else {
            LogRepository.add("❌ Не найдена кнопка сохранения тренировки в Simpla")
            isRunning = false
        }
    }

    // ==================== ЭТАП 3: ПОИСК ПО ВРЕМЕНИ СТАРТА И ДИСТАНЦИИ ====================

    private fun buildExpectedDistanceLabels(distanceKm: Double): List<String> {
        val rounded1 = Math.round(distanceKm * 10.0) / 10.0
        val dot1 = String.format(Locale.US, "%.1f", rounded1)
        val comma1 = dot1.replace('.', ',')
        val labels = mutableListOf("$dot1 км", "$comma1 км")

        if (dot1.endsWith(".0")) {
            val intPart = dot1.substringBefore(".")
            labels.add(0, "$intPart км")
        }
        return labels
    }

    private fun buildExpectedStartTimeLabels(hour: Int, minute: Int): List<String> {
        val padded = String.format(Locale.US, "%02d:%02d", hour, minute)
        val unpadded = String.format(Locale.US, "%d:%02d", hour, minute)
        return if (padded == unpadded) listOf(padded) else listOf(padded, unpadded)
    }
    private fun findAndEditSavedSimplaCard(scrollAttempt: Int) {
        if (!isRunning) return
        val workout = currentWorkout ?: return
        val root = rootInActiveWindow ?: return retry({ findAndEditSavedSimplaCard(scrollAttempt) })

        val distLabels = buildExpectedDistanceLabels(workout.distanceKm)
        val timeLabels = buildExpectedStartTimeLabels(workout.startHour, workout.startMinute)

        val allNodes = collectAllNodes(root)
        val checkedContainers = mutableSetOf<AccessibilityNodeInfo>()
        var matchedCardRoot: AccessibilityNodeInfo? = null

        for (node in allNodes) {
            val txt = node.text?.toString()?.trim() ?: continue
            val matchesDist = distLabels.any { txt.equals(it, ignoreCase = true) }
            if (!matchesDist) continue

            var container: AccessibilityNodeInfo? = node
            for (depth in 0..7) {
                val p = container?.parent ?: break
                container = p
                val moreBtn = findNodeById(container, "com.simplerun.app:id/btnMore")
                    ?: findNodeByDesc(container, "Ещё", exact = false)
                if (moreBtn != null) {
                    if (!checkedContainers.add(container)) break

                    val cardTexts = collectAllNodes(container)
                        .mapNotNull { it.text?.toString()?.trim() }

                    val hasStartTime = cardTexts.any { t ->
                        timeLabels.any { tl -> t == tl || t.contains(tl) }
                    }

                    if (hasStartTime) {
                        matchedCardRoot = container
                    }
                    break
                }
            }
            if (matchedCardRoot != null) break
        }

        if (matchedCardRoot != null) {
            LogRepository.add("🎯 Найдена карточка по совокупности параметров: время ${timeLabels.first()} + дистанция ${distLabels.first()}")
            val moreBtn = findNodeById(matchedCardRoot, "com.simplerun.app:id/btnMore")
                ?: findNodeByDesc(matchedCardRoot, "Ещё", exact = false)
            if (moreBtn != null) {
                clickNodeOrParent(moreBtn)
                handler.postDelayed({ clickEditInCardMenu() }, 800)
                return
            }
        }

        if (scrollAttempt <= 3) {
            LogRepository.add("🔽 Ищу карточку (${timeLabels.first()}, ${distLabels.first()}) — прокрутка $scrollAttempt/3...")
            swipeUp()
            handler.postDelayed({ findAndEditSavedSimplaCard(scrollAttempt + 1) }, 1100)
        } else {
            val fallbackMore = allNodes.firstOrNull {
                it.viewIdResourceName == "com.simplerun.app:id/btnMore"
            }
            if (fallbackMore != null) {
                LogRepository.add("⚠️ Открываю самую верхнюю карточку в ленте")
                clickNodeOrParent(fallbackMore)
                handler.postDelayed({ clickEditInCardMenu() }, 800)
            } else {
                LogRepository.add("❌ Не найдена карточка тренировки в ленте Simpla")
                isRunning = false
            }
        }
    }

    private fun clickEditInCardMenu() {
        if (!isRunning) return
        for (r in getAllWindowRoots()) {
            val editBtn = findNodeByText(r, "Редактировать", exact = false)
            if (editBtn != null) {
                clickNodeOrParent(editBtn)
                LogRepository.add("✏️ Нажато «Редактировать»")
                handler.postDelayed({ clickAddPhotoInSimpla(0) }, 1100)
                return
            }
        }
        LogRepository.add("❌ Не найден пункт «Редактировать»")
        isRunning = false
    }
    private fun clickAddPhotoInSimpla(attempt: Int) {
        if (!isRunning) return
        val root = rootInActiveWindow ?: return retry({ clickAddPhotoInSimpla(attempt) })

        val addPhotoBtn = findNodeByText(root, "Добавить фото", exact = false)
            ?: findNodeById(root, "com.simplerun.app:id/btnAddPhoto")
            ?: findNodeById(root, "com.simplerun.app:id/tvAddPhoto")

        if (addPhotoBtn != null) {
            clickNodeOrParent(addPhotoBtn)
            LogRepository.add("🖼️ Нажато «Добавить фото»")
            handler.postDelayed({ selectGalleryOption(0) }, 1000)
        } else if (attempt < 4) {
            swipeUp()
            handler.postDelayed({ clickAddPhotoInSimpla(attempt + 1) }, 900)
        } else {
            LogRepository.add("❌ Не найдена кнопка «Добавить фото»")
            isRunning = false
        }
    }

    private fun selectGalleryOption(attempt: Int) {
        if (!isRunning) return
        for (r in getAllWindowRoots()) {
            val galleryBtn = findNodeByText(r, "Галерея", exact = false)
                ?: findNodeByText(r, "Выбрать из галереи", exact = false)
            if (galleryBtn != null) {
                clickNodeOrParent(galleryBtn)
                LogRepository.add("📁 Выбрана «Галерея»")
                handler.postDelayed({ pickFirstImageInGallery(0) }, 1500)
                return
            }
        }
        if (attempt < 4) {
            handler.postDelayed({ selectGalleryOption(attempt + 1) }, 800)
        } else {
            LogRepository.add("❌ Пункт «Галерея» не найден")
            isRunning = false
        }
    }

    private fun pickFirstImageInGallery(attempt: Int) {
        if (!isRunning) return

        val dm = resources.displayMetrics
        val x = dm.widthPixels * 0.165f
        val y = dm.heightPixels * 0.47f
        tapAt(x, y)
        LogRepository.add("🖼️ Клик по первой фотографии в галерее (x=${x.toInt()}, y=${y.toInt()})")
        handler.postDelayed({ confirmGallerySelection(0) }, 1200)
    }

    private fun confirmGallerySelection(attempt: Int) {
        if (!isRunning) return
        for (r in getAllWindowRoots()) {
            val doneBtn = findNodeByText(r, "Готово", exact = false)
                ?: findNodeByDesc(r, "Готово", exact = false)
            if (doneBtn != null) {
                clickNodeOrParent(doneBtn)
                LogRepository.add("✅ Нажато «Готово» в галерее, жду экран предпросмотра в Simpla...")
                handler.postDelayed({ confirmSimplaPhotoPreview(0) }, 1500)
                return
            }
        }
        if (attempt < 4) {
            handler.postDelayed({ confirmGallerySelection(attempt + 1) }, 800)
        } else {
            confirmSimplaPhotoPreview(0)
        }
    }

    private fun confirmSimplaPhotoPreview(attempt: Int) {
        if (!isRunning) return
        val workout = currentWorkout ?: return

        for (r in getAllWindowRoots()) {
            val confirmBtn = findNodeByText(r, "Готово", exact = false)
                ?: findNodeByDesc(r, "Готово", exact = false)
                ?: findNodeById(r, "com.simplerun.app:id/action_save")
            if (confirmBtn != null) {
                clickNodeOrParent(confirmBtn)
                LogRepository.add("✅ Подтверждён предпросмотр фото в Simpla (кнопка «Готово» в правом верхнем углу)")
                finishCurrentWorkoutSync(workout)
                return
            }
        }

        if (attempt < 4) {
            handler.postDelayed({ confirmSimplaPhotoPreview(attempt + 1) }, 800)
        } else {
            finishCurrentWorkoutSync(workout)
        }
    }
    private fun finishCurrentWorkoutSync(workout: WorkoutData) {
        SyncedWorkoutsStore.markSynced(this, workout.id)
        val dateLabel = "${workout.date.dayOfMonth} ${getRussianMonthGenitive(workout.date.monthValue)} " +
            String.format(Locale.US, "%02d:%02d", workout.startHour, workout.startMinute)
        LogRepository.add("🎉 Тренировка с картой успешно перенесена! ($dateLabel)")

        handler.postDelayed({
            performGlobalAction(GLOBAL_ACTION_BACK)
            handler.postDelayed({
                LogRepository.add("✅ Simpla на главном экране")
                startNextCycle()
            }, 900)
        }, 900)
    }

    // ==================== ПАРСИНГ И УТИЛИТЫ ====================

    private fun parseSamsungWorkoutDescription(desc: String): WorkoutData? {
        val type = when {
            desc.contains("Ходьба", ignoreCase = true) -> "Ходьба"
            desc.contains("Бег", ignoreCase = true) -> "Бег"
            desc.contains("Велосипед", ignoreCase = true) -> "Велосипед"
            else -> return null
        }

        val distRegex = Regex("""(\d+[.,]\d+)\s*км""")
        val distMatch = distRegex.find(desc) ?: return null
        val distanceKm = distMatch.groupValues.replace(',', '.').toDoubleOrNull() ?: return null

        val dateRegex = Regex("""(\d{1,2})\s+(января|февраля|марта|апреля|мая|июня|июля|августа|сентября|октября|ноября|декабря)""", RegexOption.IGNORE_CASE)
        val dateMatch = dateRegex.find(desc) ?: return null
        val day = dateMatch.groupValues.toIntOrNull() ?: return null
        val month = parseRussianMonth(dateMatch.groupValues) ?: return null
        val now = LocalDate.now()
        val year = if (month > now.monthValue) now.year - 1 else now.year
        val date = runCatching { LocalDate.of(year, month, day) }.getOrNull() ?: return null

        val timeRegex = Regex("""(\d{1,2}):(\d{2})""")
        val allTimes = timeRegex.findAll(desc).toList()
        if (allTimes.isEmpty()) return null
        val startHour = allTimes.groupValues.toIntOrNull() ?: 12
        val startMinute = allTimes.groupValues.toIntOrNull() ?: 0

        var durH = 0
        var durM = 0
        var durS = 0
        val hmsRegex = Regex("""(\d+):(\d{2}):(\d{2})""")
        val hmsMatch = hmsRegex.find(desc)
        if (hmsMatch != null) {
            durH = hmsMatch.groupValues.toIntOrNull() ?: 0
            durM = hmsMatch.groupValues.toIntOrNull() ?: 0
            durS = hmsMatch.groupValues.toIntOrNull() ?: 0
        } else if (allTimes.size >= 2) {
            durM = allTimes.groupValues.toIntOrNull() ?: 0
            durS = allTimes.groupValues.toIntOrNull() ?: 0
        }

        val id = "${type}_${date}_${startHour}_${startMinute}_${String.format(Locale.US, "%.2f", distanceKm)}"
        return WorkoutData(
            id = id,
            type = type,
            distanceKm = distanceKm,
            date = date,
            startHour = startHour,
            startMinute = startMinute,
            durationHours = durH,
            durationMinutes = durM,
            durationSeconds = durS,
            rawDescription = desc
        )
    }

    private fun formatDurationShort(w: WorkoutData): String {
        return if (w.durationHours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", w.durationHours, w.durationMinutes, w.durationSeconds)
        } else {
            String.format(Locale.US, "%02d:%02d", w.durationMinutes, w.durationSeconds)
        }
    }

    private fun parseRussianMonth(name: String): Int? = when (name.lowercase(Locale.ROOT)) {
        "января" -> 1
        "февраля" -> 2
        "марта" -> 3
        "апреля" -> 4
        "мая" -> 5
        "июня" -> 6
        "июля" -> 7
        "августа" -> 8
        "сентября" -> 9
        "октября" -> 10
        "ноября" -> 11
        "декабря" -> 12
        else -> null
    }

    private fun getRussianMonthGenitive(month: Int): String = when (month) {
        1 -> "января"
        2 -> "февраля"
        3 -> "марта"
        4 -> "апреля"
        5 -> "мая"
        6 -> "июня"
        7 -> "июля"
        8 -> "августа"
        9 -> "сентября"
        10 -> "октября"
        11 -> "ноября"
        12 -> "декабря"
        else -> ""
    }

    private fun getAllWindowRoots(): List<AccessibilityNodeInfo> {
        val list = mutableListOf<AccessibilityNodeInfo>()
        windows?.forEach { w -> w.root?.let { list.add(it) } }
        rootInActiveWindow?.let { if (!list.contains(it)) list.add(it) }
        return list
    }

    private fun collectAllNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun traverse(node: AccessibilityNodeInfo?) {
            if (node == null) return
            result.add(node)
            for (i in 0 until node.childCount) {
                traverse(node.getChild(i))
            }
        }
        traverse(root)
        return result
    }

    private fun findNodeById(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? {
        return root.findAccessibilityNodeInfosByViewId(id)?.firstOrNull()
    }

    private fun findNodeByText(root: AccessibilityNodeInfo, text: String, exact: Boolean): AccessibilityNodeInfo? {
        val nodes = collectAllNodes(root)
        return nodes.firstOrNull {
            val t = it.text?.toString() ?: return@firstOrNull false
            if (exact) t.equals(text, ignoreCase = true) else t.contains(text, ignoreCase = true)
        }
    }

    private fun findNodeByDesc(root: AccessibilityNodeInfo, desc: String, exact: Boolean): AccessibilityNodeInfo? {
        val nodes = collectAllNodes(root)
        return nodes.firstOrNull {
            val d = it.contentDescription?.toString() ?: return@firstOrNull false
            if (exact) d.equals(desc, ignoreCase = true) else d.contains(desc, ignoreCase = true)
        }
    }

    private fun findAllNodesByClass(root: AccessibilityNodeInfo, className: String): List<AccessibilityNodeInfo> {
        return collectAllNodes(root).filter { it.className?.toString() == className }
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var curr: AccessibilityNodeInfo? = node
        while (curr != null) {
            if (curr.isClickable) {
                return curr.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            curr = curr.parent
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
    }

    private fun tapAt(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        dispatchGesture(gesture, null, null)
    }

    private fun swipeUp() {
        val dm = resources.displayMetrics
        val x = dm.widthPixels * 0.5f
        swipeVertical(x, dm.heightPixels * 0.72f, dm.heightPixels * 0.28f, 350)
    }

    private fun swipeVertical(x: Float, startY: Float, endY: Float, durationMs: Long) {
        val path = Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        dispatchGesture(gesture, null, null)
    }
}
