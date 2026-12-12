package com.unshoo.pixelmusic.data

import com.unshoo.pixelmusic.data.model.Album
import com.unshoo.pixelmusic.data.model.AlbumSongSource
import com.unshoo.pixelmusic.data.model.Song
import com.unshoo.pixelmusic.data.model.combineAlbumTracks
import com.unshoo.pixelmusic.data.model.combineLibraryAlbums
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LibraryAlbumSourcesTest {
    @Test
    fun `matching albums share a card and retain every source id`() {
        val local = Album.empty().copy(id = 1, title = "Moosetape", artist = "Sidhu Moose Wala", songCount = 4)
        val telegram = local.copy(id = 2, title = "Moosetape ", albumArtUriString = "content://cover")
        val youtube = local.copy(id = 3, title = "MOOSETAPE", songCount = 32)
        val differentArtist = local.copy(id = 4, artist = "Another Artist")

        val albums = listOf(local, telegram, youtube, differentArtist).combineLibraryAlbums()

        assertEquals(listOf(3L, 4L), albums.map(Album::id))
        assertEquals(listOf(1L, 2L, 3L), albums.first().libraryVariantIds)
        assertEquals("content://cover", albums.first().albumArtUriString)
    }

    @Test
    fun `all sources prefer the local recording and keep distinct versions`() {
        val local = Song.emptySong().copy(
            id = "local", title = "Attach", artist = "Sidhu Moose Wala", path = "/local.flac", duration = 180_000
        )
        val telegram = local.copy(id = "telegram", path = "", contentUriString = "telegram://chat/1")
        val youtube = local.copy(id = "youtube", path = "", contentUriString = "youtube://track")
        val extended = youtube.copy(id = "extended", duration = 210_000)
        val variants = listOf(telegram, youtube, local, extended)

        assertEquals(listOf("local", "extended"), combineAlbumTracks(variants).map(Song::id))
        assertEquals(listOf(telegram), variants.filter(AlbumSongSource.TELEGRAM::includes))
    }
}
