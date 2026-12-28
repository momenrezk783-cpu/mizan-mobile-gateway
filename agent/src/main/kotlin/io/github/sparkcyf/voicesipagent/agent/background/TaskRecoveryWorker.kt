package io.github.sparkcyf.voicesipagent.agent.background

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.sparkcyf.voicesipagent.agent.data.db.MizanDatabase
import io.github.sparkcyf.voicesipagent.agent.AgentEngineFactory
import io.github.sparkcyf.voicesipagent.agent.AgentRuntime
import io.github.sparkcyf.voicesipagent.agent.data.store.RoomTaskStore

/**
 * Recovery pass after process death: resumes persisted non-terminal tasks
 * through the wired Task Engine. Tasks referencing unregistered tools are
 * skipped (left recoverable for a later pass) instead of failing validation.
 * Until :app initializes [AgentRuntime] with a registry, this is inventory-only.
 */
class TaskRecoveryWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val registry = AgentRuntime.registry ?: return Result.success()
        val db = MizanDatabase.getInstance(applicationContext)
        val engine = AgentEngineFactory.create(applicationContext, registry)
        for (task in RoomTaskStore(db.taskDao()).loadRecoverable()) {
            if (task.spec.steps.any { registry.get(it.toolId) == null }) continue
            runCatching { engine.execute(task.spec) }
        }
        return Result.success()
    }
}

object TaskRecoveryScheduler {

    fun enqueue(context: Context) {
        val request = OneTimeWorkRequestBuilder<TaskRecoveryWorker>().build()
        WorkManager.getInstance(context).enqueue(request)
    }
}
