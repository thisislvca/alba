package me.lvca.alba.engine.database

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** A library row a full read did not see, with its iCloud asset record name. */
data class UnseenRow(val mediaId: String, val assetRecordName: String?)

data class DisplayLink(val cloudId: String, val deviceId: String, val accountId: String)

private const val CATALOG_WITH_CACHE = """
SELECT c.mediaId,
    c.fileName,
    c.capturedAtEpochMillis,
    c.width,
    c.height,
    c.origin,
    c.sourceRevision,
    c.localUri,
    cache.previewCachePath,
    cache.originalCachePath,
    c.accentStartArgb,
    c.accentEndArgb,
    c.lastSeenScanId,
    c.kind,
    c.mimeType,
    c.durationMillis,
    cache.motionCachePath,
    c.motionMimeType,
    c.masterRecordName,
    c.assetRecordName,
    c.resourceFingerprint,
    c.addedAtEpochMillis,
    cache.viewerCachePath,
    c.byteCount,
    c.deviceFolderId,
    c.deviceFolderName,
    c.localFavorite,
    c.isTrashed,
    c.expiresAtEpochMillis,
    c.isHidden,
    c.caption,
    c.description,
    c.latitude,
    c.longitude,
    c.altitude,
    c.timeZoneOffsetSeconds,
    c.burstId
FROM catalog_items c
LEFT JOIN media_cache cache ON cache.mediaId = c.mediaId AND cache.resourceFingerprint = c.resourceFingerprint
"""

/*
 * Reads that can return thousands of rows are @Transaction. Such a read fills several 2 MB cursor windows, and outside a
 * transaction each window is filled by running the query again: a write that commits between two fills (a refresh page,
 * a thumbnail's path, a phone scan) shifts the rows under the cursor, so rows repeat or go missing, and a window past
 * the new end fails with "Couldn't read row N, col 0 from CursorWindow". In one read transaction the whole read sees
 * one snapshot; with write-ahead logging it does not hold up writers.
 */
@Dao
interface CatalogDao {
    @Query("SELECT * FROM catalog_items WHERE origin = 'DEVICE' AND localFavorite = 1")
    suspend fun localFavorites(): List<CatalogItemEntity>

    @Transaction
    @Query("""
        SELECT DISTINCT c.mediaId AS cloudId, d.mediaId AS deviceId, p.accountId AS accountId
        FROM verification_proofs p JOIN asset_links l ON l.linkId = p.linkId
        JOIN remote_asset_pairs r ON r.remotePairId = p.remotePairId
        JOIN accounts a ON a.accountId = p.accountId AND a.active = 1
        JOIN catalog_items d ON d.mediaId = p.mediaId AND d.origin = 'DEVICE'
        JOIN catalog_items c ON c.masterRecordName = r.masterRecordName AND c.assetRecordName = r.assetRecordName AND c.origin = 'ICLOUD'
        WHERE p.invalidatedAtEpochMillis IS NULL AND l.status = 'CURRENT' AND l.accountId = p.accountId
        AND r.accountId = p.accountId AND d.sourceRevision = p.sourceRevision AND d.isTrashed = 0
        AND c.mediaId NOT LIKE 'shared:%' AND r.databaseScope = '${RemoteAssetPairEntity.PRIVATE_DATABASE_SCOPE}' AND r.zoneName = 'PrimarySync'
        AND c.isTrashed = 0 AND c.sourceRevision = p.masterChangeTag || ':' || p.assetChangeTag
        AND r.masterDeleted = 0 AND r.assetDeleted = 0 AND r.relationIsCurrent = 1
    """)
    fun observeDisplayLinks(): Flow<List<DisplayLink>>

