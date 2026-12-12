package com.unshoo.pixelmusic.presentation.screens

import com.unshoo.pixelmusic.data.model.Song
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class OfflineHomeMixTest {
    @Test
    fun `a sparse daily mix is filled with playable library tracks and distinct covers`() = runTest {
        val unavailable = song("online", "remote")
        val daily = song("download", "album-1")
        val library = (2..6).map { song("local-$it", "album-$it") }
        val duplicates = (1..30).map { song("same-album-$it", "album-1") }

        val mix = selectOfflineHomeMix((listOf(unavailable, daily) + duplicates + library).asSequence()) {
            it.id != unavailable.id
        }

        assertEquals((1..6).map { "album-$it" }, mix.take(6).map(Song::albumArtUriString))
        assertEquals(30, mix.size)
        assertEquals(daily, mix.first())
    }

    private fun song(id: String, art: String): Song = Song.emptySong().copy(id = id, albumArtUriString = art)
}
