package me.lvca.alba.engine.database

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert

@Entity(tableName = "upload_checkpoints")
data class UploadCheckpointEntity(
    @PrimaryKey val attemptId: String,
    val phase: String,
    val sealedPayload: ByteArray,
    val updatedAt: Long,
)

/** Durable, encrypted upload checkpoints, kept separate from the library's larger DAO surface. */
@Dao
interface UploadCheckpointDao {
    @Query("SELECT * FROM upload_checkpoints WHERE attemptId = :id")
    suspend fun checkpoint(id: String): UploadCheckpointEntity?

    @Upsert
    suspend fun putCheckpoint(value: UploadCheckpointEntity)
}
