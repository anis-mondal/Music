package com.unshoo.pixelmusic.presentation.viewmodel

import com.unshoo.pixelmusic.data.model.SearchResultItem
import com.unshoo.pixelmusic.data.model.Song
import com.unshoo.pixelmusic.data.model.getDeduplicationKey
import com.unshoo.pixelmusic.data.model.libraryAlbumKey
import com.unshoo.pixelmusic.utils.normalizeMetadataTextOrEmpty
import kotlin.math.abs

private val SEARCH_WHITESPACE = Regex("\\s+")
private val TOPIC_SUFFIX = Regex("\\s*-\\s*topic$", RegexOption.IGNORE_CASE)
private val UNKNOWN_SONG_TITLES = setOf("", "unknown", "unknown title", "unknown song", "unknown track", "<unknown>")
private val UNKNOWN_ARTIST_NAMES = setOf("", "unknown", "unknown artist", "<unknown>")
private const val SONG_DURATION_TOLERANCE_MS = 5_000L

private fun String?.normalizeSearchText(): String = normalizeMetadataTextOrEmpty()
    .replace(SEARCH_WHITESPACE, " ")
    .trim()
    .lowercase()

private fun String?.normalizeSearchArtist(): String = normalizeMetadataTextOrEmpty()
    .replace(TOPIC_SUFFIX, "")
    .replace(SEARCH_WHITESPACE, " ")
    .trim()
    .lowercase()

private fun Song.searchMetadataSignature(): Pair<String, String>? {
    val titleKey = title.normalizeSearchText()
    val artistKey = primaryArtist.name.normalizeSearchArtist()
        .takeUnless { it in UNKNOWN_ARTIST_NAMES }
        ?: artist.normalizeSearchArtist()
    if (titleKey in UNKNOWN_SONG_TITLES || artistKey in UNKNOWN_ARTIST_NAMES) return null
    return titleKey to artistKey
}

private fun Song.sameTrackDuration(other: Song): Boolean =
    duration <= 0L || other.duration <= 0L || abs(duration - other.duration) <= SONG_DURATION_TOLERANCE_MS

/**
 * Removes exact ID duplicates as well as identical tracks, albums, artists, and playlists
 * returned under different source/variant IDs while keeping genuinely distinct versions
 * (remixes, live/acoustic variants, different durations, or unattributed items).
 */
internal fun List<SearchResultItem>.deduplicateSearchResults(): List<SearchResultItem> {
    if (size <= 1) return this

    val kept = ArrayList<SearchResultItem>(size)
    val seenSongIds = HashSet<String>()
    val seenSongDedupeKeys = HashSet<String>()
    val seenSongsBySignature = HashMap<Pair<String, String>, MutableList<Song>>()
    val seenAlbumIds = HashSet<Long>()
    val seenAlbumKeys = HashSet<Pair<String, String>>()
    val seenArtistChannelIds = HashSet<String>()
    val seenArtistIds = HashSet<Long>()
    val seenArtistNames = HashSet<String>()
    val seenPlaylistIds = HashSet<String>()

    for (item in this) {
        when (item) {
            is SearchResultItem.SongItem -> {
                val song = item.song
                val bareId = song.id.removePrefix("song:")
                if (!seenSongIds.add(bareId)) continue
                val dedupeKey = song.getDeduplicationKey()
                if (!seenSongDedupeKeys.add(dedupeKey)) continue

                val signature = song.searchMetadataSignature()
                if (signature != null) {
                    val existing = seenSongsBySignature.getOrPut(signature) { mutableListOf() }
                    if (existing.any { it.sameTrackDuration(song) }) continue
                    existing += song
                }
                kept += item
            }

            is SearchResultItem.AlbumItem -> {
                val album = item.album
                if (!seenAlbumIds.add(album.id)) continue
                val albumKey = album.libraryAlbumKey()
                if (albumKey != null && !seenAlbumKeys.add(albumKey)) continue
                kept += item
            }

            is SearchResultItem.ArtistItem -> {
                val artist = item.artist
                val channelId = artist.channelId?.trim()?.takeIf { it.isNotEmpty() }
                if (channelId != null && !seenArtistChannelIds.add(channelId)) continue
                if (!seenArtistIds.add(artist.id)) continue
                val nameKey = artist.name.normalizeSearchArtist()
                if (nameKey !in UNKNOWN_ARTIST_NAMES && !seenArtistNames.add(nameKey)) continue
                kept += item
            }

            is SearchResultItem.PlaylistItem -> {
                val normalizedId = item.playlist.id.removePrefix("VL")
                if (!seenPlaylistIds.add(normalizedId)) continue
                kept += item
            }
        }
    }
    return kept
}
