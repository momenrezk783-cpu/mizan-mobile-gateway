package io.github.sparkcyf.voicesipagent.agent.data.store

import io.github.sparkcyf.voicesipagent.agent.data.db.TaskDao
import io.github.sparkcyf.voicesipagent.agent.data.db.TaskEntity
import io.github.sparkcyf.voicesipagent.agentcore.task.StepSpec
import io.github.sparkcyf.voicesipagent.agentcore.task.StepState
import io.github.sparkcyf.voicesipagent.agentcore.task.StoredStepResult
import io.github.sparkcyf.voicesipagent.agentcore.task.StoredTask
import io.github.sparkcyf.voicesipagent.agentcore.task.TaskSpec
import io.github.sparkcyf.voicesipagent.agentcore.task.TaskState
import io.github.sparkcyf.voicesipagent.agentcore.task.TaskStore
import io.github.sparkcyf.voicesipagent.agentcore.task.ValueCodec

/**
 * Room-backed [TaskStore]. Specs and step results are persisted as
 * [ValueCodec] payloads, which round-trip StepOutputRef args and handler
 * outputs losslessly (including across process death for pause/resume).
 */
class RoomTaskStore(private val dao: TaskDao) : TaskStore {

    override suspend fun save(task: StoredTask) {
        dao.upsert(task.toEntity())
    }

    override suspend fun load(taskId: String): StoredTask? = dao.getById(taskId)?.toStoredTask()

    override suspend fun loadAll(): List<StoredTask> = dao.getAll().map { it.toStoredTask() }

    /** Non-terminal tasks a recovery worker should resume/reconcile after process death. */
    suspend fun loadRecoverable(): List<StoredTask> =
        dao.getRecoverable(TERMINAL_STATE_NAMES).map { it.toStoredTask() }

    private fun StoredTask.toEntity() = TaskEntity(
        taskId = spec.id,
        state = state.name,
        specEncoded = encodeSpec(spec),
        stepResultsEncoded = ValueCodec.encode(stepResults.mapValues { encodeStepResult(it.value) }),
        updatedAtMs = updatedAtMs,
    )

    private fun TaskEntity.toStoredTask(): StoredTask {
        val resultsRaw = ValueCodec.decode(stepResultsEncoded) as Map<*, *>
        val results = resultsRaw.entries.associate { (stepId, raw) ->
            stepId.toString() to decodeStepResult(raw as Map<*, *>)
        }
        return StoredTask(
            spec = decodeSpec(specEncoded),
            state = TaskState.valueOf(state),
            stepResults = results,
            updatedAtMs = updatedAtMs,
        )
    }

    private fun encodeSpec(spec: TaskSpec): String = ValueCodec.encode(
        mapOf(
            "id" to spec.id,
            "title" to spec.title,
            "createdBy" to spec.createdBy,
            "steps" to spec.steps.map { step ->
                mapOf(
                    "id" to step.id,
                    "toolId" to step.toolId,
                    "args" to step.args,
                    "dependsOn" to step.dependsOn.toList(),
                    "maxAttempts" to step.maxAttempts?.toLong(),
                    "idempotencyKey" to step.idempotencyKey,
                )
            },
        )
    )

    private fun decodeSpec(encoded: String): TaskSpec {
        val m = ValueCodec.decode(encoded) as Map<*, *>
        val stepsRaw = m["steps"] as List<*>
        return TaskSpec(
            id = m["id"] as String,
            title = m["title"] as String,
            steps = stepsRaw.map { raw ->
                val s = raw as Map<*, *>
                val argsRaw = s["args"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
                StepSpec(
                    id = s["id"] as String,
                    toolId = s["toolId"] as String,
                    args = argsRaw.entries.associate { it.key.toString() to it.value },
                    dependsOn = (s["dependsOn"] as List<*>).map { it.toString() }.toSet(),
                    maxAttempts = (s["maxAttempts"] as? Number)?.toInt(),
                    idempotencyKey = s["idempotencyKey"] as String?,
                )
            },
            createdBy = m["createdBy"] as String? ?: "user",
        )
    }

    private fun encodeStepResult(result: StoredStepResult): Map<String, Any?> = mapOf(
        "stepId" to result.stepId,
        "state" to result.state.name,
        "output" to result.output,
        "error" to result.error,
        "attempts" to result.attempts,
    )

    private fun decodeStepResult(m: Map<*, *>): StoredStepResult = StoredStepResult(
        stepId = m["stepId"] as String,
        state = StepState.valueOf(m["state"] as String),
        output = m["output"],
        error = m["error"] as String?,
        attempts = (m["attempts"] as? Number)?.toInt() ?: 0,
    )

    companion object {
        val TERMINAL_STATE_NAMES: List<String> = listOf(
            TaskState.SUCCEEDED.name,
            TaskState.FAILED.name,
            TaskState.PARTIALLY_COMPLETED.name,
            TaskState.OUTCOME_UNKNOWN.name,
            TaskState.CANCELLED.name,
        )
    }
}
