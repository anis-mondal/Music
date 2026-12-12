package com.unshoo.pixelmusic.presentation.viewmodel

import com.unshoo.pixelmusic.data.model.Song

internal fun isPendingPlaybackMismatch(preparingId: String?, reportedId: String?): Boolean =
    preparingId != null && reportedId?.removePrefix("song:") != preparingId.removePrefix("song:")

// The library row can arrive before its metadata. Keep the search result visible
// while accepting playback information (duration, favorite status, etc.) from it.
internal fun Song.withDisplayedMetadata(displayed: Song?): Song {
    if (displayed == null || !matchesPlaybackTrack(displayed)) return this
    val merged = withMissingTrackMetadata(displayed)
    val displayedArt = displayed.albumArtUriString?.takeIf { it.isNotBlank() } ?: return merged
    return if (merged.albumArtUriString == displayedArt) merged else merged.copy(albumArtUriString = displayedArt)
}

internal fun Song.matchesPlaybackTrack(other: Song): Boolean {
    if (id.removePrefix("song:") == other.id.removePrefix("song:")) return true
    val ytId = playbackYoutubeId() ?: return false
    return ytId == other.playbackYoutubeId()
}

private fun Song.playbackYoutubeId(): String? =
    youtubeId?.takeIf { it.isNotBlank() }
        ?: id.removePrefix("song:").takeIf { it.startsWith("youtube_") }?.removePrefix("youtube_")
        ?: contentUriString.takeIf { it.startsWith("youtube://") }
            ?.removePrefix("youtube://")
            ?.substringBefore('?')
            ?.takeIf { it.isNotBlank() && !it.startsWith("-15") }

internal fun Song.withMissingTrackMetadata(fallback: Song?): Song {
    if (fallback == null) return this
    val keepArtist = artist.isBlank() || artist.equals("Unknown Artist", ignoreCase = true)
    val keepTitle = title.isBlank() || title.equals("Unknown Title", ignoreCase = true) ||
        title.equals("Unknown Track", ignoreCase = true)
    return copy(
        title = if (keepTitle) fallback.title else title,
        artist = if (keepArtist) fallback.artist else artist,
        artists = if (keepArtist || (artists.isEmpty() && artist == fallback.artist)) fallback.artists else artists,
        album = album.takeUnless { it.isBlank() || it.equals("Unknown Album", ignoreCase = true) } ?: fallback.album,
        albumArtUriString = albumArtUriString?.takeIf { it.isNotBlank() } ?: fallback.albumArtUriString,
        duration = duration.takeIf { it > 0 } ?: fallback.duration,
        youtubeId = youtubeId?.takeIf { it.isNotBlank() } ?: fallback.youtubeId
    )
}
