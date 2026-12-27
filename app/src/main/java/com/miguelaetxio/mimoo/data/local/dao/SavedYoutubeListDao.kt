package com.miguelaetxio.mimoo.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.miguelaetxio.mimoo.data.local.entity.SavedYoutubeList
import kotlinx.coroutines.flow.Flow

@Dao
interface SavedYoutubeListDao {
    @Query("SELECT * FROM saved_youtube_lists ORDER BY savedAt DESC")
    fun getAll(): Flow<List<SavedYoutubeList>>

    @Query("SELECT * FROM saved_youtube_lists ORDER BY savedAt DESC")
    suspend fun getAllOnce(): List<SavedYoutubeList>

    @Query("SELECT url FROM saved_youtube_lists")
    fun getAllUrls(): Flow<List<String>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(list: SavedYoutubeList)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(lists: List<SavedYoutubeList>)

    @Query("DELETE FROM saved_youtube_lists WHERE url = :url")
    suspend fun delete(url: String)

    @Query("DELETE FROM saved_youtube_lists")
    suspend fun deleteAll()
}
