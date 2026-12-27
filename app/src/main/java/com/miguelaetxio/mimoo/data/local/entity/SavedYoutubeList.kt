package com.miguelaetxio.mimoo.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * S039 -- a YouTube playlist or mix saved without downloading it, like
 * YouTube's own "Save playlist": reopening it resolves the link again,
 * so a mix comes back with its current tracks.
 * ---
 * S039 -- lista o mix de YouTube guardado sin descargarlo, como el
 * «Guardar lista» de YouTube: al abrirla se vuelve a resolver el
 * enlace, así que un mix vuelve con sus temas de ahora.
 */
@Entity(tableName = "saved_youtube_lists")
data class SavedYoutubeList(
    @PrimaryKey val url: String,
    val title: String,
    val thumbnailUrl: String?,
    val trackCount: Int,
    val savedAt: Long = System.currentTimeMillis(),
)
