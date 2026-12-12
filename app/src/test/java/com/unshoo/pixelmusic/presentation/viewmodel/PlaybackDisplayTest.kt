package com.unshoo.pixelmusic.presentation.viewmodel

import com.unshoo.pixelmusic.data.model.Song
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PlaybackDisplayTest {
    private val selected = Song(
        id = "youtube_123", title = "Ahista Ahista", artist = "Kazinama", artistId = -1,
        album = "", albumId = -1, path = "", contentUriString = "youtube://123",
        albumArtUriString = "https://example.org/search.jpg", duration = 180000,
        mimeType = null, bitrate = null, sampleRate = null
    )

    @Test fun pendingTapIgnoresEmptyAndOutgoingReportsUntilMatchingItem() {
        assertTrue(isPendingPlaybackMismatch(selected.id, null))
        assertTrue(isPendingPlaybackMismatch(selected.id, "youtube_old"))
        assertFalse(isPendingPlaybackMismatch(selected.id, "song:${selected.id}"))
        assertFalse(isPendingPlaybackMismatch(null, null))
    }

    @Test fun partialLibraryRowKeepsSearchMetadataAndAcceptsFavoriteChange() {
        val partial = selected.copy(title = "", artist = "Unknown Artist", duration = 0,
            albumArtUriString = null, isFavorite = true)
        assertEquals(selected.copy(isFavorite = true), partial.withDisplayedMetadata(selected))
    }

    @Test fun resolvedDurationUpdatesWithoutReloadingArtwork() {
        val resolved = selected.copy(duration = 182000, albumArtUriString = "https://example.org/resized.jpg")
        assertEquals(selected.copy(duration = 182000), resolved.withDisplayedMetadata(selected))
    }

    @Test fun nextTrackNeverInheritsPreviousMetadata() {
        val next = selected.copy(id = "youtube_456", title = "", albumArtUriString = null)
        assertSame(next, next.withDisplayedMetadata(selected))
    }

    @Test fun aFallbackWithADifferentMediaIdKeepsTheSameTracksMetadata() {
        val original = selected.copy(youtubeId = "abcdefghijk", album = "Original album")
        val fallback = original.copy(id = "-15000000000000", title = "", artist = "",
            album = "", albumArtUriString = null, duration = 0)
        assertEquals(original.copy(id = fallback.id), fallback.withDisplayedMetadata(original))
    }

    @Test fun aFallbackMatchesTrackUsingYoutubePrefixEvenWithoutExplicitYoutubeId() {
        val original = selected.copy(id = "youtube_abcdefghijk", youtubeId = null,
            contentUriString = "youtube://abcdefghijk", album = "Original album")
        val fallback = original.copy(id = "-15000000000000", youtubeId = "abcdefghijk",
            title = "Unknown track", artist = "Unknown Artist", album = "",
            albumArtUriString = null, duration = 0)
        assertEquals(original.copy(id = fallback.id, youtubeId = "abcdefghijk"), fallback.withDisplayedMetadata(original))
    }

    @Test fun aPartialLibraryRowCanUseTheQueuedTracksArtworkBeforePlaybackStarts() {
        val partial = selected.copy(title = "Unknown track", artist = "Unknown Artist",
            albumArtUriString = null, duration = 0)
        assertEquals(selected, partial.withMissingTrackMetadata(selected))
    }
}
