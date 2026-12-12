package me.lvca.alba.engine.database

import android.content.Context
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AlbaDatabaseMigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AlbaDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(DATABASE_NAME)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(DATABASE_NAME)
    }

    @Test
    fun schemaTwentyFiveAddsMotionPhotoPartsKeepingEveryTransfer() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 25).use { db ->
            db.insertTransfer("verified", "VERIFIED", "attempt-v", "verified_in_icloud")
        }
        helper.runMigrationsAndValidate(DATABASE_NAME, 26, true, AlbaDatabase.MIGRATION_25_26).use { db ->
            db.query("SELECT transferId, state FROM transfers").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("verified", cursor.getString(0))
                assertEquals("VERIFIED", cursor.getString(1))
            }
            db.query("SELECT COUNT(*) FROM motion_photo_parts").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Motion photos backed up before stay stills", 0, cursor.getInt(0))
            }
            db.execSQL(
                "INSERT INTO motion_photo_parts (transferId, accountId, mediaId, mode, state, contentIdentifier, attachRound, tries, " +
                    "createdAtEpochMillis, updatedAtEpochMillis) VALUES ('verified', 'account', 'device:1', 'LIVE_PHOTO', 'DETECTING', 'ID', 0, 0, 1, 1)",
            )
        }
    }

    @Test
    fun schemaTwentySixAddsDismissalWithoutChangingTransferHistory() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 26).use { db ->
            db.insertTransfer("verified", "VERIFIED", "attempt-v", "verified_in_icloud")
            db.execSQL(
                "INSERT INTO batch_items (batchId, mediaId, account, action, state, message, createdAt) " +
                    "VALUES ('batch', 'device:1', 'account', 'UPLOAD', 'DONE', NULL, 77)",
            )
        }
        helper.runMigrationsAndValidate(DATABASE_NAME, 27, true, AlbaDatabase.MIGRATION_26_27).use { db ->
            db.query("SELECT transferId, activityDismissedStateVersion FROM transfers").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("verified", cursor.getString(0))
                assertTrue(cursor.isNull(1))
            }
            db.query("SELECT activityDismissed FROM batch_items").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(0, cursor.getInt(0))
            }
        }
    }

    @Test
    fun schemaTwentyFourStartsHealingUncertainUploadsAndGivesBackTheirWriteSlots() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 24).use { db ->
            db.insertTransfer("ambiguous", "AMBIGUOUS", "attempt-a", "more_than_one_exact_icloud_copy_matched_alba_will_not_upload_again")
            db.insertTransfer("rejected", "NOT_OBSERVED", "attempt-r", "upload_processing_failed")
            db.insertTransfer("checking", "RECONCILING", "attempt-c", null)
            db.execSQL("INSERT INTO account_write_slots VALUES ('account', 'attempt-a', 1, 40)")
            db.execSQL("INSERT INTO account_write_slots VALUES ('account', 'attempt-c', 1, 40)")
        }
        helper.runMigrationsAndValidate(DATABASE_NAME, 25, true, AlbaDatabase.MIGRATION_24_25).use { db ->
            db.query("SELECT transferId, unresolvedSinceEpochMillis, failureReason FROM transfers ORDER BY transferId").use { cursor ->
                val rows = buildList { while (cursor.moveToNext()) add(Triple(cursor.getString(0), cursor.getLongOrNull(1), cursor.getString(2))) }
                assertEquals(
                    listOf(Triple("ambiguous", 77L, null), Triple("checking", null, null), Triple("rejected", 77L, "ICLOUD_REJECTED")),
                    rows,
                )
            }
            db.query("SELECT attemptId FROM account_write_slots").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Only the upload still being checked keeps its slot", "attempt-c", cursor.getString(0))
                assertFalse(cursor.moveToNext())
            }
        }
    }

    private fun androidx.sqlite.db.SupportSQLiteDatabase.insertTransfer(id: String, state: String, attemptId: String, message: String?) {
        execSQL(
            "INSERT INTO transfers (transferId, stagedSourceId, accountId, authEpoch, operationFence, authorityType, authorityId, " +
                "displayName, state, stateVersion, activeAttemptId, createdAtEpochMillis, updatedAtEpochMillis, message) " +
                "VALUES (?, ?, 'account', 1, 1, 'AUTOMATIC', 'enrollment', 'IMG.jpg', ?, 1, ?, 70, 77, ?)",
            arrayOf<Any?>(id, "source-$id", state, attemptId, message),
        )
    }

    private fun android.database.Cursor.getLongOrNull(index: Int): Long? = if (isNull(index)) null else getLong(index)

    @Test
    fun schemaTwentyThreeKeepsProofsAsByteChecksAndLetsAnAccountHoldSeveralWriteSlots() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 23).use { db ->
            db.execSQL(
                "INSERT INTO upload_acceptances (attemptId, requestUuid, masterRecordName, assetRecordName, duplicateHint, " +
                    "receivedAtEpochMillis, uploadJobId) VALUES ('attempt', NULL, 'master', 'asset', 0, 41, 'job')",
            )
            db.execSQL(
                "INSERT INTO verification_proofs (proofId, accountId, verificationAuthEpoch, invocationAuthEpoch, linkId, " +
                    "mediaId, stagedSourceId, sourceRevision, remotePairId, masterChangeTag, assetChangeTag, " +
                    "originalResourceIdentity, byteCount, sha256Hex, verifiedAtEpochMillis) " +
                    "VALUES ('proof', 'account', 1, 1, 'link', 'device:1', 'source', 'rev', 'pair', 'm', 'a', 'res', 7, 'sha', 42)",
            )
            db.execSQL("INSERT INTO account_write_slots VALUES ('account', 'attempt', 1, 40)")
        }
        helper.runMigrationsAndValidate(DATABASE_NAME, 24, true, AlbaDatabase.MIGRATION_23_24).use { db ->
            db.query("SELECT method, byteCheckedAtEpochMillis FROM verification_proofs WHERE proofId = 'proof'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("BYTES", cursor.getString(0))
                assertEquals(42L, cursor.getLong(1))
            }
            db.query("SELECT receiptFileChecksum FROM upload_acceptances WHERE attemptId = 'attempt'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertTrue(cursor.isNull(0))
            }
            db.execSQL("INSERT INTO account_write_slots VALUES ('account', 'second', 1, 43)")
            db.query("SELECT COUNT(*) FROM account_write_slots WHERE accountId = 'account'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(2, cursor.getInt(0))
            }
        }
    }

    @Test
    fun schemaFifteenAddsBackupTablesKeepingTheCatalog() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 15).use { db ->
            db.execSQL("INSERT INTO catalog_items (mediaId,fileName,capturedAtEpochMillis,width,height,origin,sourceRevision," +
                "resourceFingerprint,accentStartArgb,accentEndArgb,lastSeenScanId) " +
                "VALUES ('kept','photo.heic',1,20,30,'ICLOUD','rev','fingerprint',0,0,'scan')")
            db.execSQL("INSERT INTO catalog_checkpoints VALUES ('icloud:account','token',10)")
        }
        // Main's 15 to 16 is an auto migration; Room applies and validates it from the exported schemas.
        helper.runMigrationsAndValidate(DATABASE_NAME, 16, true).use { db ->
            db.query("SELECT mediaId FROM catalog_items").use { assertTrue(it.moveToFirst()) }
            db.query("SELECT scope FROM catalog_checkpoints WHERE scope = 'icloud:account'").use { assertTrue(it.moveToFirst()) }
        }
    }

    @Test
    fun schemaSixteenAddsHiddenAndDetailsKeepingCacheAndRehydratingICloud() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 16).use { db ->
            db.execSQL("INSERT INTO catalog_items (mediaId,fileName,capturedAtEpochMillis,width,height,origin,sourceRevision," +
                "resourceFingerprint,accentStartArgb,accentEndArgb,lastSeenScanId) " +
                "VALUES ('kept','photo.heic',1,20,30,'ICLOUD','rev','fingerprint',0,0,'scan')")
            db.execSQL("INSERT INTO media_cache (mediaId,previewCachePath,resourceFingerprint) VALUES ('kept','/preview','fingerprint')")
            db.execSQL("INSERT INTO catalog_checkpoints VALUES ('icloud:account','token',10)")
            db.execSQL("INSERT INTO catalog_checkpoints VALUES ('device:images','scan',10)")
        }
        helper.runMigrationsAndValidate(DATABASE_NAME, 17, true, AlbaDatabase.MIGRATION_16_17).close()
        val migrated = AlbaDatabase.create(context)
        try {
            val row = requireNotNull(migrated.catalogDao().findById("kept"))
            assertEquals("/preview", row.previewCachePath)
            assertFalse(row.isHidden)
            assertEquals(me.lvca.alba.engine.model.MediaDetails(), row.mediaDetails)
            // The next refresh reads every iCloud photo again for the new fields; phone scans keep their checkpoint.
            assertEquals(null, migrated.catalogDao().checkpoint("icloud:account"))
            assertNotNull(migrated.catalogDao().checkpoint("device:images"))
            val details = me.lvca.alba.engine.model.MediaDetails(caption = "Harbour", latitude = 44.3, longitude = 9.2,
                timeZoneOffsetSeconds = 7200, burstId = "burst")
            migrated.catalogDao().upsertItems(listOf(row.copy(isHidden = true, details = details)))
            val stored = requireNotNull(migrated.catalogDao().findById("kept"))
            assertTrue(stored.isHidden)
            assertEquals(details, stored.details)
        } finally { migrated.close() }
    }

    @Test
    fun schemaEighteenKeepsEnrollmentsCoveringNewItemsOnly() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 18).use { db ->
            db.execSQL("INSERT INTO backup_enrollments (enrollmentId,accountId,authorizedAuthEpoch,revision,operationFence,scope," +
                "disclosureRevision,consentedAtEpochMillis,permissionFingerprint,enabled,updatedAtEpochMillis) " +
                "VALUES ('enrollment','account',1,1,1,'CAMERA_MEDIA','2026-10-26.1',5,'full:unredacted',1,5)")
        }
        helper.runMigrationsAndValidate(DATABASE_NAME, 19, true, AlbaDatabase.MIGRATION_18_19).close()
        val migrated = AlbaDatabase.create(context)
        try {
            val enrollment = requireNotNull(migrated.backupDao().findBackupEnrollment("account"))
            assertEquals(false, enrollment.includeExisting)
            assertEquals("CAMERA_MEDIA", enrollment.scope)
        } finally { migrated.close() }
    }

    @Test
    fun schemaTwentyTwoKeepsSharedAlbumsAndStoresWhenTheyWereShared() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 22).use { db ->
            db.execSQL("INSERT INTO collections (account, collectionId, name, isFolder, position, sharedGeneration, sharedRole, " +
                "sharedExpiresAt) VALUES ('account', 'shared:album', 'Trip', 0, 0, 'MODERN', 'OWNER', 99)")
        }
        // 22 to 23 is an auto migration; Room applies and validates it from the exported schemas.
        helper.runMigrationsAndValidate(DATABASE_NAME, 23, true).close()
        val migrated = AlbaDatabase.create(context)
        try {
            val dao = migrated.libraryDao()
            val album = requireNotNull(dao.collection("account", "shared:album"))
            assertEquals("Trip", album.name)
            assertEquals(99L, album.toModel().shared?.expiresAt)
            assertEquals(null, album.sharedCreatedAt)
            dao.putCollections(listOf(album.copy(sharedCreatedAt = 42)))
            assertEquals(42L, dao.collection("account", "shared:album")?.toModel()?.shared?.createdAt)
        } finally { migrated.close() }
    }

    @Test
    fun schemaTwentyOneMarksOnlyAReadOfAnEmptyLibraryAsItsFirstLoad() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 21).use { db ->
            // "stored" has a row an earlier read stored; "fresh" has only rows its own read wrote.
            db.execSQL("INSERT INTO catalog_items (mediaId,fileName,capturedAtEpochMillis,width,height,origin,sourceRevision," +
                "resourceFingerprint,accentStartArgb,accentEndArgb,lastSeenScanId) " +
                "VALUES ('icloud:stored:a','a.heic',1,20,30,'ICLOUD','rev','fp',0,0,'earlier-read')")
            db.execSQL("INSERT INTO catalog_items (mediaId,fileName,capturedAtEpochMillis,width,height,origin,sourceRevision," +
                "resourceFingerprint,accentStartArgb,accentEndArgb,lastSeenScanId) " +
                "VALUES ('icloud:fresh:b','b.heic',1,20,30,'ICLOUD','rev','fp',0,0,'fresh-read')")
            for ((account, scanId) in listOf("stored" to "stored-read", "fresh" to "fresh-read")) {
                db.execSQL("INSERT INTO catalog_scans (account,scanId,cursor,pagesComplete,catchUpToken,loadedCount,totalCount," +
                    "startedAtEpochMillis,updatedAtEpochMillis,restarted) VALUES ('$account','$scanId','100',0,'token',100,500,1,2,0)")
            }
        }
        helper.runMigrationsAndValidate(DATABASE_NAME, 22, true, AlbaDatabase.MIGRATION_21_22).close()
        val migrated = AlbaDatabase.create(context)
        try {
            val sync = migrated.catalogSyncDao()
            assertFalse(requireNotNull(sync.scan("stored")).initialLoad)
            assertTrue(requireNotNull(sync.scan("fresh")).initialLoad)
        } finally { migrated.close() }
    }

    @Test
    fun schemaSeventeenAddsTheResumableLibraryReadKeepingTheCatalogAndToken() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 17).use { db ->
            db.execSQL("INSERT INTO catalog_items (mediaId,fileName,capturedAtEpochMillis,width,height,origin,sourceRevision," +
                "resourceFingerprint,accentStartArgb,accentEndArgb,lastSeenScanId,masterRecordName,assetRecordName) " +
                "VALUES ('kept','photo.heic',1,20,30,'ICLOUD','rev','fingerprint',0,0,'scan','master','asset')")
            db.execSQL("INSERT INTO media_cache (mediaId,previewCachePath,resourceFingerprint) VALUES ('kept','/preview','fingerprint')")
            db.execSQL("INSERT INTO catalog_checkpoints VALUES ('icloud:account','token',10)")
        }
        helper.runMigrationsAndValidate(DATABASE_NAME, 18, true, AlbaDatabase.MIGRATION_17_18).close()
        val migrated = AlbaDatabase.create(context)
        try {
            val dao = migrated.catalogDao()
            // A library that finished its read on schema 17 keeps its token and refreshes incrementally.
            assertEquals("/preview", dao.findById("kept")?.previewCachePath)
            assertEquals("token", dao.checkpoint("icloud:account")?.changeToken)
            val sync = migrated.catalogSyncDao()
            assertEquals(null, sync.scan("account"))
            assertEquals(listOf("asset"), sync.assetRecordNames("master"))
            val scan = CatalogScanEntity("account", "scan", "100", pagesComplete = false, catchUpToken = "token",
                loadedCount = 100, totalCount = 5_000, startedAtEpochMillis = 1, updatedAtEpochMillis = 2)
            sync.upsertScan(scan)
            assertEquals(scan, sync.scan("account"))
        } finally { migrated.close() }
    }

    @Test
    fun schemaFourteenPreservesCollectionsAndCanStoreSelectedCover() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 14).use { db ->
            db.execSQL("INSERT INTO collections (account, collectionId, name, isFolder, position) VALUES ('demo-library', 'album', 'Keep me', 0, 3)")
            db.execSQL("INSERT INTO collection_members VALUES ('demo-library', 'album', 'photo')")
        }
        val migrated = AlbaDatabase.create(context)
        try {
            val album = requireNotNull(migrated.libraryDao().collection("demo-library", "album"))
            assertEquals("Keep me", album.name)
            assertEquals(null, album.coverMediaId)
            assertEquals("photo", migrated.libraryDao().observeMembers().first().single().mediaId)
            migrated.libraryDao().putCollections(listOf(album.copy(coverMediaId = "photo")))
            assertEquals("photo", migrated.libraryDao().collection("demo-library", "album")?.toModel()?.coverMediaId)
        } finally { migrated.close() }
    }

    @Test
    fun schemaThirteenMovesEveryCachePathAndRetainsCatalogThenRereadsICloud() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 13).use { db ->
            db.execSQL("INSERT INTO catalog_items (mediaId,fileName,capturedAtEpochMillis,width,height,origin,sourceRevision,previewCachePath,viewerCachePath,originalCachePath,motionCachePath,resourceFingerprint,accentStartArgb,accentEndArgb,lastSeenScanId) VALUES ('kept','photo.heic',1,20,30,'ICLOUD','rev','/preview','/viewer','/original','/motion','fingerprint',0,0,'scan')")
            db.execSQL("INSERT INTO catalog_checkpoints VALUES ('icloud:account','token',10)")
        }
        val migrated = AlbaDatabase.create(context)
        try {
            val row = requireNotNull(migrated.catalogDao().findById("kept"))
            assertEquals("/preview", row.previewCachePath)
            assertEquals("/viewer", row.viewerCachePath)
            assertEquals("/original", row.originalCachePath)
            assertEquals("/motion", row.motionCachePath)
            // Schema 17 drops the iCloud checkpoint so the next refresh re-reads titles, locations and bursts.
            assertEquals(null, migrated.catalogDao().checkpoint("icloud:account"))
            assertEquals(null, migrated.catalogDao().observeAll().first().single().previewCachePath)
            migrated.catalogDao().deleteByOrigin("ICLOUD")
            assertTrue(migrated.catalogDao().observeCache().first().isEmpty())
        } finally { migrated.close() }
    }

    @Test
    fun schemaTwelvePreservesPersonalAlbumsAndEncryptedPendingWrites() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 12).use { db ->
            db.execSQL("INSERT INTO collections VALUES ('account','album','Family',NULL,0,1)")
            db.execSQL("INSERT INTO upload_checkpoints VALUES ('pending','RECEIPT_SAVED',X'0102',10)")
        }
        val migrated = AlbaDatabase.create(context)
        try {
            val album = requireNotNull(migrated.libraryDao().collection("account", "album"))
            assertEquals("Family", album.name); assertEquals(null, album.sharedGeneration)
            assertEquals("RECEIPT_SAVED", migrated.libraryDao().checkpoint("pending")?.phase)
        } finally { migrated.close() }
    }

    @Test
    fun schemaElevenPreservesUploadJournalAndOfflineMediaWhileCorrectingCloudDurations() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 11).use { db ->
            db.execSQL("INSERT INTO catalog_items (mediaId,fileName,capturedAtEpochMillis,width,height,origin,sourceRevision,originalCachePath,durationMillis,accentStartArgb,accentEndArgb,lastSeenScanId) VALUES ('cloud','clip.mov',1,20,30,'ICLOUD','rev','/private/original',2000000,0,0,'scan')")
            db.execSQL("INSERT INTO catalog_items (mediaId,fileName,capturedAtEpochMillis,width,height,origin,sourceRevision,durationMillis,accentStartArgb,accentEndArgb,lastSeenScanId) VALUES ('phone','clip.mp4',1,20,30,'DEVICE','rev',2000,0,0,'scan')")
            db.execSQL("INSERT INTO catalog_checkpoints VALUES ('icloud:account','old-token',10)")
            db.execSQL("INSERT INTO catalog_checkpoints VALUES ('device:primary','device-token',10)")
            db.execSQL("INSERT INTO upload_checkpoints VALUES ('attempt','UPLOADED',X'0102',10)")
            db.execSQL("INSERT INTO upload_acceptances VALUES ('attempt','request','master','asset',0,10)")
            db.execSQL("""
                INSERT INTO staged_sources (stagedSourceId,accountId,authEpoch,operationFence,authorityType,authorityId,
                    contentUri,displayName,mimeType,lineageKey,sourceRevision,originalAcquisition,originalFormatRequested,
                    unredacted,jpegHeaderValidated,ownedFileToken,byteCount,sha256Hex,createdAtEpochMillis)
                VALUES ('stage','account',1,1,'MANUAL','ticket','content://picker/one','old.jpg','image/jpeg','lineage',
                    'rev','USER_SELECTION',1,1,1,'00000000-0000-0000-0000-000000000001.jpeg',8,'hash',10)
            """.trimIndent())
        }
        val migrated = AlbaDatabase.create(context)
        try {
            val cloud = requireNotNull(migrated.catalogDao().findById("cloud"))
            assertEquals("/private/original", cloud.originalCachePath)
            assertEquals(null, cloud.durationMillis)
            assertEquals(2000L, migrated.catalogDao().findById("phone")?.durationMillis)
            assertEquals(null, migrated.catalogDao().checkpoint("icloud:account"))
            assertNotNull(migrated.catalogDao().checkpoint("device:primary"))
            assertEquals("UPLOADED", migrated.libraryDao().checkpoint("attempt")?.phase)
            val acceptance = requireNotNull(migrated.transferDao().findAcceptance("attempt"))
            assertEquals("master", acceptance.masterRecordName)
            assertEquals(null, acceptance.uploadJobId)
            val stage = requireNotNull(migrated.transferDao().findStagedSource("stage"))
            assertTrue(stage.formatValidated)
            assertEquals("00000000-0000-0000-0000-000000000001.jpeg", stage.ownedFileToken)
            assertEquals(null, stage.lastModifiedAtEpochMillis)
        } finally { migrated.close() }
    }

    @Test
    fun schemaTenAddsLocalGalleryFieldsWithoutLosingOfflineCopiesOrUploads() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 10).use { db ->
            db.execSQL("INSERT INTO catalog_items (mediaId,fileName,capturedAtEpochMillis,width,height,origin,sourceRevision,originalCachePath,accentStartArgb,accentEndArgb,lastSeenScanId) VALUES ('kept','original.jpg',1,20,30,'ICLOUD','rev','/private/original',0,0,'scan')")
            db.execSQL("INSERT INTO upload_checkpoints VALUES ('pending','UPLOADED',X'0102',10)")
        }
        val migrated = AlbaDatabase.create(context)
        try {
            val row = migrated.catalogDao().findById("kept")!!
            assertEquals("/private/original", row.originalCachePath)
            assertFalse(row.localFavorite); assertFalse(row.isTrashed); assertEquals(null, row.viewerCachePath)
            assertEquals("UPLOADED", migrated.libraryDao().checkpoint("pending")!!.phase)
        } finally { migrated.close() }
    }

    @Test
    fun schemaNineRetainsCacheAndUploadCheckpointAndRehydratesAddedDate() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 9).use { db ->
            db.execSQL("INSERT INTO catalog_items (mediaId, fileName, capturedAtEpochMillis, width, height, origin, sourceRevision, originalCachePath, motionCachePath, accentStartArgb, accentEndArgb, lastSeenScanId) VALUES ('old-live', 'photo.heic', 1, 10, 10, 'ICLOUD', 'rev', '/private/original', '/private/motion', 0, 0, 'scan')")
            db.execSQL("INSERT INTO catalog_checkpoints VALUES ('icloud:account', 'old-token', 10)")
            db.execSQL("INSERT INTO upload_checkpoints VALUES ('attempt', 'UPLOADED', X'0102', 10)")
        }
        val migrated = AlbaDatabase.create(context)
        try {
            val row = migrated.catalogDao().findById("old-live")!!
            assertEquals("/private/original", row.originalCachePath)
            assertEquals("/private/motion", row.motionCachePath)
            assertEquals(null, row.addedAtEpochMillis)
            assertEquals("UPLOADED", migrated.libraryDao().checkpoint("attempt")?.phase)
            migrated.openHelper.readableDatabase.query("SELECT * FROM catalog_checkpoints WHERE scope LIKE 'icloud:%'").use { assertEquals(0, it.count) }
        } finally { migrated.close() }
    }

    @Test
    fun schemaEightPreservesOfflineFilesAndUploadJournalButRebuildsResourceMetadata() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 8).use { db ->
            db.execSQL("INSERT INTO catalog_items (mediaId, fileName, capturedAtEpochMillis, width, height, origin, sourceRevision, originalCachePath, accentStartArgb, accentEndArgb, lastSeenScanId) VALUES ('old-live', 'photo.heic', 1, 10, 10, 'ICLOUD', 'rev', '/private/original', 0, 0, 'scan')")
            db.execSQL("INSERT INTO catalog_checkpoints VALUES ('icloud:account', 'old-token', 10)")
            db.execSQL("INSERT INTO upload_checkpoints VALUES ('attempt', 'ALLOCATED', X'0102', 10)")
        }
        val migrated = AlbaDatabase.create(context)
        try {
            val item = migrated.catalogDao().findById("old-live")!!
            assertEquals("/private/original", item.originalCachePath)
            assertEquals(null, item.motionCachePath)
            assertEquals("video/quicktime", item.motionMimeType)
            assertEquals(null, migrated.catalogDao().checkpoint("icloud:account"))
            assertEquals("ALLOCATED", migrated.libraryDao().checkpoint("attempt")!!.phase)
        } finally { migrated.close() }
    }

    @Test
    fun schemaSixPreservesCatalogAndAddsRecoverableFeatureTables() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 6).use { db ->
            db.execSQL("INSERT INTO catalog_items VALUES ('existing', 'kept.jpg', 10, 20, 30, 'ICLOUD', 'rev', NULL, '/preview', '/original', 1, 2, 'scan')")
        }
        val migrated = AlbaDatabase.create(context)
        try {
            val row = migrated.catalogDao().findById("existing")!!
            assertEquals("/original", row.originalCachePath)
            assertEquals("PHOTO", row.kind)
            assertTrue(migrated.libraryDao().pendingBatches().isEmpty())
            assertEquals(null, migrated.libraryDao().checkpoint("old-attempt"))
        } finally { migrated.close() }
    }

    @Test
    fun schemaTwoLegacyStageSurvivesAdditiveMigration() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 2).use { db ->
            db.execSQL(
                """
                INSERT INTO upload_transfers (
                    transferId, mediaId, fileName, accountLabel, sourceRevision,
                    localUri, stagedPath, byteCount, sha256Hex, state,
                    createdAtEpochMillis, updatedAtEpochMillis, message
                ) VALUES (
                    'legacy-transfer', 'device:1', 'legacy.jpg', 'old-label', 'rev',
                    'content://media/1', '/private/legacy.bin', 3, 'abc', 'READY_TO_UPLOAD',
                    10, 10, 'legacy staging'
                )
                """.trimIndent(),
            )
        }

        val migrated = AlbaDatabase.create(context)
        try {
            migrated.openHelper.readableDatabase
                .query("SELECT transferId FROM upload_transfers WHERE mediaId = 'device:1' AND accountLabel = 'old-label'")
                .use { assertEquals(1, it.count) }
            assertEquals(0, migrated.transferDao().observeTransfers().first().size)
            assertEquals(null, migrated.accountDao().findActiveAccount())
        } finally {
            migrated.close()
        }
    }

    @Test
    fun schemaOneCatalogMigratesThroughLegacyBridgeToCurrent() = runBlocking {
        helper.createDatabase(DATABASE_NAME, 1).use { db ->
            db.execSQL(
                """
                INSERT INTO catalog_items (
                    mediaId, fileName, capturedAtEpochMillis, width, height, origin,
                    sourceRevision, localUri, previewCachePath, originalCachePath,
                    accentStartArgb, accentEndArgb, lastSeenScanId
                ) VALUES (
                    'fixture:1', 'fixture.jpg', 1, 10, 10, 'ICLOUD',
                    'one', NULL, NULL, NULL, 1, 2, 'scan'
                )
                """.trimIndent(),
            )
        }

        val migrated = AlbaDatabase.create(context)
        try {
            assertEquals("fixture.jpg", migrated.catalogDao().findById("fixture:1")?.fileName)
            assertEquals(null, migrated.accountDao().findActiveAccount())
        } finally {
            migrated.close()
        }
    }

    @Test
    fun schemaFiveAddsCleanupStateAndUsesScalingIndexes() {
        helper.createDatabase(DATABASE_NAME, 5).close()

        val migrated = AlbaDatabase.create(context)
        try {
            val db = migrated.openHelper.writableDatabase
            val stageColumns = db.query("PRAGMA table_info(`staged_sources`)").use { cursor ->
                buildSet {
                    while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
                }
            }
            assertTrue("releasedAtEpochMillis" in stageColumns)

            val catalogPlan = queryPlan(
                db,
                "SELECT * FROM catalog_items " +
                    "ORDER BY capturedAtEpochMillis DESC, mediaId DESC",
            )
            assertTrue(catalogPlan.any { it.contains("index_catalog_items_capturedAtEpochMillis_mediaId") })
            assertFalse(catalogPlan.any { it.contains("TEMP B-TREE") })

            val localCandidatePlan = queryPlan(
                db,
                """
                SELECT l.* FROM local_assets l
                LEFT JOIN transfers t ON t.mediaId = l.localAssetId AND t.accountId = 'account'
                  AND t.state NOT IN ('NEEDS_ATTENTION', 'UNSUPPORTED', 'ABANDONED')
                WHERE t.transferId IS NULL AND l.mimeType IN ('image/jpeg', 'image/jpg')
                  AND l.volumeName = 'external' AND l.volumeVersion = 'version'
                  AND l.permissionFingerprint = 'full:unredacted'
                ORDER BY l.generationModified, l.mediaStoreId
                LIMIT 1
                """.trimIndent(),
            )
            assertTrue(
                localCandidatePlan.any {
                    it.contains("index_local_assets_volumeName_volumeVersion_permissionFingerprint")
                },
            )
            assertFalse(localCandidatePlan.any { it.contains("TEMP B-TREE") })

            val proofPlan = queryPlan(
                db,
                """
                SELECT * FROM verification_proofs
                WHERE mediaId = 'device:1' AND accountId = 'account'
                  AND invalidatedAtEpochMillis IS NULL
                ORDER BY verifiedAtEpochMillis DESC LIMIT 1
                """.trimIndent(),
            )
            assertTrue(
                proofPlan.any {
                    it.contains("index_verification_proofs_mediaId_accountId_invalidatedAtEpochMillis")
                },
            )
            assertFalse(proofPlan.any { it.contains("TEMP B-TREE") })
        } finally {
            migrated.close()
        }
    }

    private fun queryPlan(db: androidx.sqlite.db.SupportSQLiteDatabase, sql: String): List<String> =
        db.query("EXPLAIN QUERY PLAN $sql").use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.getString(3))
            }
        }

    private companion object {
        const val DATABASE_NAME = "mela-catalog.db"
    }
}
