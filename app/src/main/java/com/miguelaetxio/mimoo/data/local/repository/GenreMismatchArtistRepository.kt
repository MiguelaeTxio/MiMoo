package com.miguelaetxio.mimoo.data.local.repository

import com.miguelaetxio.mimoo.data.local.dao.GenreMismatchArtistDao
import com.miguelaetxio.mimoo.data.local.entity.GenreMismatchArtist
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S039 (H15) -- botón «No es de este género»: el artista deja de salir
 * en ese género de miMooutCast, y solo en ese.
 * ---
 * S039 (H15) -- "not this genre" button: the artist stops appearing in
 * that miMooutCast genre only.
 */
@Singleton
class GenreMismatchArtistRepository @Inject constructor(
    private val dao: GenreMismatchArtistDao,
) {
    suspend fun add(artist: String, genre: String) {
        dao.insert(
            GenreMismatchArtist(
                artist = artist,
                genre = normalizeGenre(genre),
                markedAt = System.currentTimeMillis(),
            )
        )
    }

    /** Artistas vetados para [genre], en minúsculas. */
    suspend fun artistsLowerForGenre(genre: String): Set<String> =
        dao.artistsForGenre(normalizeGenre(genre)).map { it.lowercase() }.toSet()

    companion object {
        fun normalizeGenre(genre: String): String = genre.trim().lowercase()
    }
}
