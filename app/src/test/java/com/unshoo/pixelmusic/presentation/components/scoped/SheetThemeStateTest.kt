package com.unshoo.pixelmusic.presentation.components.scoped

import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class SheetThemeStateTest {

    private val systemScheme = lightColorScheme(primary = Color(0xFF336699))
    private val activeAlbumScheme = lightColorScheme(primary = Color(0xFFAA2244))
    private val previousAlbumScheme = lightColorScheme(primary = Color(0xFF228855))

    @Test
    fun resolvePlayerSheetTargetScheme_withoutAlbumArt_usesSystemScheme() {
        val resolved = resolvePlayerSheetTargetScheme(
            isAlbumArtTheme = true,
            hasAlbumArt = false,
            currentSongActiveScheme = null,
            lastAlbumScheme = previousAlbumScheme,
            systemColorScheme = systemScheme
        )

        assertThat(resolved).isSameInstanceAs(systemScheme)
    }

    @Test
    fun resolvePlayerSheetTargetScheme_withPendingAlbumPalette_reusesPreviousAlbumScheme() {
        val resolved = resolvePlayerSheetTargetScheme(
            isAlbumArtTheme = true,
            hasAlbumArt = true,
            currentSongActiveScheme = null,
            lastAlbumScheme = previousAlbumScheme,
            systemColorScheme = systemScheme
        )

        assertThat(resolved).isSameInstanceAs(previousAlbumScheme)
    }

    @Test
    fun resolvePlayerSheetTargetScheme_withReadyAlbumPalette_usesCurrentAlbumScheme() {
        val resolved = resolvePlayerSheetTargetScheme(
            isAlbumArtTheme = true,
            hasAlbumArt = true,
            currentSongActiveScheme = activeAlbumScheme,
            lastAlbumScheme = previousAlbumScheme,
            systemColorScheme = systemScheme
        )

        assertThat(resolved).isSameInstanceAs(activeAlbumScheme)
    }

    @Test
    fun resolvePlayerSurfaceThemeFlags_lightThemeWithBlurEnabled_forcesDarkMiniAndFullPlayer() {
        val flags = resolvePlayerSurfaceThemeFlags(
            isAppDarkTheme = false,
            isNowPlayingBlurEnabled = true,
            isExpressivePlayerLayout = false
        )

        assertThat(flags.isDarkForMini).isTrue()
        assertThat(flags.isDarkForFull).isTrue()
    }

    @Test
    fun resolvePlayerSurfaceThemeFlags_lightThemeWithBlurAndExpressive_forcesDarkMiniAndFullPlayer() {
        val flags = resolvePlayerSurfaceThemeFlags(
            isAppDarkTheme = false,
            isNowPlayingBlurEnabled = true,
            isExpressivePlayerLayout = true
        )

        assertThat(flags.isDarkForMini).isTrue()
        assertThat(flags.isDarkForFull).isTrue()
    }

    @Test
    fun resolvePlayerSurfaceThemeFlags_lightThemeWithExpressiveWithoutBlur_forcesDarkMiniPlayerOnly() {
        val flags = resolvePlayerSurfaceThemeFlags(
            isAppDarkTheme = false,
            isNowPlayingBlurEnabled = false,
            isExpressivePlayerLayout = true
        )

        assertThat(flags.isDarkForMini).isTrue()
        assertThat(flags.isDarkForFull).isFalse()
    }

    @Test
    fun resolvePlayerSurfaceThemeFlags_lightThemeWithoutBlurOrExpressive_keepsLightMiniAndFullPlayer() {
        val flags = resolvePlayerSurfaceThemeFlags(
            isAppDarkTheme = false,
            isNowPlayingBlurEnabled = false,
            isExpressivePlayerLayout = false
        )

        assertThat(flags.isDarkForMini).isFalse()
        assertThat(flags.isDarkForFull).isFalse()
    }

    @Test
    fun resolvePlayerSurfaceThemeFlags_darkAppTheme_alwaysKeepsMiniAndFullPlayerDark() {
        val flags = resolvePlayerSurfaceThemeFlags(
            isAppDarkTheme = true,
            isNowPlayingBlurEnabled = false,
            isExpressivePlayerLayout = false
        )

        assertThat(flags.isDarkForMini).isTrue()
        assertThat(flags.isDarkForFull).isTrue()
    }

    @Test
    fun resolvePlayerSheetBackgroundColor_transitionsBetweenMiniAndFullContainerColors() {
        val darkMini = Color(0xFF101214)
        val lightFull = Color(0xFFF4F6F8)

        assertThat(resolvePlayerSheetBackgroundColor(darkMini, lightFull, 0f)).isEqualTo(darkMini)
        assertThat(resolvePlayerSheetBackgroundColor(darkMini, lightFull, 0.08f)).isEqualTo(darkMini)
        assertThat(resolvePlayerSheetBackgroundColor(darkMini, lightFull, 0.5f)).isEqualTo(lightFull)
        assertThat(resolvePlayerSheetBackgroundColor(darkMini, lightFull, 1f)).isEqualTo(lightFull)

        val midpoint = resolvePlayerSheetBackgroundColor(darkMini, lightFull, 0.29f)
        assertThat(midpoint.red).isGreaterThan(darkMini.red)
        assertThat(midpoint.red).isLessThan(lightFull.red)
    }

    @Test
    fun resolvePlayerSheetBackgroundColor_identicalColors_staysUnchangedAcrossExpansion() {
        val color = Color(0xFF1A1C1E)
        assertThat(resolvePlayerSheetBackgroundColor(color, color, 0f)).isEqualTo(color)
        assertThat(resolvePlayerSheetBackgroundColor(color, color, 0.3f)).isEqualTo(color)
        assertThat(resolvePlayerSheetBackgroundColor(color, color, 1f)).isEqualTo(color)
    }
}
