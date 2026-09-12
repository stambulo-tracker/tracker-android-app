package com.stambulo.tracker.data.local

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query

@Dao
interface PendingLocationDao {

    @Insert
    suspend fun insert(location: PendingLocationEntity)

    @Query("SELECT * FROM pending_locations ORDER BY timestamp ASC")
    suspend fun getAll(): List<PendingLocationEntity>

    @Delete
    suspend fun delete(location: PendingLocationEntity)
}
