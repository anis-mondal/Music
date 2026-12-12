package com.unshoo.pixelmusic.data.model

import com.unshoo.pixelmusic.utils.normalizeMetadataTextOrEmpty
import kotlin.math.abs

internal enum class AlbumSongSource {
    ALL, LOCAL, TELEGRAM, YOUTUBE;

    fun includes(song: Song): Boolean = when (this) {
        ALL -> true
        LOCAL -> song.isLocal
        TELEGRAM -> song.isTelegram
        YOUTUBE -> song.isYouTube
    }
}

private val whitespace = Regex("\\s+")
private val unknownTitles = setOf("", "unknown album", "<unknown>")
private val unknownArtists = setOf("", "unknown artist", "<unknown>")

private fun String?.albumMatchText(): String = normalizeMetadataTextOrEmpty()
    .replace(whitespace, " ")
    .lowercase()

internal fun Album.libraryAlbumKey(): Pair<String, String>? {
    val titleKey = title.albumMatchText()
    val artistKey = albumArtist.albumMatchText().takeUnless { it in unknownArtists } ?: artist.albumMatchText()
    if (titleKey in unknownTitles || artistKey in unknownArtists) return null
    return titleKey to artistKey
}

internal fun List<Album>.combineLibraryAlbums(): List<Album> =
    groupBy { it.libraryAlbumKey() ?: it.id }.values.map { variants ->
        if (variants.size == 1) {
            variants.single()
        } else {
            val representative = variants.maxWith(compareBy<Album> { it.songCount }.thenByDescending { it.id })
            representative.copy(
                albumArtUriString = representative.albumArtUriString
                    ?: variants.firstNotNullOfOrNull { it.albumArtUriString },
                dateAdded = variants.maxOf { it.dateAdded },
                libraryVariantIds = variants.map { it.id }.sorted()
            )
        }
    }

private fun Song.albumSource(): AlbumSongSource? = when {
    isLocal -> AlbumSongSource.LOCAL
    isTelegram -> AlbumSongSource.TELEGRAM
    isYouTube -> AlbumSongSource.YOUTUBE
    else -> null
}

internal fun combineAlbumTracks(songs: List<Song>): List<Song> {
    val kept = mutableListOf<Song>()
    val matches = mutableMapOf<Pair<String, String>, MutableList<Song>>()
    for (song in songs.distinctBy(Song::id).sortedBy { it.albumSource()?.ordinal ?: Int.MAX_VALUE }) {
        val source = song.albumSource()
        val key = song.title.albumMatchText() to song.primaryArtist.name.albumMatchText()
        if (source != null && key.first.isNotEmpty() && key.second.isNotEmpty()) {
            val copies = matches.getOrPut(key) { mutableListOf() }
            if (copies.any { copy ->
                    copy.albumSource() != source &&
                        (copy.duration <= 0 || song.duration <= 0 || abs(copy.duration - song.duration) <= 4_000)
                }
            ) continue
            copies += song
        }
        kept += song
    }
    return kept.sortedWith(
        compareBy<Song> { it.discNumber ?: 1 }
            .thenBy { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE }
            .thenBy { it.title.lowercase() }
    )
}
