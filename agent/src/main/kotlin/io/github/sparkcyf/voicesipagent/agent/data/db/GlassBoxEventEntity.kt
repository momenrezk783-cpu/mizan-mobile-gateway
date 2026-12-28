package io.github.sparkcyf.voicesipagent.agent.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query

@Entity(
    tableName = "agent_glassbox_events",
    indices = [Index(value = ["taskId"]), Index(value = ["atMs"])],
)
data class GlassBoxEventEntity(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    val taskId: String,
    val stepId: String?,
    val status: String,
    val toolId: String?,
    val detail: String,
    val verified: Boolean,
    val atMs: Long,
)

@Dao
interface GlassBoxEventDao {
    @Insert
    fun insert(event: GlassBoxEventEntity)

    @Query("SELECT * FROM agent_glassbox_events WHERE taskId = :taskId ORDER BY atMs ASC, seq ASC")
    fun forTask(taskId: String): List<GlassBoxEventEntity>
}
