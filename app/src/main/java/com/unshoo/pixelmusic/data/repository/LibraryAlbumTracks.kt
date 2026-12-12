package com.unshoo.pixelmusic.data.repository

import com.unshoo.pixelmusic.data.model.Song
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

internal fun MusicRepository.observeLibraryAlbumTracks(albumId: Long, variantIds: List<Long>): Flow<List<Song>> =
    if (variantIds.isEmpty()) {
        getSongsForAlbum(albumId)
    } else {
        combine((listOf(albumId) + variantIds).distinct().map(::getSongsForAlbum)) { variants ->
            variants.flatMap { it }
        }
    }
