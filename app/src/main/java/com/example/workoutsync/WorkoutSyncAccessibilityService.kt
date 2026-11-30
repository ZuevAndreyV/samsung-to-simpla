package com.example.workoutsync

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.view.accessibility.AccessibilityEvent

class WorkoutSyncAccessibilityService : AccessibilityService() {

    private var inspectorMode = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        LogRepository.add("Служба Accessibility подключена")
        updateInspectorMode()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        updateInspectorMode()

        if (!inspectorMode) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> {
                val source = event.source ?: return
                val viewId = source.viewIdResourceName ?: "null"
                val text = source.text?.toString() ?: "null"
                val contentDesc = source.contentDescription?.toString() ?: "null"
                val className = source.className?.toString() ?: "null"
                val packageName = source.packageName?.toString() ?: "null"

                val logMessage = """
                    |=== ЭЛЕМЕНТ ===
                    |package: $packageName
                    |class: $className
                    |viewId: $viewId
                    |text: $text
                    |contentDescription: $contentDesc
                """.trimMargin()

                LogRepository.add(logMessage)
            }
        }
    }

    override fun onInterrupt() {
        LogRepository.add("Служба Accessibility прервана")
    }

    private fun updateInspectorMode() {
        val prefs = getSharedPreferences("workout_sync_prefs", Context.MODE_PRIVATE)
        inspectorMode = prefs.getBoolean("inspector_mode", false)
    }
}
