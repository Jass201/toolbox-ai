package com.toolboxai.app.data.db

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** A saved mini-app or workflow. [definitionJson] is a validated [com.toolboxai.app.miniapp.MiniApp]. */
@Entity(tableName = "tools")
data class ToolEntity(
    @PrimaryKey val id: String,
    val name: String,
    val description: String,
    val category: String,
    val icon: String,
    val version: String,
    val definitionJson: String,
    val isWorkflow: Boolean = false,
    val favorite: Boolean = false,
    val collection: String? = null,
    val testStatus: String = "untested", // passed | failed | manual | untested
    val source: String = "user",          // user | ai | imported
    val savedConfigJson: String? = null,
    val grantedPermissions: String = "", // comma-separated Capability names the user approved
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val lastUsedAt: Long? = null,
)

/** Previous versions of a tool, kept so AI edits can be rolled back. */
@Entity(tableName = "tool_versions", indices = [Index("toolId")])
data class ToolVersionEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0,
    val toolId: String,
    val version: String,
    val definitionJson: String,
    val savedAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "jobs")
data class JobEntity(
    @PrimaryKey val id: String,
    val name: String,
    val kind: String,          // conversion | export | ai | apk_build | workflow | media | tool | error
    val status: String,        // queued | running | succeeded | failed | cancelled
    val progress: Float = 0f,
    val startedAt: Long = System.currentTimeMillis(),
    val finishedAt: Long? = null,
    val outputUris: String = "",   // newline separated
    val error: String? = null,
    val toolId: String? = null,
    val inputJson: String? = null, // for retry
    val workId: String? = null,
)

@Entity(tableName = "conversations")
data class ConversationEntity(
    @PrimaryKey val id: String,
    val title: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "messages", indices = [Index("conversationId")])
data class MessageEntity(
    @PrimaryKey val id: String,
    val conversationId: String,
    val role: String,            // user | assistant | system_note
    val text: String,
    val attachmentsJson: String? = null,
    val payloadJson: String? = null, // structured result (tool draft, run request, app spec)
    val createdAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "recent_files")
data class RecentFileEntity(
    @PrimaryKey val uri: String,
    val name: String,
    val mime: String?,
    val size: Long,
    val openedAt: Long = System.currentTimeMillis(),
    val favorite: Boolean = false,
)

@Entity(tableName = "folders")
data class FolderEntity(
    @PrimaryKey val treeUri: String,
    val name: String,
    val addedAt: Long = System.currentTimeMillis(),
)

@Dao
interface ToolDao {
    @Query("SELECT * FROM tools ORDER BY favorite DESC, COALESCE(lastUsedAt, updatedAt) DESC")
    fun observeAll(): Flow<List<ToolEntity>>
    @Query("SELECT * FROM tools WHERE id = :id") suspend fun get(id: String): ToolEntity?
    @Query("SELECT * FROM tools WHERE id = :id") fun observe(id: String): Flow<ToolEntity?>
    @Upsert suspend fun upsert(tool: ToolEntity)
    @Query("DELETE FROM tools WHERE id = :id") suspend fun delete(id: String)
    @Query("UPDATE tools SET lastUsedAt = :t WHERE id = :id") suspend fun touch(id: String, t: Long = System.currentTimeMillis())
    @Query("UPDATE tools SET favorite = :fav WHERE id = :id") suspend fun setFavorite(id: String, fav: Boolean)
    @Insert suspend fun insertVersion(v: ToolVersionEntity)
    @Query("SELECT * FROM tool_versions WHERE toolId = :id ORDER BY savedAt DESC") suspend fun versions(id: String): List<ToolVersionEntity>
}

@Dao
interface JobDao {
    @Query("SELECT * FROM jobs ORDER BY startedAt DESC LIMIT 500") fun observeAll(): Flow<List<JobEntity>>
    @Query("SELECT * FROM jobs WHERE id = :id") suspend fun get(id: String): JobEntity?
    @Upsert suspend fun upsert(job: JobEntity)
    @Query("UPDATE jobs SET progress = :p, status = 'running' WHERE id = :id") suspend fun progress(id: String, p: Float)
    @Query("DELETE FROM jobs WHERE id = :id") suspend fun delete(id: String)
    @Query("DELETE FROM jobs WHERE status IN ('succeeded','failed','cancelled')") suspend fun clearFinished()
}

@Dao
interface ChatDao {
    @Query("SELECT * FROM conversations ORDER BY updatedAt DESC") fun conversations(): Flow<List<ConversationEntity>>
    @Query("SELECT * FROM messages WHERE conversationId = :cid ORDER BY createdAt") fun messages(cid: String): Flow<List<MessageEntity>>
    @Query("SELECT * FROM messages WHERE conversationId = :cid ORDER BY createdAt") suspend fun messagesOnce(cid: String): List<MessageEntity>
    @Upsert suspend fun upsertConversation(c: ConversationEntity)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertMessage(m: MessageEntity)
    @Query("DELETE FROM conversations WHERE id = :cid") suspend fun deleteConversation(cid: String)
    @Query("DELETE FROM messages WHERE conversationId = :cid") suspend fun deleteMessages(cid: String)
    @Query("DELETE FROM messages WHERE createdAt < :before") suspend fun purgeOlderThan(before: Long)
    @Query("DELETE FROM conversations") suspend fun deleteAllConversations()
    @Query("DELETE FROM messages") suspend fun deleteAllMessages()
}

@Dao
interface FileDao {
    @Query("SELECT * FROM recent_files ORDER BY openedAt DESC LIMIT 100") fun recents(): Flow<List<RecentFileEntity>>
    @Query("SELECT * FROM recent_files WHERE favorite = 1 ORDER BY name") fun favorites(): Flow<List<RecentFileEntity>>
    @Query("SELECT * FROM recent_files WHERE uri = :uri") suspend fun get(uri: String): RecentFileEntity?
    @Upsert suspend fun upsert(f: RecentFileEntity)
    @Query("DELETE FROM recent_files WHERE uri = :uri") suspend fun delete(uri: String)
    @Query("SELECT * FROM folders ORDER BY name") fun folders(): Flow<List<FolderEntity>>
    @Upsert suspend fun addFolder(f: FolderEntity)
    @Delete suspend fun removeFolder(f: FolderEntity)
}

@Database(
    entities = [ToolEntity::class, ToolVersionEntity::class, JobEntity::class, ConversationEntity::class,
        MessageEntity::class, RecentFileEntity::class, FolderEntity::class],
    version = 1,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun tools(): ToolDao
    abstract fun jobs(): JobDao
    abstract fun chat(): ChatDao
    abstract fun files(): FileDao
}