    @Query("UPDATE catalog_items SET localFavorite = :favorite WHERE mediaId = :id AND origin = 'DEVICE'")
    suspend fun setLocalFavorite(id: String, favorite: Boolean)
    @Query("UPDATE media_cache SET viewerCachePath = :path WHERE mediaId = :id")
    suspend fun setViewerPath(id: String, path: String)
    @Query("UPDATE media_cache SET viewerCachePath = NULL WHERE viewerCachePath IN (:paths)")
    suspend fun clearViewerPaths(paths: List<String>)
    @Query("""UPDATE media_cache SET
        originalCachePath = CASE WHEN originalCachePath IN (:paths) THEN NULL ELSE originalCachePath END,
        motionCachePath = CASE WHEN motionCachePath IN (:paths) THEN NULL ELSE motionCachePath END""")
    suspend fun clearOriginalPaths(paths: List<String>)

    @Query("SELECT * FROM catalog_checkpoints WHERE scope = :scope") suspend fun checkpoint(scope: String): CatalogCheckpointEntity?

    /**
     * The account's library items, not in Recently Deleted, whose original is [byteCount] bytes. [prefix] is the account's
     * `icloud:<namespace>:` id prefix, which leaves out shared albums and other accounts.
     */
    @Query(
        """
        SELECT * FROM catalog_items
        WHERE byteCount = :byteCount AND origin = 'ICLOUD' AND isTrashed = 0
          AND substr(mediaId, 1, length(:prefix)) = :prefix
          AND masterRecordName IS NOT NULL AND assetRecordName IS NOT NULL
        ORDER BY mediaId LIMIT :limit
        """,
    )
    suspend fun librarySameSize(prefix: String, byteCount: Long, limit: Int): List<CatalogItemEntity>
    @Transaction
    @Query(
        """
        SELECT * FROM catalog_items
        ORDER BY capturedAtEpochMillis DESC, mediaId DESC
        """,
    )
    fun observeAll(): Flow<List<CatalogItemEntity>>

    /** The first [limit] rows of [observeAll], for the first screen of the library. */
    @Query("SELECT * FROM catalog_items ORDER BY capturedAtEpochMillis DESC, mediaId DESC LIMIT :limit")
    suspend fun newest(limit: Int): List<CatalogItemEntity>

    @Query(CATALOG_WITH_CACHE + " WHERE c.mediaId IN (:ids)")
    suspend fun findByIds(ids: List<String>): List<CatalogItemEntity>

    @Query(CATALOG_WITH_CACHE + " WHERE c.mediaId = :mediaId")
    suspend fun findById(mediaId: String): CatalogItemEntity?

    @Transaction
    @Query("SELECT * FROM media_cache")
    fun observeCache(): Flow<List<MediaCacheEntity>>

    @Upsert
    suspend fun upsertCache(items: List<MediaCacheEntity>)

    @Upsert
    suspend fun upsertMetadata(items: List<CatalogItemEntity>)

    @Transaction
    suspend fun upsertItems(items: List<CatalogItemEntity>) {
        // Keep the legacy nullable columns empty. Paths now live only in media_cache.
        upsertMetadata(items.map { it.copy(previewCachePath = null, viewerCachePath = null,
            originalCachePath = null, motionCachePath = null) })
        upsertCache(items.map { MediaCacheEntity(it.mediaId, it.previewCachePath, it.viewerCachePath,
            it.originalCachePath, it.motionCachePath, it.resourceFingerprint) })
    }

    @Query("DELETE FROM catalog_items WHERE origin = :origin AND lastSeenScanId != :scanId")
    suspend fun deleteMissing(origin: String, scanId: String)

    @Query("DELETE FROM catalog_items WHERE origin = :origin")
    suspend fun deleteByOrigin(origin: String)

    @Query("DELETE FROM catalog_checkpoints WHERE scope LIKE :scopePattern")
    suspend fun deleteCheckpoints(scopePattern: String)

    @Query("UPDATE media_cache SET previewCachePath = :path WHERE mediaId = :mediaId")
    suspend fun setPreviewPath(mediaId: String, path: String)

    @Query("UPDATE media_cache SET previewCachePath = NULL WHERE previewCachePath IN (:paths)")
    suspend fun clearPreviewPaths(paths: List<String>): Int

    @Query("UPDATE media_cache SET originalCachePath = :path WHERE mediaId = :mediaId")
    suspend fun setOriginalPath(mediaId: String, path: String?)

