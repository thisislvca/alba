package me.lvca.alba.engine.database

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@androidx.room.TypeConverters(TransferStateConverters::class)
@Database(
    entities = [
        CatalogItemEntity::class,
        MediaCacheEntity::class,
        CatalogCheckpointEntity::class,
        UploadTransferEntity::class,
        AccountEntity::class,
        StagedSourceEntity::class,
        TransferEntity::class,
        UploadAttemptEntity::class,
        UploadAcceptanceEntity::class,
        UploadUncertaintyEntity::class,
        AccountWriteSlotEntity::class,
        RemoteAssetPairEntity::class,
        ReconciliationMatchEntity::class,
        AssetLinkEntity::class,
        VerificationProofEntity::class,
        UploadSuppressionEntity::class,
        BackupEnrollmentDraftEntity::class,
        BackupEnrollmentEntity::class,
        LocalAssetEntity::class,
        MediaStoreCheckpointEntity::class,
        ReclaimProposalEntity::class,
        ReclaimProposalItemEntity::class,
        TrashAttemptEntity::class,
        TrashObligationEntity::class,
        CollectionEntity::class, CollectionMemberEntity::class, BatchItemEntity::class, UploadCheckpointEntity::class,
        UploadPauseEntity::class, DiscoveryFailureEntity::class, CatalogScanEntity::class, MotionPhotoPartEntity::class,
    ],
    version = 27,
    exportSchema = true,
    autoMigrations = [
        AutoMigration(from = 2, to = 5), AutoMigration(from = 7, to = 8), AutoMigration(from = 14, to = 15), AutoMigration(from = 15, to = 16),
        // Shared albums keep who they are shared with and when a temporary one expires.
        AutoMigration(from = 20, to = 21),
        // Shared albums keep when they were shared, for ordering them by activity.
        AutoMigration(from = 22, to = 23),
    ],
)
abstract class AlbaDatabase : RoomDatabase() {
    abstract fun libraryDao(): LibraryDao
    abstract fun catalogDao(): CatalogDao
    abstract fun catalogSyncDao(): CatalogSyncDao
    abstract fun offlineThumbnailDao(): OfflineThumbnailDao
    abstract fun uploadCheckpointDao(): UploadCheckpointDao

    abstract fun accountDao(): AccountDao
    abstract fun transferDao(): TransferDao
    abstract fun verificationDao(): VerificationDao
    abstract fun backupDao(): BackupDao
    abstract fun localAssetDao(): LocalAssetDao
    abstract fun trashDao(): TrashDao
    abstract fun motionPhotoDao(): MotionPhotoDao

