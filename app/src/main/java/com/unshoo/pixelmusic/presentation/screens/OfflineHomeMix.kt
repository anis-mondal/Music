package com.unshoo.pixelmusic.presentation.screens

import com.unshoo.pixelmusic.data.model.Song
import com.unshoo.pixelmusic.data.model.getDeduplicationKey
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

internal suspend fun selectOfflineHomeMix(
    candidates: Sequence<Song>,
    hasOfflineAudio: suspend (Song) -> Boolean
): List<Song> {
    val tracks = mutableListOf<Song>()
    val artwork = mutableSetOf<String>()
    val covers = mutableListOf<Song>()
    val seen = mutableSetOf<String>()
    for (song in candidates) {
        coroutineContext.ensureActive()
        val art = song.albumArtUriString
        val newCover = covers.size < 6 && !art.isNullOrBlank() && art !in artwork
        if (tracks.size == 30 && !newCover) continue
        val key = song.getDeduplicationKey()
        if (song.isDisliked || key in seen || !hasOfflineAudio(song)) continue
        seen += key
        if (tracks.size < 30) tracks += song
        if (newCover && art != null) {
            artwork += art
            covers += song
        }
        if (tracks.size == 30 && covers.size == 6) break
    }
    val coverIds = covers.mapTo(hashSetOf(), Song::id)
    return covers + tracks.filterNot { it.id in coverIds }.take(30 - covers.size)
}
