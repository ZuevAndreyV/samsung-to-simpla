package com.example.workoutsync

import android.content.Context
import android.content.SharedPreferences

object SyncedWorkoutsStore {
    private const val PREFS_NAME = "synced_workouts_prefs"
    private const val KEY_SYNCED_IDS = "synced_ids"
    private const val KEY_PENDING_SYNC = "pending_sync"

    private fun getPrefs(context: Context): SharedPreferences {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun isSynced(context: Context, workoutId: String): Boolean {
        val synced = getPrefs(context).getStringSet(KEY_SYNCED_IDS, emptySet()) ?: emptySet()
        return synced.contains(workoutId)
    }

    fun markAsSynced(context: Context, workoutId: String) {
        val prefs = getPrefs(context)
        val current = prefs.getStringSet(KEY_SYNCED_IDS, emptySet())?.toMutableSet() ?: mutableSetOf()
        current.add(workoutId)
        prefs.edit().putStringSet(KEY_SYNCED_IDS, current).apply()
    }

    // Добавлен этот метод для совместимости с кодом службы
    fun markSynced(context: Context, workoutId: String) {
        markAsSynced(context, workoutId)
    }

    fun clearAll(context: Context) {
        getPrefs(context).edit().remove(KEY_SYNCED_IDS).apply()
    }

    fun isPendingSync(context: Context): Boolean {
        return getPrefs(context).getBoolean(KEY_PENDING_SYNC, false)
    }

    fun setPendingSync(context: Context, pending: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_PENDING_SYNC, pending).apply()
    }
}
