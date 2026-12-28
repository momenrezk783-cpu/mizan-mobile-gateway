package io.github.sparkcyf.voicesipagent.agent.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        TaskEntity::class,
        ApprovalEntity::class,
        GrantEntity::class,
        GlassBoxEventEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class MizanDatabase : RoomDatabase() {
    abstract fun taskDao(): TaskDao
    abstract fun approvalDao(): ApprovalDao
    abstract fun grantDao(): GrantDao
    abstract fun glassBoxEventDao(): GlassBoxEventDao

    companion object {
        @Volatile
        private var instance: MizanDatabase? = null

        fun getInstance(context: Context): MizanDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    MizanDatabase::class.java,
                    "mizan-agent.db",
                ).build().also { instance = it }
            }
    }
}
