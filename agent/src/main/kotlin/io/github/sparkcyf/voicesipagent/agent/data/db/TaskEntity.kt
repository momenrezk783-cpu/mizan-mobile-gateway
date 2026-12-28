package io.github.sparkcyf.voicesipagent.agent.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

@Entity(
    tableName = "agent_tasks",
    indices = [Index(value = ["state"])],
)
data class TaskEntity(
    @PrimaryKey val taskId: String,
    val state: String,
    /** ValueCodec-encoded TaskSpec (see RoomTaskStore). */
    val specEncoded: String,
    /** ValueCodec-encoded Map of stepId to StoredStepResult-as-map. */
    val stepResultsEncoded: String,
    val updatedAtMs: Long,
)

@Dao
interface TaskDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(task: TaskEntity)

    @Query("SELECT * FROM agent_tasks WHERE taskId = :taskId")
    suspend fun getById(taskId: String): TaskEntity?

    @Query("SELECT * FROM agent_tasks ORDER BY updatedAtMs DESC")
    suspend fun getAll(): List<TaskEntity>

    @Query("SELECT * FROM agent_tasks WHERE state NOT IN (:terminalStates) ORDER BY updatedAtMs ASC")
    suspend fun getRecoverable(terminalStates: List<String>): List<TaskEntity>
}
