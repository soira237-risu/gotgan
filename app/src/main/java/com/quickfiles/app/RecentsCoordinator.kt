package com.quickfiles.app

import android.app.Activity
import android.app.ActivityManager
import android.content.Intent

/** Keep the browser and PiP tasks alive, but expose only the foreground destination. */
internal object RecentsCoordinator {
    fun foreground(activity: Activity) = expose(activity, activity.taskId)

    fun browser(activity: Activity, createIfMissing: Boolean = false) {
        val tasks = activity.getSystemService(ActivityManager::class.java).appTasks
        val browser = tasks.firstOrNull {
            runCatching { it.taskInfo?.baseIntent?.component?.className == MainActivity::class.java.name }.getOrDefault(false)
        }
        // A task that finished in between has no info any more; treat it as missing.
        val browserId = browser?.let { runCatching { it.taskInfo?.taskId }.getOrNull() }
        if (browserId != null) expose(activity, browserId)
        else if (createIfMissing) {
            activity.startActivity(Intent(activity, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
    }

    private fun expose(activity: Activity, taskId: Int) {
        val tasks = activity.getSystemService(ActivityManager::class.java).appTasks
        // Hide companions first. Never finish a task here: that would lose browser state.
        // A task without info is left alone, as the null dereference inside runCatching did before SDK 37 marked it nullable.
        tasks.forEach { task -> runCatching { val id = task.taskInfo?.taskId ?: return@runCatching; if (id != taskId) task.setExcludeFromRecents(true) } }
        tasks.forEach { task -> runCatching { val id = task.taskInfo?.taskId ?: return@runCatching; if (id == taskId) task.setExcludeFromRecents(false) } }
    }
}
