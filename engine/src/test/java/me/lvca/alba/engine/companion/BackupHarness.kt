package me.lvca.alba.engine.companion

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import me.lvca.alba.engine.cache.UploadStagingStore
import me.lvca.alba.engine.convert.MediaConverter
import me.lvca.alba.engine.database.AlbaDatabase
import me.lvca.alba.engine.database.CatalogItemEntity
import me.lvca.alba.engine.model.AutomaticBackupPolicy
import me.lvca.alba.engine.model.BackupDiagnostics
import me.lvca.alba.engine.model.BackupScope
import me.lvca.alba.engine.model.CloudLibraryIndex
import me.lvca.alba.engine.model.LARGE_ITEM_BYTES
import me.lvca.alba.engine.model.ProtocolStatusGate
import me.lvca.alba.engine.model.WakeupScheduler
import me.lvca.alba.engine.source.DeviceMediaRecord
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith

/**
 * What every backup test shares: an in-memory journal, an empty staging folder, a [phone] and an [icloud] the test
 * drives, and a [clock] it moves by hand. [companion] builds the photo companion over them, with only what a test
 * changes named.
 */
@RunWith(AndroidJUnit4::class)
abstract class BackupHarness {
    internal lateinit var context: Context
    internal lateinit var database: AlbaDatabase
    internal lateinit var staging: UploadStagingStore
    internal val phone by lazy { TestPhone(context) }
    internal val icloud = TestICloud()
    internal var clock = NOW

    /** Automatic backup's network, settings and charger; by default it may always run. */
    internal var policy: AutomaticBackupPolicy = AutomaticBackupPolicy { true }

    @Before
    fun openJournal() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, AlbaDatabase::class.java).allowMainThreadQueries().build()
        staging = UploadStagingStore(context).also { it.sweepOrphans(emptySet(), minimumAgeMillis = 0) }
    }

    @After
    fun closeJournal() {
        database.close()
        staging.sweepOrphans(emptySet(), minimumAgeMillis = 0)
    }

    /** The companion a test runs, and the one [enrolled] enrolls; a test overrides it to change every companion it makes. */
    internal open fun companion(): DefaultPhotoCompanion = companion(scheduler = NoWakeups)

    internal fun companion(
        scheduler: WakeupScheduler = NoWakeups,
        policy: AutomaticBackupPolicy = this.policy,
        elapsedRealtime: () -> Long = { clock },
        cloudLibrary: CloudLibraryIndex = CloudLibraryIndex.NONE,
        protocolStatus: ProtocolStatusGate = ProtocolStatusGate.Open,
        largeItemBytes: Long = LARGE_ITEM_BYTES,
        diagnostics: BackupDiagnostics = BackupDiagnostics.None,
        converter: MediaConverter = MediaConverter.None,
    ) = DefaultPhotoCompanion(
        database = database, originals = phone, staging = staging, protocol = icloud, scheduler = scheduler,
        now = { clock }, automaticBackupPolicy = policy, elapsedRealtime = elapsedRealtime, cloudLibrary = cloudLibrary,
        protocolStatus = protocolStatus, largeItemBytes = largeItemBytes, diagnostics = diagnostics, converter = converter,
    )

    /** [photos] with automatic backup turned on for [scope], as the user would through the setup flow. */
    internal suspend fun enrolled(
        photos: DefaultPhotoCompanion = companion(),
        scope: BackupScope = BackupScope.CAMERA_MEDIA,
        includeExisting: Boolean = false,
    ): DefaultPhotoCompanion {
        val draft = photos.beginBackupEnrollment(scope)
        photos.acceptBackupDisclosure(draft.id)
        photos.finishBackupEnrollment(draft.id, includeExisting)
        return photos
    }

    /** The state of the only transfer in the journal. */
    internal suspend fun state() = database.transferDao().observeTransfers().first().single().state

    internal fun proofMethods(): List<String> = strings("SELECT method FROM verification_proofs")

    internal fun strings(sql: String): List<String> = database.query(sql, null).use { cursor ->
        buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
    }

    internal fun count(sql: String): Int = database.query(sql, null).use { it.moveToFirst(); it.getInt(0) }

    /** The gallery's row for a phone item, as the phone scan writes it. */
    internal fun deviceRow(record: DeviceMediaRecord, byteCount: Long? = null) = CatalogItemEntity(
        mediaId = record.id, fileName = record.fileName, capturedAtEpochMillis = record.capturedAtEpochMillis,
        width = 10, height = 10, origin = "DEVICE", sourceRevision = record.sourceRevision, localUri = record.contentUri,
        previewCachePath = null, originalCachePath = null, accentStartArgb = 0, accentEndArgb = 0, lastSeenScanId = "scan",
        byteCount = byteCount,
    )

    internal companion object {
        const val NOW = 1_000_000L
        const val HOUR = 60 * 60 * 1_000L
        const val DAY = 24 * HOUR
    }
}
