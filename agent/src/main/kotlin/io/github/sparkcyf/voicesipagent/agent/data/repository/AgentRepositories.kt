package io.github.sparkcyf.voicesipagent.agent.data.repository

import io.github.sparkcyf.voicesipagent.agent.data.store.RoomTaskStore
import io.github.sparkcyf.voicesipagent.agentcore.security.Approval
import io.github.sparkcyf.voicesipagent.agentcore.security.ApprovalStore
import io.github.sparkcyf.voicesipagent.agentcore.task.StoredTask

/** Task persistence facade for :app wiring (engine store + recovery reads). */
class TaskRepository(private val store: RoomTaskStore) {

    suspend fun save(task: StoredTask) = store.save(task)

    suspend fun load(taskId: String): StoredTask? = store.load(taskId)

    suspend fun all(): List<StoredTask> = store.loadAll()

    /** Non-terminal tasks to resume/reconcile after process death. */
    suspend fun recoverable(): List<StoredTask> = store.loadRecoverable()
}

/** Approval persistence facade (synchronous port, see RoomApprovalStore). */
class ApprovalRepository(private val store: ApprovalStore) {

    fun find(toolId: String, fingerprint: String): Approval? = store.find(toolId, fingerprint)

    fun save(approval: Approval) = store.save(approval)

    fun revoke(id: String) = store.revoke(id)
}