    companion object {
        /**
         * Motion photos: the video part of a motion photo backed up as a Live Photo, or as a photo and a video, one row per
         * still. Nothing existing changes; motion photos backed up before stay stills.
         */
        internal val MIGRATION_25_26 = object : Migration(25, 26) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `motion_photo_parts` (`transferId` TEXT NOT NULL, `accountId` TEXT NOT NULL, " +
                        "`mediaId` TEXT, `mode` TEXT NOT NULL, `state` TEXT NOT NULL, `contentIdentifier` TEXT NOT NULL, `format` TEXT, " +
                        "`videoOffset` INTEGER, `videoByteCount` INTEGER, `videoSha256Hex` TEXT, `durationNanos` INTEGER, " +
                        "`stillTimeNanos` INTEGER, `width` INTEGER, `height` INTEGER, `attachRound` INTEGER NOT NULL, " +
                        "`tries` INTEGER NOT NULL, `nextTryAtEpochMillis` INTEGER, `message` TEXT, `videoTransferId` TEXT, " +
                        "`masterRecordName` TEXT, `assetRecordName` TEXT, `receiptFileChecksum` TEXT, `mediaGroupIdWritten` INTEGER, " +
                        "`attachedAtEpochMillis` INTEGER, `byteCheckedAtEpochMillis` INTEGER, `createdAtEpochMillis` INTEGER NOT NULL, " +
                        "`updatedAtEpochMillis` INTEGER NOT NULL, PRIMARY KEY(`transferId`))",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_motion_photo_parts_accountId_mediaId` ON `motion_photo_parts` (`accountId`, `mediaId`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_motion_photo_parts_accountId_state` ON `motion_photo_parts` (`accountId`, `state`)",
                )
            }
        }

        internal val MIGRATION_26_27 = object : Migration(26, 27) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE transfers ADD COLUMN activityDismissedStateVersion INTEGER")
                db.execSQL("ALTER TABLE batch_items ADD COLUMN activityDismissed INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * Self-healing: a transfer keeps why it stopped for good, and when its upload became uncertain and was last looked
         * for in a refreshed iCloud library. Uploads already uncertain start their healing window now, and give back the
         * write slot they held, since the suppression of their bytes is what keeps them from being sent twice. An upload
         * iCloud could not process is recorded as rejected, which nothing retries.
         */
        internal val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE transfers ADD COLUMN failureReason TEXT")
                db.execSQL("ALTER TABLE transfers ADD COLUMN unresolvedSinceEpochMillis INTEGER")
                db.execSQL("ALTER TABLE transfers ADD COLUMN healCheckedAtEpochMillis INTEGER")
                db.execSQL(
                    "UPDATE transfers SET unresolvedSinceEpochMillis = updatedAtEpochMillis WHERE state IN ('AMBIGUOUS', 'NOT_OBSERVED')",
                )
                db.execSQL(
                    "UPDATE transfers SET failureReason = 'ICLOUD_REJECTED' " +
                        "WHERE state = 'NOT_OBSERVED' AND message = 'upload_processing_failed'",
                )
                db.execSQL(
                    "DELETE FROM account_write_slots WHERE attemptId IN (SELECT activeAttemptId FROM transfers " +
                        "WHERE state IN ('AMBIGUOUS', 'NOT_OBSERVED', 'ABANDONED') AND activeAttemptId IS NOT NULL)",
                )
            }
        }

        /**
         * Receipt verification: an acceptance keeps Apple's upload receipt (size and checksum) and the size and SHA-256
         * of the bytes Alba sent, and a proof says how it was made. Every proof before this was a byte comparison.
         * Parallel uploads: an account holds up to three write slots, one per attempt, so the table is keyed by attempt.
         */
        internal val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE upload_acceptances ADD COLUMN receiptByteCount INTEGER")
                db.execSQL("ALTER TABLE upload_acceptances ADD COLUMN receiptFileChecksum TEXT")
                db.execSQL("ALTER TABLE upload_acceptances ADD COLUMN sentByteCount INTEGER")
                db.execSQL("ALTER TABLE upload_acceptances ADD COLUMN sentSha256Hex TEXT")
                db.execSQL("ALTER TABLE verification_proofs ADD COLUMN method TEXT NOT NULL DEFAULT 'BYTES'")
                db.execSQL("ALTER TABLE verification_proofs ADD COLUMN byteCheckedAtEpochMillis INTEGER")
                db.execSQL("UPDATE verification_proofs SET byteCheckedAtEpochMillis = verifiedAtEpochMillis")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `account_write_slots_new` (`accountId` TEXT NOT NULL, `attemptId` TEXT NOT NULL, " +
                        "`authEpoch` INTEGER NOT NULL, `acquiredAtEpochMillis` INTEGER NOT NULL, PRIMARY KEY(`attemptId`))",
                )
                db.execSQL(
                    "INSERT INTO account_write_slots_new (accountId, attemptId, authEpoch, acquiredAtEpochMillis) " +
                        "SELECT accountId, attemptId, authEpoch, acquiredAtEpochMillis FROM account_write_slots",
                )
                db.execSQL("DROP TABLE account_write_slots")
                db.execSQL("ALTER TABLE account_write_slots_new RENAME TO account_write_slots")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_account_write_slots_accountId` ON `account_write_slots` (`accountId`)")
            }
        }

        /**
         * Lets backup cover what was already on the phone at enrollment, with existing enrollments covering new items
         * only, lets a transfer start a fresh attempt after one proven never to have reached iCloud, and keeps each
         * staged original's capture time. Sources staged before keep sending their modification date.
         */
        internal val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE backup_enrollments ADD COLUMN includeExisting INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE transfers ADD COLUMN automaticRetries INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE transfers ADD COLUMN notBeforeEpochMillis INTEGER")
                db.execSQL("ALTER TABLE staged_sources ADD COLUMN capturedAtEpochMillis INTEGER")
                db.execSQL("ALTER TABLE staged_sources ADD COLUMN captureOffsetMinutes INTEGER")
                db.execSQL("DROP INDEX IF EXISTS `index_upload_attempts_transferId`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_upload_attempts_transferId` ON `upload_attempts` (`transferId`)")
            }
        }

        /**
         * Records whether backup already looked for each transfer's bytes in the iCloud library, indexes catalog sizes,
         * which that lookup starts from, and renames verified pairs to the database scope the gallery's links look for.
         */
        internal val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE transfers ADD COLUMN existingCopyCheck TEXT")
                db.execSQL("ALTER TABLE transfers ADD COLUMN existingCopyFirstFailureAtEpochMillis INTEGER")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_catalog_items_byteCount` ON `catalog_items` (`byteCount`)")
                // Verified pairs were stored under the full database name, which the gallery's display links never
                // matched, so verified phone items did not merge with their iCloud copies.
                db.execSQL(
                    "UPDATE remote_asset_pairs SET databaseScope = '${RemoteAssetPairEntity.PRIVATE_DATABASE_SCOPE}' " +
                        "WHERE databaseScope = 'com.apple.photos.cloud/private'",
                )
            }
        }

        /**
         * Records whether a library read is the library's first load. A read already running counts as one only when
         * the account has no change token and no row an earlier read stored, so a rescan of a stored library is quiet.
         */
        internal val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE catalog_scans ADD COLUMN initialLoad INTEGER NOT NULL DEFAULT 1")
                db.execSQL(
                    "UPDATE catalog_scans SET initialLoad = 0 WHERE " +
                        "EXISTS (SELECT 1 FROM catalog_checkpoints WHERE scope = 'icloud:' || catalog_scans.account) OR " +
                        "EXISTS (SELECT 1 FROM catalog_items WHERE origin = 'ICLOUD' AND " +
                        "substr(mediaId, 1, length(catalog_scans.account) + 8) = 'icloud:' || catalog_scans.account || ':' " +
                        "AND lastSeenScanId != catalog_scans.scanId)",
                )
            }
        }

        /** Adds the resumable library read and indexes the iCloud record names that library changes refer to. */
        internal val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `catalog_scans` (`account` TEXT NOT NULL, `scanId` TEXT NOT NULL, " +
                    "`cursor` TEXT, `pagesComplete` INTEGER NOT NULL, `catchUpToken` TEXT, `loadedCount` INTEGER NOT NULL, " +
                    "`totalCount` INTEGER, `startedAtEpochMillis` INTEGER NOT NULL, `updatedAtEpochMillis` INTEGER NOT NULL, " +
                    "`restarted` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`account`))")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_catalog_items_masterRecordName` ON `catalog_items` (`masterRecordName`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_catalog_items_assetRecordName` ON `catalog_items` (`assetRecordName`)")
            }
        }

        /** Adds Hidden and the descriptive fields (title, caption, location, time zone, burst), then rehydrates iCloud. */
        internal val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                listOf("isHidden INTEGER NOT NULL DEFAULT 0", "caption TEXT", "description TEXT", "latitude REAL",
                    "longitude REAL", "altitude REAL", "timeZoneOffsetSeconds INTEGER", "burstId TEXT")
                    .forEach { db.execSQL("ALTER TABLE catalog_items ADD COLUMN $it") }
                // The next refresh reads the new fields for every photo, keeping cached files and pending uploads.
                db.execSQL("DELETE FROM catalog_checkpoints WHERE scope LIKE 'icloud:%'")
            }
        }

        private val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS media_cache (mediaId TEXT NOT NULL PRIMARY KEY, previewCachePath TEXT, viewerCachePath TEXT, originalCachePath TEXT, motionCachePath TEXT, resourceFingerprint TEXT NOT NULL, FOREIGN KEY(mediaId) REFERENCES catalog_items(mediaId) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("INSERT INTO media_cache SELECT mediaId, previewCachePath, viewerCachePath, originalCachePath, motionCachePath, resourceFingerprint FROM catalog_items")
                db.execSQL("UPDATE catalog_items SET previewCachePath = NULL, viewerCachePath = NULL, originalCachePath = NULL, motionCachePath = NULL")
            }
        }

        private val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                listOf("sharedGeneration TEXT", "sharedRole TEXT", "sharedOwnerName TEXT", "sharedParticipantCount INTEGER", "sharedWebUrl TEXT")
                    .forEach { db.execSQL("ALTER TABLE collections ADD COLUMN $it") }
            }
        }

        private val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE staged_sources ADD COLUMN lastModifiedAtEpochMillis INTEGER")
                db.execSQL("ALTER TABLE upload_acceptances ADD COLUMN uploadJobId TEXT")
                // Refresh cloud metadata with corrected duration units and original MIME types.
                db.execSQL("UPDATE catalog_items SET durationMillis = NULL WHERE origin = 'ICLOUD'")
                db.execSQL("DELETE FROM catalog_checkpoints WHERE scope LIKE 'icloud:%'")
            }
        }

        private val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                listOf("viewerCachePath TEXT", "byteCount INTEGER", "deviceFolderId TEXT", "deviceFolderName TEXT",
                    "localFavorite INTEGER NOT NULL DEFAULT 0", "isTrashed INTEGER NOT NULL DEFAULT 0", "expiresAtEpochMillis INTEGER")
                    .forEach { db.execSQL("ALTER TABLE catalog_items ADD COLUMN $it") }
            }
        }

        private val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE catalog_items ADD COLUMN addedAtEpochMillis INTEGER")
                // Rehydrate the new field without discarding cached files or pending uploads.
                db.execSQL("DELETE FROM catalog_checkpoints WHERE scope LIKE 'icloud:%'")
            }
        }

        private val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE catalog_items ADD COLUMN motionCachePath TEXT")
                db.execSQL("ALTER TABLE catalog_items ADD COLUMN motionMimeType TEXT NOT NULL DEFAULT 'video/quicktime'")
                // Existing records need the newly requested complementary Live Photo resources.
                db.execSQL("DELETE FROM catalog_checkpoints WHERE scope LIKE 'icloud:%'")
            }
        }

        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE catalog_items ADD COLUMN kind TEXT NOT NULL DEFAULT 'PHOTO'")
                db.execSQL("ALTER TABLE catalog_items ADD COLUMN mimeType TEXT NOT NULL DEFAULT 'image/jpeg'")
                db.execSQL("ALTER TABLE catalog_items ADD COLUMN durationMillis INTEGER")
                db.execSQL("ALTER TABLE catalog_items ADD COLUMN masterRecordName TEXT")
                db.execSQL("ALTER TABLE catalog_items ADD COLUMN assetRecordName TEXT")
                db.execSQL("ALTER TABLE catalog_items ADD COLUMN resourceFingerprint TEXT NOT NULL DEFAULT ''")
                db.execSQL("CREATE TABLE collections (account TEXT NOT NULL, collectionId TEXT NOT NULL, name TEXT NOT NULL, parentId TEXT, isFolder INTEGER NOT NULL, position INTEGER NOT NULL, PRIMARY KEY(account, collectionId))")
                db.execSQL("CREATE TABLE collection_members (account TEXT NOT NULL, collectionId TEXT NOT NULL, mediaId TEXT NOT NULL, PRIMARY KEY(account, collectionId, mediaId))")
                db.execSQL("CREATE TABLE batch_items (batchId TEXT NOT NULL, mediaId TEXT NOT NULL, account TEXT NOT NULL, action TEXT NOT NULL, state TEXT NOT NULL, message TEXT, createdAt INTEGER NOT NULL, PRIMARY KEY(batchId, mediaId))")
                db.execSQL("CREATE TABLE upload_checkpoints (attemptId TEXT NOT NULL PRIMARY KEY, phase TEXT NOT NULL, sealedPayload BLOB NOT NULL, updatedAt INTEGER NOT NULL)")
                db.execSQL("DELETE FROM catalog_checkpoints WHERE scope LIKE 'icloud:%'")
            }
        }
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `upload_transfers` (
                        `transferId` TEXT NOT NULL,
                        `mediaId` TEXT NOT NULL,
                        `fileName` TEXT NOT NULL,
                        `accountLabel` TEXT NOT NULL,
                        `sourceRevision` TEXT NOT NULL,
                        `localUri` TEXT NOT NULL,
                        `stagedPath` TEXT NOT NULL,
                        `byteCount` INTEGER NOT NULL,
                        `sha256Hex` TEXT NOT NULL,
                        `state` TEXT NOT NULL,
                        `createdAtEpochMillis` INTEGER NOT NULL,
                        `updatedAtEpochMillis` INTEGER NOT NULL,
                        `message` TEXT,
                        PRIMARY KEY(`transferId`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_upload_transfers_mediaId` ON `upload_transfers` (`mediaId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_upload_transfers_accountLabel` ON `upload_transfers` (`accountLabel`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_upload_transfers_state` ON `upload_transfers` (`state`)")
            }
        }

        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP INDEX IF EXISTS `index_catalog_items_capturedAtEpochMillis`")
                db.execSQL("DROP INDEX IF EXISTS `index_catalog_items_origin`")
                db.execSQL("DROP INDEX IF EXISTS `index_catalog_items_lastSeenScanId`")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_catalog_items_capturedAtEpochMillis_mediaId` " +
                        "ON `catalog_items` (`capturedAtEpochMillis`, `mediaId`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_catalog_items_origin_lastSeenScanId` " +
                        "ON `catalog_items` (`origin`, `lastSeenScanId`)",
                )

                db.execSQL("ALTER TABLE `staged_sources` ADD COLUMN `releasedAtEpochMillis` INTEGER")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transfers_state` ON `transfers` (`state`)")

                db.execSQL("DROP INDEX IF EXISTS `index_verification_proofs_mediaId`")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                        "`index_verification_proofs_mediaId_accountId_invalidatedAtEpochMillis_verifiedAtEpochMillis` " +
                        "ON `verification_proofs` " +
                        "(`mediaId`, `accountId`, `invalidatedAtEpochMillis`, `verifiedAtEpochMillis`)",
                )

                db.execSQL("DROP INDEX IF EXISTS `index_local_assets_generationModified`")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                        "`index_local_assets_volumeName_volumeVersion_permissionFingerprint_generationModified_" +
                        "mediaStoreId_mimeType` ON `local_assets` " +
                        "(`volumeName`, `volumeVersion`, `permissionFingerprint`, `generationModified`, " +
                        "`mediaStoreId`, `mimeType`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_trash_attempts_consentDisposition` " +
                        "ON `trash_attempts` (`consentDisposition`)",
                )
            }
        }

        fun create(context: Context): AlbaDatabase = Room.databaseBuilder(
            context.applicationContext,
            AlbaDatabase::class.java,
            // Named before the Alba rename and stored on devices; keep it.
            "mela-catalog.db",
        ).addMigrations(MIGRATION_1_2, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_16_17, MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20, MIGRATION_21_22, MIGRATION_23_24, MIGRATION_24_25, MIGRATION_25_26, MIGRATION_26_27).build()
    }
}
