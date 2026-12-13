package com.wavelink.relay.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "relay_entries")
data class RelayEntryEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "target_short_id") val targetShortId: Int,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long,
    @ColumnInfo(name = "last_accessed_ms") val lastAccessedMs: Long,
    @ColumnInfo(name = "size_bytes") val sizeBytes: Long,
    @ColumnInfo(name = "payload_file") val payloadFile: String
)

@Entity(tableName = "peer_directory")
data class PeerDirectoryEntity(
    @PrimaryKey val short_id: Int,
    @ColumnInfo(name = "device_address") val deviceAddress: String,
    @ColumnInfo(name = "capabilities") val capabilities: Int,
    @ColumnInfo(name = "battery_percent") val batteryPercent: Int,
    @ColumnInfo(name = "last_seen_epoch_ms") val lastSeenEpochMs: Long,
    @ColumnInfo(name = "role") val role: String
)

@Entity(tableName = "transfer_history")
data class TransferHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    @ColumnInfo(name = "peer_short_id") val peerShortId: Int,
    @ColumnInfo(name = "file_name") val fileName: String,
    @ColumnInfo(name = "file_size") val fileSize: Long,
    @ColumnInfo(name = "direction") val direction: String, // "SEND" or "RECEIVE"
    @ColumnInfo(name = "status") val status: String, // "COMPLETED", "FAILED", "IN_PROGRESS"
    @ColumnInfo(name = "timestamp_ms") val timestampMs: Long
)
