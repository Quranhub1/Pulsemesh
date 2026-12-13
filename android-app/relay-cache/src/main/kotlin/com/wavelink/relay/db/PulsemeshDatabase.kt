package com.wavelink.relay.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [RelayEntryEntity::class, PeerDirectoryEntity::class, TransferHistoryEntity::class],
    version = 1,
    exportSchema = true
)
abstract class PulsemeshDatabase : RoomDatabase() {
    abstract fun relayEntryDao(): RelayEntryDao
    abstract fun peerDirectoryDao(): PeerDirectoryDao
    abstract fun transferHistoryDao(): TransferHistoryDao

    companion object {
        @Volatile private var INSTANCE: PulsemeshDatabase? = null

        fun getDatabase(context: Context): PulsemeshDatabase {
            return INSTANCE ?: synchronized(this) {
                Room.databaseBuilder(
                    context.applicationContext,
                    PulsemeshDatabase::class.java,
                    "pulsemesh_database"
                )
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
