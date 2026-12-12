package com.metrolist.shared.ui.player

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.Dp
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.ui.components.PlayerMenuAction
import com.metrolist.shared.viewmodels.PlayerViewModel

data class PlayerArtworkCrossfade(
    val nextArtworkUrl: String? = null,
    val progressProvider: () -> Float = { 0f },
) {
    val progress: Float get() = progressProvider()
}

@Stable
interface PlayerPlatform {
    val supportsPictureInPicture: Boolean
    val supportsVideoPlayback: Boolean

    @Composable
    fun isTouchExplorationEnabled(): Boolean

    @Composable
    fun artworkCrossfade(currentSongId: String?): PlayerArtworkCrossfade

    @Composable
    fun PlayerWindowEffects(
        hideSystemBars: Boolean,
        lockLandscape: Boolean,
        lightStatusBars: Boolean?,
    )

    fun enterPictureInPicture(
        isPlaying: Boolean,
        hasVideo: Boolean,
    )

    @Composable
    fun MusicVideoSurface(
        modifier: Modifier,
        cornerRadius: Dp,
        fillContainer: Boolean,
        showControls: Boolean,
        useSurfaceView: Boolean,
        onFullscreenClick: (() -> Unit)?,
        onPiPClick: (() -> Unit)?,
    )

    @Composable
    fun PlayerMenu(
        viewModel: PlayerViewModel,
        onDismiss: () -> Unit,
        onNavigateToAlbum: (String) -> Unit,
        onNavigateToArtist: (String) -> Unit,
        onNavigateToListenTogether: () -> Unit,
        onShowSongDetails: () -> Unit,
        extraActions: List<PlayerMenuAction>,
    )

    @Composable
    fun SongDetailsSheet(
        viewModel: PlayerViewModel,
        onDismiss: () -> Unit,
    )

    @Composable
    fun lyricsShareAction(viewModel: PlayerViewModel): ((String) -> Unit)? = null

    @Composable
    fun LyricsMenu(
        viewModel: PlayerViewModel,
        onDismiss: () -> Unit,
        onShowLyricsOffset: () -> Unit,
    )

    @Composable
    fun ModalSheet(
        onDismissRequest: () -> Unit,
        sheetMaxWidth: Dp,
        dragHandle: @Composable () -> Unit,
        content: @Composable ColumnScope.() -> Unit,
    )

    @Composable
    fun downloadedSongIds(): Set<String>

    @Composable
    fun rememberSongDownloader(): (List<SongItem>) -> Unit

    @Composable
    fun rememberPlaylistAdder(): (List<SongItem>) -> Unit

    @Composable
    fun QueueMenu(
        song: SongItem,
        durationText: String?,
        isLiked: Boolean,
        onDismiss: () -> Unit,
        onRemoveFromQueue: (() -> Unit)?,
        onPlayNext: () -> Unit,
        onStartRadio: () -> Unit,
        onAddToQueue: () -> Unit,
        onLike: () -> Unit,
        onGoToAlbum: (() -> Unit)?,
        onGoToArtist: (String) -> Unit,
        onShare: () -> Unit,
        onAltShare: (() -> Unit)? = null,
        onDownload: () -> Unit,
        onNavigateToListenTogether: () -> Unit,
    )
}

val LocalPlayerPlatform = staticCompositionLocalOf<PlayerPlatform> { error("No PlayerPlatform provided") }
