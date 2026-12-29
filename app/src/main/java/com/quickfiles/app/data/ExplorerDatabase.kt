package com.quickfiles.app.data

import android.content.Context
import androidx.room.*
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.sqlite.driver.AndroidSQLiteDriver
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "tasks")
data class FileTask(
    @PrimaryKey val id: String,
    val kind: String, val payload: String,
    val state: String = "QUEUED", val message: String = "",
    val completed: Int = 0, val skipped: Int = 0, val failed: Int = 0,
    val bytes: Long = 0, val totalBytes: Long = -1, val speed: Long = 0,
    val created: Long = System.currentTimeMillis(), val updated: Long = System.currentTimeMillis(),
)
@Entity(tableName = "task_items", indices = [Index("taskId")])
data class TaskItem(
    @PrimaryKey val id: String, val taskId: String,
    val source: String, val destination: String,
    val stage: String, val revision: String,
    val phase: String = "PLANNED", val hash: String = "", val bytes: Long = 0,
    val backupId: String = "", val error: String = "", val targetRevision: String = "",
)
@Entity(tableName = "trash")
data class TrashItem(
    @PrimaryKey val id: String, val source: String, val original: String,
    val directory: String, val payloadPath: String, val name: String,
    val revision: String, val isDirectory: Boolean,
    val state: String = "PREPARING", val deleted: Long = System.currentTimeMillis(),
)
/** Just what the dock's progress ring needs, without the task payload. */
data class TaskProgress(val state: String, val bytes: Long, val totalBytes: Long)
/** A finished task that history pruning may forget. */
data class FinishedTask(val id: String, val updated: Long)

@Entity(tableName = "saved_state")
data class SavedValue(@PrimaryKey val key: String, val value: String, val updated: Long = System.currentTimeMillis())

