package com.metrolist.shared.settings

import com.metrolist.shared.ui.navigation.Screen

private val libraryStartupTabs = setOf("LIBRARY", "SONGS", "TRACKS", "FAVORITES", "ARTISTS", "ALBUMS", "PLAYLISTS")

fun defaultOpenTabRoot(current: String): String =
    when (current) {
        "WAVE", "MYSTERIOUS" -> "WAVE"
        "SEARCH" -> "SEARCH"
        in libraryStartupTabs -> "LIBRARY"
        else -> "HOME"
    }

fun defaultOpenTabScreen(current: String): Screen =
    when (current) {
        "WAVE", "MYSTERIOUS" -> Screen.Wave
        "FAVORITES" -> Screen.AutoPlaylist("liked")
        else -> {
            when (defaultOpenTabRoot(current)) {
                "SEARCH" -> Screen.Search
                "LIBRARY" -> Screen.Library
                else -> Screen.Home
            }
        }
    }

fun normalizeDefaultOpenTab(
    current: String,
    showHome: Boolean,
    showSearch: Boolean,
    showLibrary: Boolean,
): String {
    if (current == "WAVE" || current == "MYSTERIOUS") return "WAVE"
    val tab = current.takeUnless { it == "SONGS" } ?: "LIBRARY"
    val currentCategory =
        when (tab) {
            "HOME" -> 0
            "SEARCH" -> 1
            in libraryStartupTabs -> 2
            else -> -1
        }
    val visible = listOf(showHome, showSearch, showLibrary)
    if (currentCategory in visible.indices && visible[currentCategory]) return tab

    repeat(visible.size) { offset ->
        val index = (currentCategory + offset + 1).mod(visible.size)
        if (visible[index]) {
            return when (index) {
                0 -> "HOME"
                1 -> "SEARCH"
                else -> "LIBRARY"
            }
        }
    }
    return "WAVE"
}

fun Settings.updateDefaultOpenTab(tab: String) {
    val normalized = if (tab == "MYSTERIOUS") "WAVE" else tab
    if (defaultOpenTab != normalized) {
        defaultOpenTab = normalized
        libraryFilter = LibraryFilterType.DEFAULT
    }
}

fun Settings.initialLibraryFilter(): LibraryFilterType =
    when (libraryFilter) {
        LibraryFilterType.DEFAULT -> {
            when (defaultOpenTab) {
                "TRACKS" -> LibraryFilterType.TRACKS
                "ARTISTS" -> LibraryFilterType.ARTISTS
                "ALBUMS" -> LibraryFilterType.ALBUMS
                "PLAYLISTS" -> LibraryFilterType.PLAYLISTS
                else -> LibraryFilterType.ALL
            }
        }

        else -> {
            libraryFilter
        }
    }
