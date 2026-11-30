package com.example.workoutsync

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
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
                    val logMessage = """
                        |=== ЭЛЕМЕНТ ===
                        |package: ${source.packageName}
                        |class: ${source.className}
                        |viewId: ${source.viewIdResourceName ?: "null"}
                        |text: ${source.text ?: "null"}
                        |contentDescription: ${source.contentDescription ?: "null"}
                    """.trimMargin()
                    LogRepository.add(logMessage)
                }
            }
        }
    }

   // 🔧 NEW: дамп всего дерева активного окна в лог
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
    val rect = android.graphics.Rect()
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

    // Ограничиваем глубину, чтобы лог не взорвался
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
            processWorkout(workouts[0])
            return
        }

        val weekTile = rootNode.findAccessibilityNodeInfosByText("Тренировки на этой неделе")
        if (!weekTile.isNullOrEmpty()) {
            LogRepository.add("Нашли плашку 'Тренировки на этой неделе'. Нажимаем...")
            clickNodeAndRetry(weekTile[0], attempt)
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
            LogRepository.add("ОШИБКА: ничего не нашли — ни список тренировок, ни плашку 'Тренировки на этой неделе', ни вкладку 'Активность'. Включите инспектор и пришлите лог.")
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
            workoutType = parts[0]
            workoutDistance = parts[1].replace(" км", "").replace(",", ".")

            val timeStr = parts[2]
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
            shareBtn[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
            handler.postDelayed({ clickMapGraphTab(1) }, 3000)

        } else if (attempt <= 15) {
            LogRepository.add("Ждем появления кнопки 'Поделиться' ($attempt/15)")
            handler.postDelayed({ clickShareButton(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: Кнопка 'Поделиться' так и не появилась.")
            openSimpla()
        }
    }

    // 🔧 FIX: таймаут увеличен до 30 сек — экран предпросмотра Samsung Health грузится долго
    private fun clickMapGraphTab(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return

        val mapTab = rootNode.findAccessibilityNodeInfosByText("Карта/график")
            ?: rootNode.findAccessibilityNodeInfosByText("Карта")

        if (!mapTab.isNullOrEmpty()) {
            LogRepository.add("Нашли вкладку 'Карта'. Нажимаем...")
            var clickableNode: AccessibilityNodeInfo? = mapTab[0]
            while (clickableNode != null && !clickableNode.isClickable) {
                clickableNode = clickableNode.parent
            }
            if (clickableNode != null) clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            else mapTab[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)

            handler.postDelayed({ clickSaveImageButton(1) }, 2000)
        } else if (attempt <= 30) {
            if (attempt % 5 == 0) {
                LogRepository.add("Ждем появления вкладки 'Карта/график' ($attempt/30)")
            }
            handler.postDelayed({ clickMapGraphTab(attempt + 1) }, 1000)
        } else {
            LogRepository.add("Вкладка 'Карта' не найдена за 30 сек. Жмем 'Сохранить'.")
            clickSaveImageButton(1)
        }
    }

    // 🔧 FIX: таймаут увеличен до 20 сек
    private fun clickSaveImageButton(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return

        var success = false

        val saveBtnText = rootNode.findAccessibilityNodeInfosByText("Сохранить")
        if (!saveBtnText.isNullOrEmpty()) {
            for (node in saveBtnText) {
                success = performClickUpwards(node)
                if (success) break
            }
        }

        if (!success) {
            val saveBtnDesc = rootNode.findAccessibilityNodeInfosByText("Сохранить изображение")
            if (!saveBtnDesc.isNullOrEmpty()) {
                for (node in saveBtnDesc) {
                    success = performClickUpwards(node)
                    if (success) break
                }
            }
        }

        if (!success) {
            val cancelBtn = rootNode.findAccessibilityNodeInfosByText("Отмена")
            if (!cancelBtn.isNullOrEmpty()) {
                val parent = cancelBtn[0].parent
                if (parent != null) {
                    for (i in 0 until parent.childCount) {
                        val child = parent.getChild(i)
                        if (child != null && (child.text?.contains("Сохранить") == true || child.contentDescription?.contains("Сохранить") == true)) {
                            success = performClickUpwards(child)
                            if (success) break
                        }
                    }
                }
            }
        }

        if (success) {
            LogRepository.add("УСПЕХ! Нажали 'Сохранить'. Ждем 3 секунды...")
            handler.postDelayed({ openSimpla() }, 3000)
        } else if (attempt <= 20) {
            if (attempt % 5 == 0) {
                LogRepository.add("Ждем появления кнопки 'Сохранить' ($attempt/20)")
            }
            handler.postDelayed({ clickSaveImageButton(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: Кнопка 'Сохранить' так и не появилась. Идем в Simpla без фото.")
            openSimpla()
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
        return false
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

        val byText = rootNode.findAccessibilityNodeInfosByText("Мой день")
        if (!byText.isNullOrEmpty()) {
            LogRepository.add("Нашли 'Мой день' по тексту (${byText.size} шт). Нажимаем...")
            for (node in byText) {
                if (performClickUpwards(node)) {
                    LogRepository.add("Кликнули 'Мой день'. Ждем 2 сек...")
                    handler.postDelayed({ clickAddWorkoutButton(1) }, 2000)
                    return
                }
            }
            LogRepository.add("'Мой день' найден по тексту, но клик не удался — пробуем по contentDescription")
        }

        val byDesc = findByContentDescriptionContains(rootNode, "Мой день")
        if (byDesc != null) {
            LogRepository.add("Нашли 'Мой день' по contentDescription. Нажимаем...")
            if (performClickUpwards(byDesc)) {
                handler.postDelayed({ clickAddWorkoutButton(1) }, 2000)
                return
            }
        }

        if (attempt <= 10) {
            LogRepository.add("Ждем 'Мой день' ($attempt/10), пакет: ${rootNode.packageName}")
            handler.postDelayed({ clickMyDayTab(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: кнопка 'Мой день' не найдена. Включите инспектор, откройте Simpla, нажмите 'Мой день' и пришлите viewId/text/desc из лога — сделаю точный селектор.")
        }
    }

    private fun findByContentDescriptionContains(root: AccessibilityNodeInfo, query: String): AccessibilityNodeInfo? {
        val desc = root.contentDescription?.toString() ?: ""
        if (desc.contains(query, ignoreCase = true)) return root
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findByContentDescriptionContains(child, query)
            if (found != null) return found
        }
        return null
    }

    private fun clickAddWorkoutButton(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val btnMore = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/btnMore")

        if (!btnMore.isNullOrEmpty()) {
            LogRepository.add("Нашли btnMore. Нажимаем...")
            btnMore[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
            handler.postDelayed({ findAddCompleted(1) }, 1500)
        } else if (attempt <= 10) {
            LogRepository.add("Ждем btnMore на 'Мой день' ($attempt/10)")
            handler.postDelayed({ clickAddWorkoutButton(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: btnMore не найден на экране 'Мой день'. Включите инспектор и пришлите лог с этого экрана (нажмите ту самую кнопку '...'/'добавить', что вы нажимаете руками).")
        }
    }

    private fun findAddCompleted(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val chAdd = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/chAddCompleted")

        if (!chAdd.isNullOrEmpty()) {
            LogRepository.add("Нашли кнопку добавления. Нажимаем...")
            chAdd[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
            handler.postDelayed({ fillForm() }, 2000)
        } else if (attempt <= 5) {
            LogRepository.add("Ждем кнопку добавления в Simpla ($attempt/5)")
            handler.postDelayed({ findAddCompleted(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: Кнопка добавления (chAddCompleted) не найдена.")
        }
    }

    private fun fillForm() {
        val rootNode = rootInActiveWindow ?: return

        val fields = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/etValue")
        if (!fields.isNullOrEmpty()) {
            LogRepository.add("Нашли ${fields.size} полей etValue. Первое заполняем как дистанцию: $workoutDistance")
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutDistance) }
            fields[0].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } else {
            LogRepository.add("ОШИБКА: поля etValue не найдены — дистанция не введена")
        }

        val timeField = rootNode.findAccessibilityNodeInfosByText("Время")
        if (!timeField.isNullOrEmpty() && performClickUpwards(timeField[0])) {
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
                hourField[0].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, argsH)

                val argsM = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, workoutTimeMinutes) }
                minField[0].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, argsM)

                LogRepository.add("Ввели время: $workoutTimeHours:$workoutTimeMinutes")

                val okBtn = rootNode.findAccessibilityNodeInfosByViewId("android:id/button1")
                if (!okBtn.isNullOrEmpty()) okBtn[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
                else performGlobalAction(GLOBAL_ACTION_BACK)
            } else {
                LogRepository.add("ОШИБКА: поля времени (input_hour/input_minute) не найдены. Возможно, время вводится другим способом — пришлите лог инспектора с экрана выбора времени.")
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
            saveBtn[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
            LogRepository.add("Нажали СОХРАНИТЬ. Ждем возврата в список...")
            handler.postDelayed({ findCreatedWorkoutInList(1) }, 3000)
        } else if (attempt <= 5) {
            LogRepository.add("Ждем кнопку save ($attempt/5)")
            handler.postDelayed({ clickSaveAndReopen(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: кнопка save не найдена. Включите инспектор и пришлите лог с экрана редактирования тренировки.")
        }
    }

    private fun findCreatedWorkoutInList(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return

        val textNodes = rootNode.findAccessibilityNodeInfosByText(workoutDistance)
        if (!textNodes.isNullOrEmpty()) {
            var clickableNode: AccessibilityNodeInfo? = textNodes[0]
            while (clickableNode != null && !clickableNode.isClickable) {
                clickableNode = clickableNode.parent
            }
            if (clickableNode != null) {
                clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                LogRepository.add("Открыли тренировку на редактирование.")
                handler.postDelayed({ scrollAndFindPhoto(1) }, 2000)
                return
            }
        }

        if (attempt <= 10) {
            LogRepository.add("Ждем тренировку в списке по '$workoutDistance' ($attempt/10)")
            handler.postDelayed({ findCreatedWorkoutInList(attempt + 1) }, 1500)
        } else {
            LogRepository.add("ОШИБКА: созданная тренировка не найдена в списке по '$workoutDistance'. Возможно, Simpla отображает дистанцию в другом формате (например, '5,00' или '5.0 км'). Пришлите лог инспектора с этого экрана.")
        }
    }

    private fun scrollAndFindPhoto(attempt: Int) {
        val rootNode = rootInActiveWindow ?: return
        val photoBtn = rootNode.findAccessibilityNodeInfosByViewId("com.simplerun.app:id/cvTrainingImage")

        if (!photoBtn.isNullOrEmpty()) {
            LogRepository.add("Кнопка фото найдена! Нажимаем...")
            photoBtn[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
            LogRepository.add("ОТКРЫЛАСЬ ГАЛЕРЕЯ. ЖДУ ВАШ ЛОГ ИНСПЕКТОРА С ЭКРАНА ГАЛЕРЕИ!")
        } else if (attempt <= 8) {
            LogRepository.add("Кнопка фото не видна. Прокручиваем...")
            rootNode.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            handler.postDelayed({ scrollAndFindPhoto(attempt + 1) }, 1000)
        } else {
            LogRepository.add("ОШИБКА: кнопка фото (cvTrainingImage) не найдена после 8 прокруток. Включите инспектор и пришлите лог с экрана редактирования тренировки (низ экрана).")
        }
    }
}
