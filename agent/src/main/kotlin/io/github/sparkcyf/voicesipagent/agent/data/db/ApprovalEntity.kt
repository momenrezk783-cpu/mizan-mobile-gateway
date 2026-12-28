package io.github.sparkcyf.voicesipagent.agent.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

@Entity(
    tableName = "agent_approvals",
    indices = [Index(value = ["toolId", "fingerprint"])],
)
data class ApprovalEntity(
    @PrimaryKey val id: String,
    val toolId: String,
    val fingerprint: String,
    val grantedBy: String,
    val grantedAtMs: Long,
    val expiresAtMs: Long,
    val stepUpVerified: Boolean,
    val revoked: Boolean,
)

@Dao
interface ApprovalDao {
    // Mirrors InMemoryApprovalStore ordering: step-up beats plain, then latest granted.
    @Query(
        """
        SELECT * FROM agent_approvals
        WHERE toolId = :toolId AND fingerprint = :fingerprint AND revoked = 0
        ORDER BY stepUpVerified DESC, grantedAtMs DESC
        LIMIT 1
        """
    )
    fun find(toolId: String, fingerprint: String): ApprovalEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun save(approval: ApprovalEntity)

    @Query("UPDATE agent_approvals SET revoked = 1 WHERE id = :id")
    fun revoke(id: String)
}

@Entity(tableName = "agent_grants")
data class GrantEntity(
    @PrimaryKey val permission: String,
)

@Dao
interface GrantDao {
    @Query("SELECT COUNT(*) FROM agent_grants WHERE permission = :permission")
    fun exists(permission: String): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(grant: GrantEntity)
}
