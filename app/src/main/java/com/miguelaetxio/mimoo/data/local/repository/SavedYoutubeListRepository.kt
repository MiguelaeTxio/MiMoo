package com.miguelaetxio.mimoo.data.local.repository

import com.miguelaetxio.mimoo.data.local.dao.SavedYoutubeListDao
import com.miguelaetxio.mimoo.data.local.entity.SavedYoutubeList
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S039 -- listas y mixes de YouTube guardados en streaming, sin
 * descargar.
 * ---
 * S039 -- YouTube playlists and mixes saved for streaming, not
 * downloaded.
 */
@Singleton
class SavedYoutubeListRepository @Inject constructor(
    private val dao: SavedYoutubeListDao,
) {
    fun getAll(): Flow<List<SavedYoutubeList>> = dao.getAll()

    fun getAllUrls(): Flow<List<String>> = dao.getAllUrls()

    suspend fun save(url: String, title: String, thumbnailUrl: String?, trackCount: Int) {
        dao.insert(
            SavedYoutubeList(
                url = url,
                title = title,
                thumbnailUrl = thumbnailUrl,
                trackCount = trackCount,
            )
        )
    }

    suspend fun remove(url: String) = dao.delete(url)
}