@Dao
interface ExplorerDao {
    @Upsert suspend fun task(task: FileTask)
    @Query("SELECT * FROM tasks WHERE id = :id") suspend fun task(id: String): FileTask?
    /** A running transfer's progress, written column by column so a pause or cancel stored meanwhile is never overwritten. Returns the rows changed. */
    @Query("UPDATE tasks SET bytes = :bytes, totalBytes = :totalBytes, speed = :speed, message = :message, updated = :updated WHERE id = :id AND state = 'RUNNING'") suspend fun progress(id: String, bytes: Long, totalBytes: Long, speed: Long, message: String, updated: Long): Int
    @Query("UPDATE tasks SET message = :message, speed = 0 WHERE id = :id AND state = 'RUNNING'") suspend fun progressMessage(id: String, message: String): Int
    /** A running task's per-item counts, written the same way so a pause or cancel stored meanwhile is never overwritten. Returns the rows changed. */
    @Query("UPDATE tasks SET completed = :completed, skipped = :skipped, failed = :failed, message = :message, updated = :updated WHERE id = :id AND state = 'RUNNING'") suspend fun counts(id: String, completed: Int, skipped: Int, failed: Int, message: String, updated: Long): Int
    @Query("SELECT * FROM tasks ORDER BY created DESC") fun tasks(): Flow<List<FileTask>>
    @Query("SELECT state, bytes, totalBytes FROM tasks WHERE state IN ('RUNNING','QUEUED','PREPARING','PAUSING','CANCELLING')") fun activeProgress(): Flow<List<TaskProgress>>
    @Query("SELECT id FROM tasks WHERE state IN ('COMPLETE','CANCELLED')") fun finishedTaskIds(): Flow<List<String>>
    /** Finished tasks whose record nothing needs any more; a cancelled save keeps its edit for "save as" and is never listed. */
    @Query("SELECT id, updated FROM tasks WHERE state = 'COMPLETE' OR (state = 'CANCELLED' AND kind NOT IN ('SAVE','SAVE_AS')) ORDER BY updated DESC") suspend fun finishedTasks(): List<FinishedTask>
    @Query("DELETE FROM task_items WHERE taskId IN (:ids)") suspend fun forgetTaskItems(ids: List<String>)
    @Query("DELETE FROM tasks WHERE id IN (:ids)") suspend fun forgetTasks(ids: List<String>)
    @Query("SELECT * FROM tasks WHERE state = 'QUEUED' ORDER BY created LIMIT 1") suspend fun nextTask(): FileTask?
    @Query("UPDATE tasks SET state = 'PAUSED', message = '작업 상태를 확인한 뒤 재개하세요.' WHERE state IN ('RUNNING','PAUSING','CANCELLING','PREPARING')") suspend fun recoverTasks()
    @Upsert suspend fun item(item: TaskItem)
    @Query("SELECT * FROM task_items WHERE id = :id") suspend fun item(id: String): TaskItem?
    @Query("SELECT * FROM task_items WHERE taskId = :task") suspend fun items(task: String): List<TaskItem>
    @Upsert suspend fun trash(item: TrashItem)
    @Query("SELECT * FROM trash WHERE id = :id") suspend fun trash(id: String): TrashItem?
    @Query("SELECT * FROM trash ORDER BY deleted DESC") fun trashItems(): Flow<List<TrashItem>>
    @Query("SELECT * FROM trash WHERE state != 'RESTORED' ORDER BY deleted DESC") fun activeTrashItems(): Flow<List<TrashItem>>
    @Query("SELECT EXISTS(SELECT 1 FROM trash WHERE state != 'RESTORED' AND source = :source AND directory >= :prefix AND directory < :upper LIMIT 1)") suspend fun hasActiveTrashUnder(source: String, prefix: String, upper: String): Boolean
    @Query("SELECT EXISTS(SELECT 1 FROM trash WHERE state != 'RESTORED' AND source = :source LIMIT 1)") suspend fun hasActiveTrashForSource(source: String): Boolean
    @Query("DELETE FROM trash WHERE id = :id") suspend fun forgetTrash(id: String)
    @Upsert suspend fun save(value: SavedValue)
    @Query("SELECT * FROM saved_state WHERE `key` = :key") suspend fun saved(key: String): SavedValue?
    @Query(SavedStateSql.SELECT_LIKE) suspend fun savedValuesLike(prefix: String, limit: Int = 100): List<SavedValue>
    @Query(SavedStateSql.SELECT_RANGE) suspend fun savedValuesRange(start: String, end: String, limit: Int = 100): List<SavedValue>
    @Query(SavedStateSql.PRUNE_RANGE) suspend fun pruneSavedRange(start: String, end: String, keep: Int): Int
    @Query("DELETE FROM saved_state WHERE `key` = :key") suspend fun removeSaved(key: String)

    /** Looks up saved rows matching a LIKE prefix, using the primary-key range index when the pattern allows it. */
    suspend fun savedValues(prefix: String, limit: Int = 100): List<SavedValue> {
        val range = SavedStatePrefix.rangeForLike(prefix)
        return if (range != null) savedValuesRange(range.first, range.second, limit) else savedValuesLike(prefix, limit)
    }

    /** Deletes rows matching an indexable LIKE prefix beyond the newest [keep] rows in one statement. */
    suspend fun pruneSavedPrefix(prefix: String, keep: Int): Int {
        val range = SavedStatePrefix.rangeForLike(prefix) ?: return 0
        return pruneSavedRange(range.first, range.second, keep)
    }
}

// Bump VERSION together with a new app/schemas/<version>.json and an ExplorerMigrations step (docs/DATABASE.md).
@Database(entities = [FileTask::class, TaskItem::class, TrashItem::class, SavedValue::class], version = ExplorerDatabase.VERSION, exportSchema = true)
abstract class ExplorerDatabase : RoomDatabase() {
    abstract fun dao(): ExplorerDao
    companion object {
        const val VERSION = 1
        const val NAME = "explorer.db"
        @Volatile private var instance: ExplorerDatabase? = null
        fun get(context: Context): ExplorerDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, ExplorerDatabase::class.java, NAME)
                .addMigrations(*ExplorerMigrations.ALL.toTypedArray())
                .openHelperFactory(BackupBeforeMigrationFactory(FrameworkSQLiteOpenHelperFactory(), ::AndroidSQLiteDriver, VERSION))
                .build().also { instance = it }
        }
    }
}
