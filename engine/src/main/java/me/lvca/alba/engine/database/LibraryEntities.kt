package me.lvca.alba.engine.database

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "collections", primaryKeys = ["account", "collectionId"])
data class CollectionEntity(val account: String, val collectionId: String, val name: String,
    val parentId: String?, val isFolder: Boolean, val position: Long,
    val sharedGeneration: String? = null, val sharedRole: String? = null,
    val sharedOwnerName: String? = null, val sharedParticipantCount: Int? = null, val sharedWebUrl: String? = null, val coverMediaId: String? = null,
    /** Names of the people an owned shared album is shared with, one per line. */
    val sharedWith: String? = null, val sharedExpiresAt: Long? = null,
    /** When a shared album was shared, so an album with no items yet still ranks by activity. */
    val sharedCreatedAt: Long? = null)
@Entity(tableName = "collection_members", primaryKeys = ["account", "collectionId", "mediaId"])
data class CollectionMemberEntity(val account: String, val collectionId: String, val mediaId: String)
@Entity(tableName = "batch_items", primaryKeys = ["batchId", "mediaId"])
data class BatchItemEntity(val batchId: String, val mediaId: String, val account: String,
    val action: String, val state: String, val message: String?, val createdAt: Long,
    @ColumnInfo(defaultValue = "0") val activityDismissed: Boolean = false)
@Entity(tableName = "upload_checkpoints")
data class UploadCheckpointEntity(@PrimaryKey val attemptId: String, val phase: String,
    val sealedPayload: ByteArray, val updatedAt: Long)

@Dao
interface LibraryDao {
    @Query("SELECT * FROM collections WHERE account = :account AND collectionId = :id")
    suspend fun collection(account: String, id: String): CollectionEntity?
    @Query("DELETE FROM collection_members WHERE account = :account AND collectionId = :collection AND mediaId = :media")
    suspend fun removeMember(account: String, collection: String, media: String)

    @Query("DELETE FROM collections WHERE account = :account AND collectionId = :id")
    suspend fun deleteCollection(account: String, id: String)
    @Query("DELETE FROM collection_members WHERE account = :account AND collectionId = :id")
    suspend fun deleteCollectionMembers(account: String, id: String)

    // Whole-table reads span several cursor windows: one read transaction keeps them one snapshot (see CatalogDao).
    @Transaction @Query("SELECT * FROM collections ORDER BY position, collectionId") fun observeCollections(): Flow<List<CollectionEntity>>
    @Transaction @Query("SELECT * FROM collection_members") fun observeMembers(): Flow<List<CollectionMemberEntity>>
    @Query("DELETE FROM collections") suspend fun clearCollections()
    @Query("DELETE FROM collection_members WHERE account NOT LIKE 'device:%'") suspend fun clearMembers()
    @Query("""DELETE FROM collection_members WHERE account = :account AND collectionId IN
        (SELECT collectionId FROM collections WHERE account = :account AND sharedGeneration IS NOT NULL)""")
    suspend fun clearSharedMembers(account: String)
    @Query("DELETE FROM collections WHERE account = :account AND sharedGeneration IS NOT NULL")
    suspend fun clearSharedCollections(account: String)
    @Upsert suspend fun putCollections(items: List<CollectionEntity>)
    @Upsert suspend fun putMembers(items: List<CollectionMemberEntity>)
    @Transaction @Query("SELECT * FROM batch_items ORDER BY createdAt, batchId, mediaId") fun observeBatches(): Flow<List<BatchItemEntity>>
    @Query("UPDATE batch_items SET activityDismissed = 1 WHERE account = :account")
    suspend fun dismissActivityBatches(account: String): Int
    @Query("SELECT * FROM batch_items WHERE state IN ('WAITING', 'RUNNING') AND (:localOnly = 0 OR action = 'REMOVE_CACHE') ORDER BY createdAt, batchId, mediaId LIMIT :limit")
    suspend fun pendingBatches(limit: Int = Int.MAX_VALUE, localOnly: Boolean = false): List<BatchItemEntity>
    @Query("SELECT * FROM batch_items WHERE batchId = :id ORDER BY mediaId")
    suspend fun batchItems(id: String): List<BatchItemEntity>
    @Query("SELECT COALESCE(MAX(createdAt), 0) FROM batch_items")
    suspend fun latestBatchCreatedAt(): Long
    @Query("SELECT * FROM batch_items WHERE batchId = :id AND state = 'FAILED'") suspend fun failedBatch(id: String): List<BatchItemEntity>
    @Upsert suspend fun putBatches(items: List<BatchItemEntity>)
    @Query("UPDATE batch_items SET state = 'RUNNING', message = NULL WHERE batchId = :id AND mediaId = :media AND state IN ('WAITING', 'RUNNING')")
    suspend fun startBatchItem(id: String, media: String): Int
    @Query("UPDATE batch_items SET state = :state, message = :message, activityDismissed = 0 WHERE batchId = :id AND mediaId = :media AND state IN ('WAITING', 'RUNNING')")
    suspend fun finishPendingBatch(id: String, media: String, state: String, message: String?)
    @Query("UPDATE batch_items SET state = 'CANCELED', message = NULL, activityDismissed = 0 WHERE batchId = :id AND account = :account AND action IN ('KEEP_OFFLINE', 'SAVE_TO_PHONE') AND state IN ('WAITING', 'RUNNING')")
    suspend fun cancelDownloadBatch(id: String, account: String): Int
    @Query("UPDATE batch_items SET state = 'STOPPED', message = 'Transfer canceled', activityDismissed = 0 WHERE state IN ('WAITING', 'RUNNING')")
    suspend fun stopPendingBatches(): Int
    @Query("UPDATE batch_items SET state = 'FAILED', message = :message, activityDismissed = 0 WHERE batchId = :id AND state = 'WAITING'")
    suspend fun failWaitingBatch(id: String, message: String)
    @Query("SELECT * FROM upload_checkpoints WHERE attemptId = :id") suspend fun checkpoint(id: String): UploadCheckpointEntity?
    @Upsert suspend fun putCheckpoint(value: UploadCheckpointEntity)
}

internal fun BatchItemEntity.toModel() = me.lvca.alba.engine.model.BatchItem(batchId, mediaId, account, action,
    me.lvca.alba.engine.model.BatchItemState.fromStored(state), message, createdAt, activityDismissed)

internal fun CollectionEntity.toModel() = me.lvca.alba.engine.model.GalleryCollection(collectionId, name, parentId, isFolder, position,
    sharedGeneration?.let { me.lvca.alba.engine.model.SharedAlbumInfo(
        me.lvca.alba.engine.model.SharedAlbumGeneration.valueOf(it),
        sharedRole?.let(me.lvca.alba.engine.model.SharedAlbumRole::valueOf) ?: me.lvca.alba.engine.model.SharedAlbumRole.VIEWER,
        sharedOwnerName, sharedParticipantCount, sharedWebUrl, sharedWith?.split('\n')?.filter(String::isNotBlank).orEmpty(),
        sharedExpiresAt, sharedCreatedAt) }, coverMediaId)
internal fun me.lvca.alba.engine.model.GalleryCollection.toEntity(account: String) = CollectionEntity(account, id, name, parentId, isFolder, position,
    shared?.generation?.name, shared?.role?.name, shared?.ownerName, shared?.participantCount, shared?.webUrl, coverMediaId,
    shared?.sharedWith?.takeIf { it.isNotEmpty() }?.joinToString("\n") { it.replace('\n', ' ') }, shared?.expiresAt, shared?.createdAt)
