package com.metrolist.shared.settings

import com.metrolist.shared.ui.navigation.Screen
import kotlin.test.Test
import kotlin.test.assertEquals

class NavigationTabPreferencesTest {
    @Test
    fun waveAndLegacyMysteriousResolveToWaveScreen() {
        assertEquals("WAVE", defaultOpenTabRoot("WAVE"))
        assertEquals("WAVE", defaultOpenTabRoot("MYSTERIOUS"))
        assertEquals(Screen.Wave, defaultOpenTabScreen("WAVE"))
        assertEquals(Screen.Wave, defaultOpenTabScreen("MYSTERIOUS"))
        assertEquals("WAVE", normalizeDefaultOpenTab("WAVE", showHome = true, showSearch = true, showLibrary = true))
        assertEquals("WAVE", normalizeDefaultOpenTab("MYSTERIOUS", showHome = true, showSearch = true, showLibrary = true))
        assertEquals("WAVE", normalizeDefaultOpenTab("HOME", showHome = false, showSearch = false, showLibrary = false))
    }

    @Test
    fun standardTabsResolveProperly() {
        assertEquals(Screen.Home, defaultOpenTabScreen("HOME"))
        assertEquals(Screen.Search, defaultOpenTabScreen("SEARCH"))
        assertEquals(Screen.Library, defaultOpenTabScreen("LIBRARY"))
        assertEquals(Screen.AutoPlaylist("liked"), defaultOpenTabScreen("FAVORITES"))
    }
}
