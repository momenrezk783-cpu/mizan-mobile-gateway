package io.github.sparkcyf.voicesipagent.agent.data.store

import io.github.sparkcyf.voicesipagent.agent.data.db.GlassBoxEventDao
import io.github.sparkcyf.voicesipagent.agent.data.db.GlassBoxEventEntity
import io.github.sparkcyf.voicesipagent.agentcore.glassbox.GlassBoxEvent
import io.github.sparkcyf.voicesipagent.agentcore.glassbox.GlassBoxRecorder
import io.github.sparkcyf.voicesipagent.agentcore.glassbox.GlassStatus

/**
 * Room-backed [GlassBoxRecorder] feeding the future Glass Box UI. Synchronous
 * like [RoomApprovalStore]: record() is called from engine coroutines, never
 * the main thread. Events carry statuses/keys only — never secrets or values.
 */
class RoomGlassBoxRecorder(private val dao: GlassBoxEventDao) : GlassBoxRecorder {

    override fun record(event: GlassBoxEvent) {
        dao.insert(
            GlassBoxEventEntity(
                taskId = event.taskId,
                stepId = event.stepId,
                status = event.status.name,
                toolId = event.toolId,
                detail = event.detail,
                verified = event.verified,
                atMs = event.atMs,
            )
        )
    }

    fun forTask(taskId: String): List<GlassBoxEvent> = dao.forTask(taskId).map { entity ->
        GlassBoxEvent(
            taskId = entity.taskId,
            stepId = entity.stepId,
            status = GlassStatus.valueOf(entity.status),
            toolId = entity.toolId,
            detail = entity.detail,
            verified = entity.verified,
            atMs = entity.atMs,
        )
    }
}
