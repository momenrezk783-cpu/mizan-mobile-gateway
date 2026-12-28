package io.github.sparkcyf.voicesipagent.agentcore.glassbox

import java.util.concurrent.CopyOnWriteArrayList

/** Blueprint §I / cloud Glass Box v2 vocabulary. Internal reasoning and secrets are never recorded here. */
enum class GlassStatus {
    RECEIVED, UNDERSTOOD, PLANNED, VALIDATED, WAITING_PERMISSION, WAITING_APPROVAL,
    EXECUTING, EXECUTED, VERIFIED, FAILED, PARTIALLY_COMPLETED, UNKNOWN_OUTCOME, CANCELLED,
}

data class GlassBoxEvent(
    val taskId: String,
    val stepId: String? = null,
    val status: GlassStatus,
    val toolId: String? = null,
    /** Short human detail (tool id + arg *keys* only — never argument values or secrets). */
    val detail: String = "",
    val verified: Boolean = false,
    val atMs: Long,
)

fun interface GlassBoxRecorder {
    fun record(event: GlassBoxEvent)
}

class InMemoryGlassBoxRecorder : GlassBoxRecorder {
    val events: MutableList<GlassBoxEvent> = CopyOnWriteArrayList()

    override fun record(event: GlassBoxEvent) {
        events += event
    }

    fun forTask(taskId: String): List<GlassBoxEvent> = events.filter { it.taskId == taskId }

    fun statuses(taskId: String): List<GlassStatus> = forTask(taskId).map { it.status }
}
