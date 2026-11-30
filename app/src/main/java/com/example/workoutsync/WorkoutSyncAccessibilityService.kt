package com.example.workoutsync

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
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
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs

class WorkoutSyncAccessibilityService : AccessibilityService() {

    companion object {
        const val SAMSUNG_HEALTH_PKG = "com.sec.android.app.shealth"
        const val SIMPLA_PKG = "com.simplarun.app"

        @Volatile
        private var instance: WorkoutSyncAccessibilityService? = null

        fun getInstance(): WorkoutSyncAccessibilityService? = instance

        fun startAutomation(): Boolean {
            val service = instance ?: return false
            service.startSync()
            return true
        }
    }

    enum class Step {
        IDLE,
        WAIT_SAMSUNG_HOME,
        OPEN_SAMSUNG_ACTIVITY,
        WAIT_SAMSUNG_ACTIVITY,
        OPEN_SAMSUNG_WORKOUTS,
        WAIT_WORKOUT_LIST,
        SCAN_WORKOUT_LIST,
        WAIT_WORKOUT_DETAILS,
        READ_WORKOUT_DETAILS,
        OPEN_SHARE_MENU,
        WAIT_SHARE_MENU,
        SAVE_IMAGE_TO_GALLERY,
        RETURN_TO_WORKOUT_LIST,
        OPEN_SIMPLA,
        WAIT_SIMPLA_HOME,
        SIMPLA_CLICK_PLUS,
        WAIT_SIMPLA_SPORT_MENU,
        SIMPLA_SELECT_SPORT,
        WAIT_SIMPLA_FORM,
        SIMPLA_FILL_FORM,
        SIMPLA_SAVE_WORKOUT,
        WAIT_SIMPLA_FEED_FOR_PHOTO,
        SIMPLA_OPEN_CREATED_WORKOUT,
        SIMPLA_OPEN_GALLERY,
        WAIT_GALLERY,
        GALLERY_PICK_LATEST_IMAGE,
        SIMPLA_CONFIRM_PHOTO,
        FINISHED
    }

    data class WorkoutData(
        val id: String,
        val sportType: String = "Бег",
        val dateStr: String = "",
        val startTimeStr: String = "09:00",
        val durationSec: Int = 0,
        val distanceKm: Double = 0.0,
        val hasMapImage: Boolean = false
    ) {
        fun formatDuration(): String {
            val h = durationSec / 3600
            val m = (durationSec % 3600) / 60
            val s = durationSec % 60
            return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
        }
    }

    data class ParsedDate(
        val day: Int,
        val monthIndex: Int,
        val year: Int,
        val label: String
    )

    private val handler = Handler(Looper.getMainLooper())
    private var currentStep = Step.IDLE
    private var stepAttempts = 0
    private var scrollAttempts = 0
    private var isExecuting = false

