package io.github.sparkcyf.voicesipagent.agent.data.store

import io.github.sparkcyf.voicesipagent.agent.data.db.ApprovalDao
import io.github.sparkcyf.voicesipagent.agent.data.db.ApprovalEntity
import io.github.sparkcyf.voicesipagent.agentcore.security.Approval
import io.github.sparkcyf.voicesipagent.agentcore.security.ApprovalStore

/**
 * Room-backed [ApprovalStore]. The port is synchronous (PolicyEngine calls it
 * inline), so DAO methods are synchronous: callers must not invoke from the
 * Android main thread (Room enforces this). Ordering mirrors
 * InMemoryApprovalStore (see ApprovalDao.find).
 */
class RoomApprovalStore(private val dao: ApprovalDao) : ApprovalStore {

    override fun find(toolId: String, fingerprint: String): Approval? =
        dao.find(toolId, fingerprint)?.toApproval()

    override fun save(approval: Approval) {
        dao.save(approval.toEntity())
    }

    override fun revoke(id: String) {
        dao.revoke(id)
    }

    private fun ApprovalEntity.toApproval() = Approval(
        id = id,
        toolId = toolId,
        fingerprint = fingerprint,
        grantedBy = grantedBy,
        grantedAtMs = grantedAtMs,
        expiresAtMs = expiresAtMs,
        stepUpVerified = stepUpVerified,
        revoked = revoked,
    )

    private fun Approval.toEntity() = ApprovalEntity(
        id = id,
        toolId = toolId,
        fingerprint = fingerprint,
        grantedBy = grantedBy,
        grantedAtMs = grantedAtMs,
        expiresAtMs = expiresAtMs,
        stepUpVerified = stepUpVerified,
        revoked = revoked,
    )
}