    @Query("UPDATE media_cache SET motionCachePath = :path WHERE mediaId = :mediaId")
    suspend fun setMotionPath(mediaId: String, path: String?)

    @Upsert
    suspend fun upsertCheckpoint(checkpoint: CatalogCheckpointEntity)
}

/**
 * What syncing the iCloud library needs: the unfinished first read, and queries that page through the catalog or change
 * it in place instead of loading it whole, so memory stays flat in the library's size.
 */
@Dao
interface CatalogSyncDao {
    /** Up to [limit] iCloud rows after [after] in media id order, for walking the catalog in pages. */
    @Query(CATALOG_WITH_CACHE + " WHERE c.origin = 'ICLOUD' AND c.mediaId > :after ORDER BY c.mediaId LIMIT :limit")
    suspend fun cloudItemsAfter(after: String, limit: Int): List<CatalogItemEntity>

    /** iCloud rows whose media id starts with [prefix], such as one account's shared-album items. */
    @Transaction
    @Query(CATALOG_WITH_CACHE + " WHERE c.origin = 'ICLOUD' AND substr(c.mediaId, 1, length(:prefix)) = :prefix")
    suspend fun cloudItemsWithPrefix(prefix: String): List<CatalogItemEntity>

    /** The Hidden album's last rows for the account whose media ids start with [prefix]. */
    @Query(CATALOG_WITH_CACHE + """ WHERE c.origin = 'ICLOUD' AND c.isHidden = 1 AND c.isTrashed = 0
        AND substr(c.mediaId, 1, length(:prefix)) = :prefix""")
    suspend fun hiddenCloudItems(prefix: String): List<CatalogItemEntity>

    /** The library assets that belong to iCloud master record [master], to resolve a change to the master. */
    @Query("""SELECT assetRecordName FROM catalog_items WHERE origin = 'ICLOUD' AND masterRecordName = :master
        AND assetRecordName IS NOT NULL AND isTrashed = 0 AND mediaId NOT LIKE 'shared:%'""")
    suspend fun assetRecordNames(master: String): List<String>

    /**
     * Up to [limit] of the account's library rows after [after] that the read [scanId] has not seen, to check by name
     * whether they still exist. Recently Deleted and Hidden have their own snapshots.
     */
    @Query("""SELECT mediaId, assetRecordName FROM catalog_items WHERE origin = 'ICLOUD'
        AND substr(mediaId, 1, length(:prefix)) = :prefix AND lastSeenScanId != :scanId AND lastSeenScanId != ''
        AND isTrashed = 0 AND isHidden = 0
        AND mediaId > :after ORDER BY mediaId LIMIT :limit""")
    suspend fun unseenLibraryRows(prefix: String, scanId: String, after: String, limit: Int): List<UnseenRow>

    @Query("DELETE FROM catalog_checkpoints WHERE scope = :scope")
    suspend fun deleteCheckpoint(scope: String)

    /** Every iCloud account's checkpoint, whose time is when its last finished refresh ran. */
    @Query("SELECT * FROM catalog_checkpoints WHERE scope LIKE 'icloud:%'")
    fun observeCloudCheckpoints(): Flow<List<CatalogCheckpointEntity>>

    @Query("SELECT COUNT(*) FROM catalog_items WHERE origin = 'ICLOUD'")
    suspend fun cloudCount(): Int

    /** Whether any iCloud row whose media id starts with [prefix] is stored, such as one account's library. */
    @Query("SELECT EXISTS(SELECT 1 FROM catalog_items WHERE origin = 'ICLOUD' AND substr(mediaId, 1, length(:prefix)) = :prefix)")
    suspend fun hasCloudItemsWithPrefix(prefix: String): Boolean

    @Query("SELECT mediaId FROM catalog_items WHERE origin = 'ICLOUD' AND mediaId IN (:ids)")
    suspend fun existingIds(ids: List<String>): List<String>

