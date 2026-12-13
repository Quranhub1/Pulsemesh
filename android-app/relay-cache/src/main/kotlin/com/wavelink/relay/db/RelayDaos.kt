package com.wavelink.relay.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface RelayEntryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: RelayEntryEntity)

    @Query("DELETE FROM relay_entries WHERE id = :id")
    suspend fun delete(id: String)

    @Query("SELECT * FROM relay_entries WHERE target_short_id = :targetId OR target_short_id = 0 ORDER BY last_accessed_ms ASC")
    suspend fun getForTarget(targetId: Int): List<RelayEntryEntity>

    @Query("SELECT * FROM relay_entries ORDER BY last_accessed_ms ASC")
    suspend fun getAllOrderedByAccess(): List<RelayEntryEntity>

    @Query("DELETE FROM relay_entries")
    suspend fun clearAll()
}

@Dao
interface PeerDirectoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(peer: PeerDirectoryEntity)

    @Query("SELECT * FROM peer_directory ORDER BY last_seen_epoch_ms DESC")
    suspend fun getAll(): List<PeerDirectoryEntity>

    @Query("SELECT * FROM peer_directory WHERE short_id = :shortId")
    suspend fun getById(shortId: Int): PeerDirectoryEntity?

    @Query("DELETE FROM peer_directory")
    suspend fun clearAll()

    @Query("SELECT * FROM peer_directory ORDER BY last_seen_epoch_ms DESC")
    fun getAllFlow(): Flow<List<PeerDirectoryEntity>>
}

@Dao
interface TransferHistoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(record: TransferHistoryEntity)

    @Query("SELECT * FROM transfer_history ORDER BY timestamp_ms DESC LIMIT 50")
    suspend fun getRecent(): List<TransferHistoryEntity>

    @Query("SELECT * FROM transfer_history ORDER BY timestamp_ms DESC")
    fun getRecentFlow(): Flow<List<TransferHistoryEntity>>
}
