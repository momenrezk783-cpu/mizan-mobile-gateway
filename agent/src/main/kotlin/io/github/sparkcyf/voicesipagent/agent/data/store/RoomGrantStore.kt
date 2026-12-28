package io.github.sparkcyf.voicesipagent.agent.data.store

import io.github.sparkcyf.voicesipagent.agent.data.db.GrantDao
import io.github.sparkcyf.voicesipagent.agent.data.db.GrantEntity
import io.github.sparkcyf.voicesipagent.agentcore.security.GrantStore

/**
 * Room-backed [GrantStore] for application capability flags. Grants are
 * non-secret booleans; secrets stay in Keystore-sealed stores (see :mizan
 * MizanCredentials). Synchronous like [RoomApprovalStore]: no main-thread calls.
 */
class RoomGrantStore(private val dao: GrantDao) : GrantStore {

    override fun isGranted(permission: String): Boolean = dao.exists(permission) > 0

    override fun grant(permission: String) {
        dao.insert(GrantEntity(permission))
    }
}
