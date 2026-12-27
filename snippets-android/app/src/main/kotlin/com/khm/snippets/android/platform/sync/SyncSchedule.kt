package com.khm.snippets.android.platform.sync

import android.content.Context
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.khm.snippets.android.SnippetsApplication
import java.util.concurrent.TimeUnit

/** What sync does while nobody looks at the app. */
enum class SyncTask {
    /** Sends a change that is still waiting. Nothing goes over the network when none is. */
    PushChanges,

    /** One round, for what no poll has brought. */
    CheckForChanges,
}

/** Asks the system to run a [SyncTask] later, also when this process has ended by then. */
interface SyncSchedule {
    /** [SyncTask.CheckForChanges] every six hours while [isOn]. Off also forgets a push that waits. */
    fun setOn(isOn: Boolean)

    /** [SyncTask.PushChanges] as soon as there is a network. A push that is scheduled already starts over. */
    fun pushSoon()
}

/**
 * [SyncSchedule] on WorkManager (screens-system.md §7). It keeps the process at work until the
 * push has ended, which a coroutine in an app that nobody sees any more cannot do.
 */
class WorkManagerSyncSchedule(private val context: Context) : SyncSchedule {
    private val work: WorkManager get() = WorkManager.getInstance(context)
    private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    override fun setOn(isOn: Boolean) {
        if (!isOn) {
            work.cancelUniqueWork(CHECK)
            work.cancelUniqueWork(PUSH)
            return
        }
        val request = PeriodicWorkRequestBuilder<SyncWorker>(CHECK_HOURS, TimeUnit.HOURS)
            .setConstraints(network)
            .setInitialDelay(CHECK_HOURS, TimeUnit.HOURS)
            .setInputData(SyncWorker.dataOf(SyncTask.CheckForChanges))
            .build()
        work.enqueueUniquePeriodicWork(CHECK, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    override fun pushSoon() {
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(network)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RETRY_SECONDS, TimeUnit.SECONDS)
            .setInputData(SyncWorker.dataOf(SyncTask.PushChanges))
            // Before API 31 an expedited request needs a notification.
            .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST) }
            .build()
        // Stopping the worker before it does not stop the round it had begun.
        work.enqueueUniqueWork(PUSH, ExistingWorkPolicy.REPLACE, request)
    }

    companion object {
        const val CHECK = "sync-check"
        const val PUSH = "sync-push"
        const val CHECK_HOURS = 6L
        private const val RETRY_SECONDS = 30L
    }
}

/** Runs a [SyncTask] in the app's one object graph, which the start of the process has begun to open. */
class SyncWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val task = SyncTask.entries.firstOrNull { it.name == inputData.getString(TASK) } ?: return Result.failure()
        val isDone = (applicationContext as SnippetsApplication).container.runSyncTask(task)
        return if (isDone) Result.success() else Result.retry()
    }

    companion object {
        private const val TASK = "task"
        fun dataOf(task: SyncTask) = Data.Builder().putString(TASK, task.name).build()
    }
}
