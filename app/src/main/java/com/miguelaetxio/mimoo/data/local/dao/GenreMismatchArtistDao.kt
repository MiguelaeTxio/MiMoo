package com.miguelaetxio.mimoo.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.miguelaetxio.mimoo.data.local.entity.GenreMismatchArtist

/** S039 (H15) -- veto de artista por género, ver GenreMismatchArtist. */
@Dao
interface GenreMismatchArtistDao {
    @Query("SELECT * FROM genre_mismatch_artists")
    suspend fun getAllOnce(): List<GenreMismatchArtist>

    @Query("SELECT artist FROM genre_mismatch_artists WHERE genre = :genre")
    suspend fun artistsForGenre(genre: String): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(row: GenreMismatchArtist)

    /** Borra TODAS las filas -- usado por la importación destructiva de backup. */
    @Query("DELETE FROM genre_mismatch_artists")
    suspend fun deleteAll()
}