    private val workoutQueue = ArrayDeque<WorkoutData>()
    private var currentWorkout: WorkoutData? = null
    private val seenListSignatures = mutableSetOf<String>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        LogRepository.log("AccessibilityService подключен и готов к работе.")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        stopSync()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        stopSync()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (currentStep == Step.IDLE || currentStep == Step.FINISHED) return
        scheduleStep(350L)
    }

    override fun onInterrupt() {
        LogRepository.log("AccessibilityService прерван системой.")
    }

    fun startSync() {
        handler.removeCallbacksAndMessages(null)
        workoutQueue.clear()
        seenListSignatures.clear()
        currentWorkout = null
        stepAttempts = 0
        scrollAttempts = 0

        val days = SyncedWorkoutsStore.getScanDays(this)
        LogRepository.log("Запуск синхронизации тренировок за последние $days дн.")

        if (launchAppReliable(SAMSUNG_HEALTH_PKG)) {
            transitionTo(Step.WAIT_SAMSUNG_HOME, 1200L)
        } else {
            LogRepository.log("ОШИБКА: Не удалось запустить Samsung Health ($SAMSUNG_HEALTH_PKG).")
            currentStep = Step.IDLE
        }
    }

    fun stopSync() {
        handler.removeCallbacksAndMessages(null)
        currentStep = Step.IDLE
        isExecuting = false
        LogRepository.log("Синхронизация остановлена.")
    }

    private fun launchAppReliable(packageName: String): Boolean {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName) ?: return false
        launchIntent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        )
        return try {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getActivity(this, packageName.hashCode(), launchIntent, flags)
            pendingIntent.send()
            LogRepository.log("Отправлен PendingIntent на запуск $packageName")
            true
        } catch (e: Exception) {
            LogRepository.log("PendingIntent не сработал (${e.message}), пробую startActivity...")
            try {
                startActivity(launchIntent)
                true
            } catch (e2: Exception) {
                LogRepository.log("Ошибка startActivity для $packageName: ${e2.message}")
                false
            }
        }
    }

    private fun scheduleStep(delayMs: Long) {
        handler.removeCallbacks(stepRunnable)
        handler.postDelayed(stepRunnable, delayMs)
    }

    private val stepRunnable = Runnable {
        if (isExecuting || currentStep == Step.IDLE || currentStep == Step.FINISHED) return@Runnable
        isExecuting = true
        try {
            processCurrentStep()
        } catch (e: Exception) {
            LogRepository.log("Исключение на шаге $currentStep: ${e.message}")
        } finally {
            isExecuting = false
        }
    }

    private fun transitionTo(next: Step, delayMs: Long = 900L) {
        currentStep = next
        stepAttempts = 0
        LogRepository.log("Переход к шагу: $next")
        scheduleStep(delayMs)
    }

    private fun processCurrentStep() {
        val root = rootInActiveWindow
        if (root == null) {
            retryOrAbort("Активное окно недоступно", 700L)
            return
        }

        val activePkg = root.packageName?.toString().orEmpty()

        when (currentStep) {
            Step.WAIT_SAMSUNG_HOME -> {
                if (activePkg == SAMSUNG_HEALTH_PKG &&
                    (findNodeByDescription(root, "Активность") != null ||
                        findNodeByText(root, "Samsung Health") != null ||
                        findNodeByText(root, "Главная") != null)
                ) {
                    transitionTo(Step.OPEN_SAMSUNG_ACTIVITY, 500L)
                } else {
                    if (stepAttempts == 3) launchAppReliable(SAMSUNG_HEALTH_PKG)
                    retryOrAbort("Ожидание загрузки главного экрана Samsung Health...", 800L)
                }
            }

            Step.OPEN_SAMSUNG_ACTIVITY -> openSamsungActivityTab(root)

            Step.WAIT_SAMSUNG_ACTIVITY -> {
                if (findNodeByText(root, "Тренировки") != null ||
                    findNodeByText(root, "Все тренировки") != null ||
                    findNodeByText(root, "Журнал тренировок") != null ||
                    findNodeByText(root, "Активное время") != null
                ) {
                    transitionTo(Step.OPEN_SAMSUNG_WORKOUTS, 600L)
                } else {
                    retryOrAbort("Ожидание открытия раздела Активность...", 800L)
                }
            }

            Step.OPEN_SAMSUNG_WORKOUTS -> openWorkoutsCard(root)

            Step.WAIT_WORKOUT_LIST -> {
                val hasWorkouts = findNodeByText(root, "Все тренировки") != null ||
                    findNodeByText(root, "Журнал тренировок") != null ||
                    findNodeByText(root, "Ходьба") != null ||
                    findNodeByText(root, "Бег") != null ||
                    findNodeByText(root, "Велосипед") != null
                if (hasWorkouts) {
                    scrollAttempts = 0
                    transitionTo(Step.SCAN_WORKOUT_LIST, 700L)
                } else {
                    retryOrAbort("Ожидание прогрузки списка тренировок...", 800L)
                }
            }

            Step.SCAN_WORKOUT_LIST -> scanWorkoutList(root)

            Step.WAIT_WORKOUT_DETAILS -> {
                val texts = mutableListOf<String>()
                collectTexts(root, texts)
                val loaded = texts.any { it.contains("км", ignoreCase = true) || it.contains("ккал", ignoreCase = true) } &&
                    (findNodeByDescription(root, "Поделиться") != null || findNodeByText(root, "Поделиться") != null)
                if (loaded) {
                    transitionTo(Step.READ_WORKOUT_DETAILS, 700L)
                } else {
                    retryOrAbort("Ожидание полной прогрузки карточки тренировки...", 800L)
                }
            }

            Step.READ_WORKOUT_DETAILS -> readWorkoutDetails(root)
            Step.OPEN_SHARE_MENU -> openShareMenu(root)

            Step.WAIT_SHARE_MENU -> {
                val ready = findNodeByText(root, "Сохранить") != null ||
                    findNodeByText(root, "Сохранить изображение") != null ||
                    findNodeByText(root, "Поделиться изображением") != null ||
                    findNodeByText(root, "Карта") != null
                if (ready) {
                    transitionTo(Step.SAVE_IMAGE_TO_GALLERY, 900L)
                } else {
                    retryOrAbort("Ожидание генерации превью карты в меню Поделиться...", 900L)
                }
            }

            Step.SAVE_IMAGE_TO_GALLERY -> saveImageToGallery(root)
            Step.RETURN_TO_WORKOUT_LIST -> returnToWorkoutList(root)

            Step.OPEN_SIMPLA -> openSimplaApp()

            Step.WAIT_SIMPLA_HOME -> {
                if (activePkg == SIMPLA_PKG) {
                    transitionTo(Step.SIMPLA_CLICK_PLUS, 700L)
                } else {
                    if (stepAttempts == 3) launchAppReliable(SIMPLA_PKG)
                    retryOrAbort("Ожидание открытия окна Simpla...", 800L)
                }
            }

            Step.SIMPLA_CLICK_PLUS -> simplaClickPlus(root)

            Step.WAIT_SIMPLA_SPORT_MENU -> {
                if (findNodeByText(root, "Вручную") != null ||
                    findNodeByText(root, "Бег") != null ||
                    findNodeByText(root, "Ходьба") != null ||
                    findNodeByText(root, "Добавить тренировку") != null
                ) {
                    transitionTo(Step.SIMPLA_SELECT_SPORT, 500L)
                } else {
                    retryOrAbort("Ожидание меню выбора вида тренировки в Simpla...", 700L)
                }
            }

            Step.SIMPLA_SELECT_SPORT -> simplaSelectSport(root)

            Step.WAIT_SIMPLA_FORM -> {
                val editNodes = mutableListOf<AccessibilityNodeInfo>()
                collectEditTexts(root, editNodes)
                val pickers = mutableListOf<AccessibilityNodeInfo>()
                collectNumberPickers(root, pickers)
                if (editNodes.isNotEmpty() || pickers.isNotEmpty() || findNodeByText(root, "Сохранить") != null) {
                    transitionTo(Step.SIMPLA_FILL_FORM, 600L)
                } else {
                    retryOrAbort("Ожидание прогрузки формы тренировки в Simpla...", 800L)
                }
            }

            Step.SIMPLA_FILL_FORM -> simplaFillForm(root)
            Step.SIMPLA_SAVE_WORKOUT -> simplaSaveWorkout(root)

            Step.WAIT_SIMPLA_FEED_FOR_PHOTO -> {
                val workout = currentWorkout
                if (workout != null) {
                    val distStr = String.format(Locale.US, "%.2f", workout.distanceKm).replace(".", ",")
                    val distDot = String.format(Locale.US, "%.2f", workout.distanceKm)
                    val feedReady = findNodeByText(root, distStr) != null ||
                        findNodeByText(root, distDot) != null ||
                        findNodeByText(root, workout.sportType) != null
                    if (feedReady) {
                        transitionTo(Step.SIMPLA_OPEN_CREATED_WORKOUT, 800L)
                    } else {
                        retryOrAbort("Ожидание появления созданной тренировки в ленте Simpla...", 900L)
                    }
                } else {
                    finishOrNextInQueue()
                }
            }

            Step.SIMPLA_OPEN_CREATED_WORKOUT -> simplaOpenCreatedWorkout(root)
            Step.SIMPLA_OPEN_GALLERY -> simplaOpenGallery(root)

            Step.WAIT_GALLERY -> {
                val allNodes = mutableListOf<AccessibilityNodeInfo>()
                collectAllNodes(root, allNodes)
                val hasImages = allNodes.any {
                    it.className?.toString()?.contains("ImageView") == true && it.boundsInScreenCompat().width() > 140
                }
                if (hasImages || findNodeByText(root, "Галерея") != null || findNodeByText(root, "Фото") != null) {
                    transitionTo(Step.GALLERY_PICK_LATEST_IMAGE, 700L)
                } else {
                    retryOrAbort("Ожидание открытия системной галереи...", 800L)
                }
            }

            Step.GALLERY_PICK_LATEST_IMAGE -> galleryPickLatestImage(root)
            Step.SIMPLA_CONFIRM_PHOTO -> simplaConfirmPhoto(root)
            else -> {}
        }
    }

    private fun openSamsungActivityTab(root: AccessibilityNodeInfo) {
        val screenHeight = resources.displayMetrics.heightPixels
        val topMinY = (screenHeight * 0.10f).toInt()
        val topMaxY = (screenHeight * 0.26f).toInt()

        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, allNodes)

        // 1. Поиск кнопки с desc="Активность" строго в верхней полосе экрана (по данным инспектора: Rect(201, 300 - 370, 424))
        val activityKeywords = listOf("Активность", "Тренировки", "Activity", "Exercise")
        val topActivityNode = allNodes.firstOrNull { node ->
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val isInTopBar = rect.top >= topMinY && rect.bottom <= topMaxY && rect.width() > 20 && rect.height() > 20
            if (!isInTopBar) return@firstOrNull false

            val text = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            activityKeywords.any { kw ->
                text.equals(kw, ignoreCase = true) || desc.contains(kw, ignoreCase = true)
            }
        }

        if (topActivityNode != null) {
            LogRepository.log("Найдена верхняя вкладка Активность по описанию.")
            clickNodeOrParent(topActivityNode)
            transitionTo(Step.WAIT_SAMSUNG_ACTIVITY, 1100L)
            return
        }

        // 2. Резерв: вторая кликабельная иконка слева в верхней полосе
        val topBarIcons = allNodes.filter { node ->
            if (!node.isClickable) return@filter false
            val rect = Rect()
            node.getBoundsInScreen(rect)
            rect.top >= topMinY &&
                rect.bottom <= topMaxY &&
                rect.width() in 60..260 &&
                rect.height() in 60..260
        }.sortedBy { it.boundsInScreenCompat().left }

        if (topBarIcons.size >= 2) {
            val secondIcon = topBarIcons[1]
            val rect = secondIcon.boundsInScreenCompat()
            LogRepository.log("Нажатие на 2-ю иконку верхней панели (Активность): x=${rect.centerX()}, y=${rect.centerY()}")
            clickNodeOrParent(secondIcon)
            transitionTo(Step.WAIT_SAMSUNG_ACTIVITY, 1100L)
            return
        }

        if (findNodeByText(root, "Тренировки") != null || findNodeByText(root, "Все тренировки") != null) {
            transitionTo(Step.OPEN_SAMSUNG_WORKOUTS, 500L)
        } else {
            retryOrAbort("Верхняя кнопка Активность не найдена", 800L)
        }
    }

    private fun openWorkoutsCard(root: AccessibilityNodeInfo) {
        val workoutsBtn = findNodeByText(root, "Все тренировки")
            ?: findNodeByText(root, "Журнал тренировок")
            ?: findNodeByText(root, "Тренировки")
        if (workoutsBtn != null) {
            clickNodeOrParent(workoutsBtn)
            transitionTo(Step.WAIT_WORKOUT_LIST, 1200L)
        } else {
            if (stepAttempts < 4) {
                stepAttempts++
                performScrollDown(root)
                scheduleStep(900L)
            } else {
                transitionTo(Step.SCAN_WORKOUT_LIST, 700L)
            }
        }
    }

    private fun scanWorkoutList(root: AccessibilityNodeInfo) {
        val daysLimit = SyncedWorkoutsStore.getScanDays(this)
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, nodes)

        val candidates = nodes.filter { node ->
            val text = node.text?.toString()?.trim().orEmpty()
            text.matches(Regex(".*\d{1,2}:\d{2}.*")) ||
                text.contains("км", ignoreCase = true) ||
                text.contains("Ходьба", ignoreCase = true) ||
                text.contains("Бег", ignoreCase = true) ||
                text.contains("Велосипед", ignoreCase = true)
        }

        for (node in candidates) {
            val container = findClickableAncestor(node) ?: continue
            val groupTexts = mutableListOf<String>()
            collectTexts(container, groupTexts)
            if (groupTexts.size < 2) continue

            val signature = groupTexts.joinToString("|")
            if (seenListSignatures.contains(signature)) continue
            seenListSignatures.add(signature)

            val parsedDate = extractDateFromTexts(groupTexts)
            if (parsedDate != null && !isWithinDays(parsedDate, daysLimit)) {
                LogRepository.log("Достигнута граница периода ($daysLimit дн.): $parsedDate. Завершение сканирования.")
                startProcessingQueue()
                return
            }

            if (SyncedWorkoutsStore.isSynced(this, signature)) {
                LogRepository.log("Пропуск уже перенесенной тренировки: ${groupTexts.take(3)}")
                continue
            }

            LogRepository.log("Открытие новой тренировки: ${groupTexts.take(4)}")
            clickNodeOrParent(container)
            currentWorkout = WorkoutData(
                id = signature,
                sportType = detectSportType(groupTexts.joinToString(" ")),
                dateStr = parsedDate ?: getTodayDateStr()
            )
            transitionTo(Step.WAIT_WORKOUT_DETAILS, 1200L)
            return
        }

        if (scrollAttempts < 12) {
            scrollAttempts++
            LogRepository.log("Прокрутка списка тренировок ($scrollAttempts/12)...")
            performScrollDown(root)
            scheduleStep(1100L)
        } else {
            LogRepository.log("Прокрутка списка завершена.")
            startProcessingQueue()
        }
    }

    private fun readWorkoutDetails(root: AccessibilityNodeInfo) {
        val texts = mutableListOf<String>()
        collectTexts(root, texts)

        if (texts.isEmpty()) {
            retryOrAbort("Не удалось прочитать текст карточки тренировки", 800L)
            return
        }

        val fullText = texts.joinToString(" | ")
        val workout = currentWorkout ?: WorkoutData(id = fullText.take(80))

        val sport = detectSportType(fullText)
        val date = extractDateFromTexts(texts) ?: workout.dateStr
        val startTime = extractStartTime(texts)
        val duration = extractDuration(texts)
        val distance = extractDistanceKm(texts)

        val updated = workout.copy(
            id = "${date}_${startTime}_${distance}_${sport}",
            sportType = sport,
            dateStr = date,
            startTimeStr = startTime,
            durationSec = duration,
            distanceKm = distance
        )

        if (SyncedWorkoutsStore.isSynced(this, updated.id)) {
            LogRepository.log("Тренировка ${updated.id} уже перенесена ранее. Возврат к списку.")
            performGlobalAction(GLOBAL_ACTION_BACK)
            transitionTo(Step.WAIT_WORKOUT_LIST, 1100L)
            return
        }

        currentWorkout = updated
        LogRepository.log("Считаны данные: вид=${updated.sportType}, дата=${updated.dateStr}, старт=${updated.startTimeStr}, длит=${updated.formatDuration()} (${updated.durationSec}с), дист=${updated.distanceKm}км")
        transitionTo(Step.OPEN_SHARE_MENU, 600L)
    }

    private fun openShareMenu(root: AccessibilityNodeInfo) {
        val shareNode = findNodeByDescription(root, "Поделиться")
            ?: findNodeByText(root, "Поделиться")
            ?: findNodeByDescription(root, "Share")
            ?: findNodeByDescription(root, "Другие параметры")

        if (shareNode != null) {
            clickNodeOrParent(shareNode)
            transitionTo(Step.WAIT_SHARE_MENU, 1200L)
        } else {
            retryOrAbort("Кнопка 'Поделиться' не найдена", 900L)
        }
    }

    private fun saveImageToGallery(root: AccessibilityNodeInfo) {
        val mapTab = findNodeByText(root, "Карта") ?: findNodeByText(root, "Карта/график")
        if (mapTab != null && !mapTab.isSelected && stepAttempts == 0) {
            stepAttempts++
            clickNodeOrParent(mapTab)
            LogRepository.log("Переключение на вкладку Карта перед сохранением...")
            scheduleStep(1200L)
            return
        }

        val saveBtn = findNodeByText(root, "Сохранить")
            ?: findNodeByText(root, "Сохранить изображение")
            ?: findNodeByText(root, "Загрузить")
            ?: findNodeByDescription(root, "Сохранить")
            ?: findNodeByText(root, "Save")

        if (saveBtn != null) {
            clickNodeOrParent(saveBtn)
            currentWorkout = currentWorkout?.copy(hasMapImage = true)
            LogRepository.log("Изображение маршрута сохранено в галерею.")
            transitionTo(Step.RETURN_TO_WORKOUT_LIST, 1500L)
        } else {
            val shareImageOption = findNodeByText(root, "Поделиться изображением")
                ?: findNodeByText(root, "Изображение")
            if (shareImageOption != null && stepAttempts < 3) {
                stepAttempts++
                clickNodeOrParent(shareImageOption)
                scheduleStep(1200L)
            } else {
                retryOrAbort("Кнопка 'Сохранить' на экране экспорта не найдена", 900L)
            }
        }
    }

    private fun returnToWorkoutList(root: AccessibilityNodeInfo) {
        currentWorkout?.let { workoutQueue.addLast(it) }
        currentWorkout = null

        val hasList = findNodeByText(root, "Все тренировки") != null ||
            findNodeByText(root, "Журнал тренировок") != null

        if (hasList) {
            transitionTo(Step.SCAN_WORKOUT_LIST, 900L)
        } else {
            performGlobalAction(GLOBAL_ACTION_BACK)
            if (stepAttempts < 3) {
                stepAttempts++
                scheduleStep(1000L)
            } else {
                transitionTo(Step.SCAN_WORKOUT_LIST, 900L)
            }
        }
    }

    private fun startProcessingQueue() {
        if (workoutQueue.isEmpty()) {
            LogRepository.log("Новых тренировок для переноса не найдено.")
            currentStep = Step.FINISHED
            return
        }
        LogRepository.log("В очереди на перенос тренировок: ${workoutQueue.size}. Переход в Simpla...")
        transitionTo(Step.OPEN_SIMPLA, 600L)
    }

    private fun openSimplaApp() {
        if (currentWorkout == null && workoutQueue.isNotEmpty()) {
            currentWorkout = workoutQueue.removeFirst()
        }
        if (currentWorkout == null) {
            LogRepository.log("Все тренировки успешно перенесены в Simpla!")
            currentStep = Step.FINISHED
            return
        }

        if (launchAppReliable(SIMPLA_PKG)) {
            transitionTo(Step.WAIT_SIMPLA_HOME, 1300L)
        } else {
            LogRepository.log("ОШИБКА: Не удалось запустить приложение Simpla ($SIMPLA_PKG).")
            currentStep = Step.IDLE
        }
    }

    private fun simplaClickPlus(root: AccessibilityNodeInfo) {
        val plusNode = findNodeByText(root, "+", exact = true)
            ?: findNodeByDescription(root, "Добавить")
            ?: findNodeByDescription(root, "Создать")
            ?: findNodeByDescription(root, "Add")
            ?: findNodeByIdContains(root, "fab")
            ?: findNodeByIdContains(root, "add")
            ?: findNodeByIdContains(root, "plus")

        if (plusNode != null) {
            clickNodeOrParent(plusNode)
            transitionTo(Step.WAIT_SIMPLA_SPORT_MENU, 1000L)
        } else {
            if (stepAttempts == 3) {
                val dm = resources.displayMetrics
                tapAt(dm.widthPixels * 0.88f, dm.heightPixels * 0.90f)
                stepAttempts++
                scheduleStep(1100L)
            } else {
                retryOrAbort("Кнопка '+' в Simpla не найдена", 900L)
            }
        }
    }

    private fun simplaSelectSport(root: AccessibilityNodeInfo) {
        val workout = currentWorkout ?: return
        val manualOption = findNodeByText(root, "Вручную")
            ?: findNodeByText(root, "Добавить тренировку")
            ?: findNodeByText(root, "Тренировка")

        if (manualOption != null && stepAttempts < 2) {
            stepAttempts++
            clickNodeOrParent(manualOption)
            scheduleStep(1000L)
            return
        }

        val sportNode = findNodeByText(root, workout.sportType)
            ?: findNodeByText(root, "Бег")
            ?: findNodeByText(root, "Ходьба")

        if (sportNode != null) {
            clickNodeOrParent(sportNode)
            transitionTo(Step.WAIT_SIMPLA_FORM, 1000L)
        } else {
            transitionTo(Step.WAIT_SIMPLA_FORM, 700L)
        }
    }

    private fun simplaFillForm(root: AccessibilityNodeInfo) {
        val workout = currentWorkout ?: return

        // 1. Заполняем текстовые поля (дистанция, дата, время старта, заметка)
        val editNodes = mutableListOf<AccessibilityNodeInfo>()
        collectEditTexts(root, editNodes)

        for (edit in editNodes) {
            val parentDesc = edit.parent?.contentDescription?.toString().orEmpty()
            val hint = (edit.hintText?.toString().orEmpty() + " " + edit.text?.toString().orEmpty() + " " + parentDesc).lowercase()
            when {
                hint.contains("дистанц") || hint.contains("км") || hint.contains("distance") -> {
                    setNodeText(edit, String.format(Locale.US, "%.2f", workout.distanceKm))
                }
                hint.contains("дата") || hint.contains("date") -> {
                    setNodeText(edit, workout.dateStr)
                }
                hint.contains("начал") || hint.contains("старт") || hint.contains("start") -> {
                    setNodeText(edit, workout.startTimeStr)
                }
                hint.contains("назван") || hint.contains("замет") || hint.contains("коммент") -> {
                    setNodeText(edit, "${workout.sportType} (Samsung Health)")
                }
            }
        }

        // 2. Точная установка длительности через NumberPicker (часы, минуты, секунды) без промахов на ±1
        val targetH = workout.durationSec / 3600
        val targetM = (workout.durationSec % 3600) / 60
        val targetS = workout.durationSec % 60

        val pickers = mutableListOf<AccessibilityNodeInfo>()
        collectNumberPickers(root, pickers)
        val sortedPickers = pickers.sortedBy { it.boundsInScreenCompat().left }

        if (sortedPickers.size >= 3) {
            val hOk = setPickerToExactValue(sortedPickers[0], targetH, 24)
            val mOk = setPickerToExactValue(sortedPickers[1], targetM, 60)
            val sOk = setPickerToExactValue(sortedPickers[2], targetS, 60)

            if (!hOk || !mOk || !sOk) {
                if (stepAttempts < 35) {
                    stepAttempts++
                    scheduleStep(280L)
                    return
                } else {
                    LogRepository.log("ВНИМАНИЕ: Не удалось докрутить барабаны до идеала за 35 шагов.")
                }
            } else {
                LogRepository.log("Барабаны времени точно выставлены: ${workout.formatDuration()}")
            }
        } else if (sortedPickers.size == 2) {
            val mOk = setPickerToExactValue(sortedPickers[0], targetH * 60 + targetM, 600)
            val sOk = setPickerToExactValue(sortedPickers[1], targetS, 60)
            if ((!mOk || !sOk) && stepAttempts < 35) {
                stepAttempts++
                scheduleStep(280L)
                return
            }
        } else {
            // Если длительность вводится текстовым полем
            for (edit in editNodes) {
                val hint = (edit.hintText?.toString().orEmpty() + " " + edit.text?.toString().orEmpty()).lowercase()
                if (hint.contains("время") || hint.contains("длительн") || hint.contains("duration")) {
                    setNodeText(edit, workout.formatDuration())
                }
            }
        }

        LogRepository.log("Форма тренировки заполнена: ${workout.sportType}, ${workout.distanceKm} км, ${workout.formatDuration()}")
        transitionTo(Step.SIMPLA_SAVE_WORKOUT, 900L)
    }

    /**
     * Устанавливает точное значение в барабан (NumberPicker) с проверкой центрального элемента:
     * 1) Сначала пытается ввести число напрямую в EditText внутри барабана.
     * 2) Иначе считывает центральную цифру по координатам centerY и делает ровно 1 шаг с ожиданием анимации.
     */
    private fun setPickerToExactValue(picker: AccessibilityNodeInfo, target: Int, modulo: Int): Boolean {
        picker.refresh()
        val pickerRect = picker.boundsInScreenCompat()
        val pickerCenterY = pickerRect.centerY()

        // Ищем внутреннее текстовое поле внутри NumberPicker
        val innerNodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(picker, innerNodes)

        val innerEdit = innerNodes.firstOrNull {
            it.isEditable || it.className?.toString()?.contains("EditText") == true
        }
        if (innerEdit != null) {
            val currentTxt = innerEdit.text?.toString()?.trim()?.toIntOrNull()
            if (currentTxt == target) return true
            val formatted = if (modulo <= 60) String.format(Locale.US, "%02d", target) else target.toString()
            setNodeText(innerEdit, formatted)
            innerEdit.performAction(AccessibilityNodeInfo.ACTION_CLEAR_FOCUS)
            return true
        }

        // Определяем текущее выбранное значение строго по близости к вертикальному центру барабана
        var currentVal: Int? = null
        var bestDist = Int.MAX_VALUE
        for (node in innerNodes) {
            val num = node.text?.toString()?.trim()?.toIntOrNull() ?: continue
            val r = node.boundsInScreenCompat()
            val dist = abs(r.centerY() - pickerCenterY)
            if (dist < bestDist) {
                bestDist = dist
                currentVal = num
            }
        }

        if (currentVal == null) {
            picker.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            return false
        }

        if (currentVal == target) {
            return true
        }

        val forwardDiff = (target - currentVal + modulo) % modulo
        val backwardDiff = (currentVal - target + modulo) % modulo

        if (forwardDiff <= backwardDiff) {
            picker.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        } else {
            picker.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        }
        return false
    }

    private fun simplaSaveWorkout(root: AccessibilityNodeInfo) {
        val saveBtn = findNodeByText(root, "Сохранить")
            ?: findNodeByText(root, "Готово")
            ?: findNodeByDescription(root, "Сохранить")
            ?: findNodeByText(root, "Save")

        if (saveBtn != null) {
            clickNodeOrParent(saveBtn)
            LogRepository.log("Нажата кнопка Сохранить в Simpla.")
            val workout = currentWorkout
            if (workout != null && workout.hasMapImage) {
                transitionTo(Step.WAIT_SIMPLA_FEED_FOR_PHOTO, 1600L)
            } else {
                workout?.let { SyncedWorkoutsStore.markAsSynced(this, it.id) }
                currentWorkout = null
                finishOrNextInQueue()
            }
        } else {
            retryOrAbort("Кнопка 'Сохранить' в Simpla не найдена", 900L)
        }
    }

    private fun simplaOpenCreatedWorkout(root: AccessibilityNodeInfo) {
        val workout = currentWorkout ?: run {
            finishOrNextInQueue()
            return
        }

        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, allNodes)

        val targetDuration = workout.formatDuration()
        val shortDuration = targetDuration.removePrefix("00:")
        val distComma = String.format(Locale.US, "%.2f", workout.distanceKm).replace(".", ",")
        val distDot = String.format(Locale.US, "%.2f", workout.distanceKm)

        // Многоуровневый поиск нужной карточки:
        // Уровень 1: совпадение и дистанции, и точной длительности
        // Уровень 2: совпадение дистанции и времени старта / вида спорта
        var bestContainer: AccessibilityNodeInfo? = null
        var bestScore = 0

        for (node in allNodes) {
            val container = findClickableAncestor(node) ?: continue
            val texts = mutableListOf<String>()
            collectTexts(container, texts)
            if (texts.size < 2) continue

            val joined = texts.joinToString(" ")
            var score = 0
            if (joined.contains(distComma) || joined.contains(distDot)) score += 3
            if (joined.contains(targetDuration) || joined.contains(shortDuration)) score += 4
            if (joined.contains(workout.startTimeStr)) score += 2
            if (joined.contains(workout.sportType, ignoreCase = true)) score += 1

            if (score > bestScore && score >= 4) {
                bestScore = score
                bestContainer = container
            }
        }

        if (bestContainer != null) {
            LogRepository.log("Найдена созданная карточка тренировки в ленте Simpla (score=$bestScore). Открываю для прикрепления фото...")
            clickNodeOrParent(bestContainer)
            transitionTo(Step.SIMPLA_OPEN_GALLERY, 1300L)
        } else {
            if (stepAttempts < 3) {
                stepAttempts++
                performScrollDown(root)
                scheduleStep(1000L)
            } else {
                LogRepository.log("Не удалось найти карточку для прикрепления фото. Отмечаю тренировку как перенесенную.")
                SyncedWorkoutsStore.markAsSynced(this, workout.id)
                currentWorkout = null
                finishOrNextInQueue()
            }
        }
    }

    private fun simplaOpenGallery(root: AccessibilityNodeInfo) {
        val attachNode = findNodeByText(root, "Добавить фото")
            ?: findNodeByText(root, "Фото")
            ?: findNodeByText(root, "Изображение")
            ?: findNodeByText(root, "Карта")
            ?: findNodeByDescription(root, "Добавить фото")
            ?: findNodeByDescription(root, "Галерея")
            ?: findNodeByIdContains(root, "photo")
            ?: findNodeByIdContains(root, "image")
            ?: findNodeByIdContains(root, "camera")

        if (attachNode != null) {
            clickNodeOrParent(attachNode)
            transitionTo(Step.WAIT_GALLERY, 1300L)
        } else {
            val menuBtn = findNodeByDescription(root, "Ещё")
                ?: findNodeByDescription(root, "Меню")
                ?: findNodeByDescription(root, "Редактировать")
            if (menuBtn != null && stepAttempts < 2) {
                stepAttempts++
                clickNodeOrParent(menuBtn)
                scheduleStep(1000L)
                return
            }

            if (stepAttempts < 4) {
                stepAttempts++
                performScrollDown(root)
                scheduleStep(900L)
            } else {
                LogRepository.log("Кнопка добавления фото не найдена, завершаю обработку этой тренировки.")
                currentWorkout?.let { SyncedWorkoutsStore.markAsSynced(this, it.id) }
                currentWorkout = null
                finishOrNextInQueue()
            }
        }
    }

    private fun galleryPickLatestImage(root: AccessibilityNodeInfo) {
        val galleryOption = findNodeByText(root, "Галерея")
            ?: findNodeByText(root, "Выбрать из галереи")
            ?: findNodeByText(root, "Фото")

        if (galleryOption != null && stepAttempts < 2) {
            stepAttempts++
            clickNodeOrParent(galleryOption)
            scheduleStep(1300L)
            return
        }

        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, allNodes)
        val screenHeight = resources.displayMetrics.heightPixels

        val imageTiles = allNodes.filter { node ->
            val rect = node.boundsInScreenCompat()
            val isImageClass = node.className?.toString()?.contains("ImageView") == true ||
                node.contentDescription?.toString()?.contains("Фото", ignoreCase = true) == true ||
                node.contentDescription?.toString()?.contains("Изображение", ignoreCase = true) == true ||
                node.contentDescription?.toString()?.contains("Photo", ignoreCase = true) == true
            val isGridSize = rect.width() in 140..600 && rect.height() in 140..600
            val isBelowHeader = rect.top > screenHeight * 0.14
            isImageClass && isGridSize && isBelowHeader
        }.sortedWith(compareBy({ it.boundsInScreenCompat().top / 100 }, { it.boundsInScreenCompat().left }))

        if (imageTiles.isNotEmpty()) {
            clickNodeOrParent(imageTiles.first())
            LogRepository.log("Выбрано последнее сохраненное изображение из галереи.")
            transitionTo(Step.SIMPLA_CONFIRM_PHOTO, 1100L)
        } else {
            if (stepAttempts == 4) {
                val dm = resources.displayMetrics
                tapAt(dm.widthPixels * 0.18f, dm.heightPixels * 0.28f)
                transitionTo(Step.SIMPLA_CONFIRM_PHOTO, 1200L)
            } else {
                retryOrAbort("Миниатюры в галерее не обнаружены", 900L)
            }
        }
    }

    private fun simplaConfirmPhoto(root: AccessibilityNodeInfo) {
        val confirmBtn = findNodeByText(root, "Готово")
            ?: findNodeByText(root, "Выбрать")
            ?: findNodeByText(root, "Сохранить")
            ?: findNodeByText(root, "ОК")
            ?: findNodeByText(root, "Done")

        if (confirmBtn != null) {
            clickNodeOrParent(confirmBtn)
            LogRepository.log("Прикрепление фото подтверждено.")
        }

        currentWorkout?.let {
            SyncedWorkoutsStore.markAsSynced(this, it.id)
            LogRepository.log("Тренировка полностью синхронизирована с фото: ${it.id}")
        }
        currentWorkout = null
        finishOrNextInQueue()
    }

    private fun finishOrNextInQueue() {
        if (workoutQueue.isNotEmpty()) {
            transitionTo(Step.OPEN_SIMPLA, 1500L)
        } else {
            LogRepository.log("Синхронизация всех тренировок полностью завершена!")
            currentStep = Step.FINISHED
        }
    }

    private fun retryOrAbort(reason: String, delayMs: Long) {
        stepAttempts++
        if (stepAttempts <= 8) {
            LogRepository.log("$reason (попытка $stepAttempts/8)")
            scheduleStep(delayMs)
        } else {
            LogRepository.log("ОСТАНОВКА: $reason. Превышено число попыток.")
            currentStep = Step.IDLE
        }
    }

    private fun collectAllNodes(node: AccessibilityNodeInfo?, list: MutableList<AccessibilityNodeInfo>) {
        if (node == null) return
        list.add(node)
        for (i in 0 until node.childCount) {
            collectAllNodes(node.getChild(i), list)
        }
    }

    private fun collectTexts(node: AccessibilityNodeInfo?, list: MutableList<String>) {
        if (node == null) return
        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { list.add(it) }
        for (i in 0 until node.childCount) {
            collectTexts(node.getChild(i), list)
        }
    }

    private fun collectEditTexts(node: AccessibilityNodeInfo?, list: MutableList<AccessibilityNodeInfo>) {
        if (node == null) return
        if (node.isEditable || node.className?.toString()?.contains("EditText") == true) {
            list.add(node)
        }
        for (i in 0 until node.childCount) {
            collectEditTexts(node.getChild(i), list)
        }
    }

    private fun collectNumberPickers(node: AccessibilityNodeInfo?, list: MutableList<AccessibilityNodeInfo>) {
        if (node == null) return
        val cls = node.className?.toString().orEmpty()
        if (cls.contains("NumberPicker", ignoreCase = true) || cls.contains("WheelPicker", ignoreCase = true)) {
            list.add(node)
            return
        }
        for (i in 0 until node.childCount) {
            collectNumberPickers(node.getChild(i), list)
        }
    }

    private fun findNodeByText(root: AccessibilityNodeInfo?, query: String, exact: Boolean = false): AccessibilityNodeInfo? {
        if (root == null) return null
        val list = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, list)
        return list.firstOrNull {
            val t = it.text?.toString()?.trim() ?: return@firstOrNull false
            if (exact) t.equals(query, ignoreCase = true) else t.contains(query, ignoreCase = true)
        }
    }

    private fun findNodeByDescription(root: AccessibilityNodeInfo?, query: String): AccessibilityNodeInfo? {
        if (root == null) return null
        val list = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, list)
        return list.firstOrNull {
            val d = it.contentDescription?.toString()?.trim() ?: return@firstOrNull false
            d.contains(query, ignoreCase = true)
        }
    }

    private fun findNodeByIdContains(root: AccessibilityNodeInfo?, idPart: String): AccessibilityNodeInfo? {
        if (root == null) return null
        val list = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, list)
        return list.firstOrNull {
            val id = it.viewIdResourceName ?: return@firstOrNull false
            id.contains(idPart, ignoreCase = true)
        }
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var curr = node
        var depth = 0
        while (curr != null && depth < 6) {
            if (curr.isClickable) return curr
            curr = curr.parent
            depth++
        }
        return node
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo) {
        var curr: AccessibilityNodeInfo? = node
        var depth = 0
        while (curr != null && depth < 6) {
            if (curr.isClickable) {
                if (curr.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
            }
            curr = curr.parent
            depth++
        }
        val rect = node.boundsInScreenCompat()
        if (!rect.isEmpty) {
            tapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
        }
    }

    private fun setNodeText(node: AccessibilityNodeInfo, value: String) {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!ok) {
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("workout", value))
            node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }
    }

    private fun performScrollDown(root: AccessibilityNodeInfo) {
        val list = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, list)
        val scrollable = list.firstOrNull { it.isScrollable }
        if (scrollable != null) {
            scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        } else {
            val dm = resources.displayMetrics
            swipe(dm.widthPixels * 0.5f, dm.heightPixels * 0.75f, dm.widthPixels * 0.5f, dm.heightPixels * 0.30f, 350L)
        }
    }

    private fun tapAt(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    private fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    private fun AccessibilityNodeInfo.boundsInScreenCompat(): Rect {
        val r = Rect()
        this.getBoundsInScreen(r)
        return r
    }

    private fun detectSportType(text: String): String {
        val lower = text.lowercase()
        return when {
            lower.contains("велосип") || lower.contains("cycling") -> "Велосипед"
            lower.contains("ходьб") || lower.contains("walking") -> "Ходьба"
            lower.contains("бег") || lower.contains("running") -> "Бег"
            lower.contains("плаван") || lower.contains("swimming") -> "Плавание"
            else -> "Бег"
        }
    }

    private fun extractDateFromTexts(texts: List<String>): String? {
        val sdf = SimpleDateFormat("dd.MM.yyyy", Locale.getDefault())
        val cal = Calendar.getInstance()
        for (t in texts) {
            val lower = t.lowercase()
            if (lower.contains("сегодня") || lower.contains("today")) {
                return sdf.format(cal.time)
            }
            if (lower.contains("вчера") || lower.contains("yesterday")) {
                cal.add(Calendar.DAY_OF_YEAR, -1)
                return sdf.format(cal.time)
            }
            val dotMatch = Regex("(\d{2}\.\d{2}\.\d{4})").find(t)
            if (dotMatch != null) return dotMatch.groupValues[1]

            val ruDateMatch = Regex("(\d{1,2})\s+(янв|фев|мар|апр|мая|май|июн|июл|авг|сен|окт|ноя|дек)[а-я]*", RegexOption.IGNORE_CASE).find(t)
            if (ruDateMatch != null) {
                val day = ruDateMatch.groupValues[1].toIntOrNull() ?: continue
                val monthStr = ruDateMatch.groupValues[2].lowercase()
                val month = when {
                    monthStr.startsWith("янв") -> Calendar.JANUARY
                    monthStr.startsWith("фев") -> Calendar.FEBRUARY
                    monthStr.startsWith("мар") -> Calendar.MARCH
                    monthStr.startsWith("апр") -> Calendar.APRIL
                    monthStr.startsWith("ма") -> Calendar.MAY
                    monthStr.startsWith("июн") -> Calendar.JUNE
                    monthStr.startsWith("июл") -> Calendar.JULY
                    monthStr.startsWith("авг") -> Calendar.AUGUST
                    monthStr.startsWith("сен") -> Calendar.SEPTEMBER
                    monthStr.startsWith("окт") -> Calendar.OCTOBER
                    monthStr.startsWith("ноя") -> Calendar.NOVEMBER
                    else -> Calendar.DECEMBER
                }
                val c = Calendar.getInstance()
                c.set(Calendar.DAY_OF_MONTH, day)
                c.set(Calendar.MONTH, month)
                if (c.after(Calendar.getInstance())) {
                    c.add(Calendar.YEAR, -1)
                }
                return sdf.format(c.time)
            }
        }
        return null
    }

    private fun isWithinDays(dateStr: String, maxDays: Int): Boolean {
        return try {
            val sdf = SimpleDateFormat("dd.MM.yyyy", Locale.getDefault())
            val date = sdf.parse(dateStr) ?: return true
            val diffMs = System.currentTimeMillis() - date.time
            val diffDays = diffMs / (1000L * 60 * 60 * 24)
            diffDays <= maxDays
        } catch (_: Exception) {
            true
        }
    }

    private fun getTodayDateStr(): String {
        return SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()).format(Calendar.getInstance().time)
    }

    private fun extractStartTime(texts: List<String>): String {
        for (t in texts) {
            val rangeMatch = Regex("(\d{1,2}:\d{2})\s*[-–]\s*\d{1,2}:\d{2}").find(t)
            if (rangeMatch != null) {
                val parts = rangeMatch.groupValues[1].split(":")
                return String.format(Locale.US, "%02d:%02d", parts[0].toInt(), parts[1].toInt())
            }
        }
        for (t in texts) {
            val singleMatch = Regex("\b(\d{1,2}:\d{2})\b").find(t)
            if (singleMatch != null) {
                val parts = singleMatch.groupValues[1].split(":")
                val h = parts[0].toIntOrNull() ?: 0
                if (h in 0..23) {
                    return String.format(Locale.US, "%02d:%02d", h, parts[1].toInt())
                }
            }
        }
        return "09:00"
    }

    private fun extractDuration(texts: List<String>): Int {
        for (t in texts) {
            val hms = Regex("\b(\d{1,2}):(\d{2}):(\d{2})\b").find(t)
            if (hms != null) {
                val h = hms.groupValues[1].toInt()
                val m = hms.groupValues[2].toInt()
                val s = hms.groupValues[3].toInt()
                return h * 3600 + m * 60 + s
            }
            val textDur = Regex("(?:(\d+)\s*ч\s*)?(\d+)\s*мин(?:\s*(\d+)\s*с)?").find(t)
            if (textDur != null) {
                val h = textDur.groupValues[1].toIntOrNull() ?: 0
                val m = textDur.groupValues[2].toIntOrNull() ?: 0
                val s = textDur.groupValues[3].toIntOrNull() ?: 0
                if (h > 0 || m > 0) return h * 3600 + m * 60 + s
            }
        }
        return 1800
    }

    private fun extractDistanceKm(texts: List<String>): Double {
        for (t in texts) {
            val kmMatch = Regex("(\d+[.,]\d+)\s*км", RegexOption.IGNORE_CASE).find(t)
            if (kmMatch != null) {
                return kmMatch.groupValues[1].replace(",", ".").toDoubleOrNull() ?: 0.0
            }
            val mMatch = Regex("(\d+)\s*м\b", RegexOption.IGNORE_CASE).find(t)
            if (mMatch != null) {
                val meters = mMatch.groupValues[1].toDoubleOrNull() ?: 0.0
                if (meters > 50) return meters / 1000.0
            }
        }
        return 0.0
    }

    fun dumpActiveWindowTree(): String {
        val root = rootInActiveWindow ?: return "Окно недоступно (rootInActiveWindow == null)"
        val sb = StringBuilder()
        fun traverse(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null) return
            val indent = "  ".repeat(depth)
            val rect = node.boundsInScreenCompat()
            val cls = node.className?.toString()?.substringAfterLast('.') ?: "Node"
            val id = node.viewIdResourceName?.substringAfterLast('/') ?: "-"
            val txt = node.text?.toString()?.replace("\n", " ") ?: ""
            val desc = node.contentDescription?.toString()?.replace("\n", " ") ?: ""
            if (txt.isNotEmpty() || desc.isNotEmpty() || node.isClickable) {
                sb.append("$indent[$cls] id=$id click=${node.isClickable} rect=${rect.toShortString()}")
                if (txt.isNotEmpty()) sb.append(" text=\"$txt\"")
                if (desc.isNotEmpty()) sb.append(" desc=\"$desc\"")
                sb.append("\n")
            }
            for (i in 0 until node.childCount) {
                traverse(node.getChild(i), depth + 1)
            }
        }
        traverse(root, 0)
        return sb.toString()
    }
}
