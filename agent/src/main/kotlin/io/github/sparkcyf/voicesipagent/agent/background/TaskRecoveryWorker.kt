package io.github.sparkcyf.voicesipagent.agent.background

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.sparkcyf.voicesipagent.agent.data.db.MizanDatabase
import io.github.sparkcyf.voicesipagent.agent.data.store.RoomTaskStore

/**
 * Milestone recovery pass: proves Room persistence + WorkManager scheduling
 * survive process death. Re-executing recoverable tasks needs the wired
 * engine (registry/policy live in :app) — that hook lands with the :agent
 * engine factory; until then this worker inventories recoverable work only.
 */
class TaskRecoveryWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val db = MizanDatabase.getInstance(applicationContext)
        RoomTaskStore(db.taskDao()).loadRecoverable()
        return Result.success()
    }
}

object TaskRecoveryScheduler {

    fun enqueue(context: Context) {
        val request = OneTimeWorkRequestBuilder<TaskRecoveryWorker>().build()
        WorkManager.getInstance(context).enqueue(request)
    }
}
