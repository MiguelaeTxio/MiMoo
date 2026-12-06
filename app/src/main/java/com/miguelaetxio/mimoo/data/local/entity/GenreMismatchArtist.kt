package com.miguelaetxio.mimoo.data.local.entity

import androidx.room.Entity

/**
 * S039 (H15) -- artista que, según Miguel Ángel, NO es del género de
 * miMooutCast en el que sonó (botón «No es de este género» del
 * reproductor). A diferencia de DislikedArtist (H16, exclusión
 * global), solo lo saca de ESE género: sigue sonando en los demás y
 * en el resto de la app. `genre` es el género elegido en miMooutCast,
 * en minúsculas.
 * ---
 * S039 (H15) -- artist the user marked as NOT belonging to the
 * miMooutCast genre it played in. Unlike DislikedArtist (global), it
 * only removes the artist from THAT genre. `genre` is lowercase.
 */
@Entity(
    tableName = "genre_mismatch_artists",
    primaryKeys = ["artist", "genre"],
)
data class GenreMismatchArtist(
    val artist: String,
    val genre: String,
    val markedAt: Long,
)