    /**
     * Marks the library rows for these iCloud record names as no longer seen; publishing removes them unless a
     * snapshot read in the same refresh, such as Recently Deleted, still lists them.
     */
    @Query("""UPDATE catalog_items SET lastSeenScanId = '' WHERE origin = 'ICLOUD' AND mediaId NOT LIKE 'shared:%'
        AND (assetRecordName IN (:assetNames) OR masterRecordName IN (:masterNames) OR mediaId IN (:mediaIds))""")
    suspend fun unstampRecords(assetNames: List<String>, masterNames: List<String>, mediaIds: List<String>)

    /** Marks these rows as seen by the read [scanId], keeping them when it publishes. */
    @Query("UPDATE catalog_items SET lastSeenScanId = :scanId WHERE mediaId IN (:ids)")
    suspend fun stampRows(ids: List<String>, scanId: String)

    /** Marks every iCloud row a finished library read did not see. */
    @Query("UPDATE catalog_items SET lastSeenScanId = '' WHERE origin = 'ICLOUD' AND lastSeenScanId != :scanId")
    suspend fun unstampOutsideScan(scanId: String)

    /** Marks the rows that Recently Deleted and shared albums replace whole on every refresh. */
    @Query("UPDATE catalog_items SET lastSeenScanId = '' WHERE origin = 'ICLOUD' AND (isTrashed = 1 OR mediaId LIKE 'shared:%')")
    suspend fun unstampSnapshots()

    @Query("DELETE FROM catalog_items WHERE origin = 'ICLOUD' AND lastSeenScanId = ''")
    suspend fun deleteUnstamped()

    /** Marks the iCloud rows whose media id starts with [prefix], such as one account's shared-album items, as not seen. */
    @Query("UPDATE catalog_items SET lastSeenScanId = '' WHERE origin = 'ICLOUD' AND substr(mediaId, 1, length(:prefix)) = :prefix")
    suspend fun unstampWithPrefix(prefix: String)

    /** Removes the unseen iCloud rows whose media id starts with [prefix], leaving every other row as it is; returns how many. */
    @Query("DELETE FROM catalog_items WHERE origin = 'ICLOUD' AND lastSeenScanId = '' AND substr(mediaId, 1, length(:prefix)) = :prefix")
    suspend fun deleteUnstampedWithPrefix(prefix: String): Int

    /** Every cached file an iCloud row still points at, for pruning the cache without loading the catalog. */
    @Transaction
    @Query("""
        SELECT m.previewCachePath FROM media_cache m JOIN catalog_items c ON c.mediaId = m.mediaId
            AND c.resourceFingerprint = m.resourceFingerprint WHERE c.origin = 'ICLOUD' AND m.previewCachePath IS NOT NULL
        UNION ALL SELECT m.viewerCachePath FROM media_cache m JOIN catalog_items c ON c.mediaId = m.mediaId
            AND c.resourceFingerprint = m.resourceFingerprint WHERE c.origin = 'ICLOUD' AND m.viewerCachePath IS NOT NULL
        UNION ALL SELECT m.originalCachePath FROM media_cache m JOIN catalog_items c ON c.mediaId = m.mediaId
            AND c.resourceFingerprint = m.resourceFingerprint WHERE c.origin = 'ICLOUD' AND m.originalCachePath IS NOT NULL
        UNION ALL SELECT m.motionCachePath FROM media_cache m JOIN catalog_items c ON c.mediaId = m.mediaId
            AND c.resourceFingerprint = m.resourceFingerprint WHERE c.origin = 'ICLOUD' AND m.motionCachePath IS NOT NULL
    """)
    suspend fun cloudCachePaths(): List<String>

    @Query("SELECT * FROM catalog_scans WHERE account = :account")
    suspend fun scan(account: String): CatalogScanEntity?

    @Query("SELECT * FROM catalog_scans")
    fun observeScans(): Flow<List<CatalogScanEntity>>

    @Upsert
    suspend fun upsertScan(scan: CatalogScanEntity)

    @Query("DELETE FROM catalog_scans WHERE account = :account")
    suspend fun deleteScan(account: String)

    /** A read under any other account is discarded: it never continues after an account change. */
    @Query("DELETE FROM catalog_scans WHERE account != :account")
    suspend fun deleteOtherScans(account: String)

    @Query("DELETE FROM catalog_scans")
    suspend fun deleteScans()
}
