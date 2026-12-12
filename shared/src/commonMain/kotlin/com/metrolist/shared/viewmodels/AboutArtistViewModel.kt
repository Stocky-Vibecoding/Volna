package com.metrolist.shared.viewmodels

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

@Serializable
data class ArtistPhoto(
    val url: String,
    val pageUrl: String? = null,
)

@Serializable
data class LastFmArtistData(
    val photos: List<ArtistPhoto> = emptyList(),
    val tags: List<String> = emptyList(),
    val summary: String? = null,
    val listeners: String? = null,
    val scrobbles: String? = null,
    val similarArtists: List<String> = emptyList(),
)

class AboutArtistViewModel(
    @Suppress("UNUSED_PARAMETER") private val artistId: String,
    @Suppress("UNUSED_PARAMETER") private val artistName: String,
    @Suppress("UNUSED_PARAMETER") private val scope: CoroutineScope,
) {
    private val _uiState = MutableStateFlow(AboutArtistUiState(lastFmData = LastFmArtistData(), isLoading = false))
    val uiState: StateFlow<AboutArtistUiState> = _uiState.asStateFlow()

    fun load(@Suppress("UNUSED_PARAMETER") catalogTitles: List<String>) = Unit

    data class AboutArtistUiState(
        val lastFmData: LastFmArtistData? = null,
        val isLoading: Boolean = false,
        val hasError: Boolean = false,
    )
}
