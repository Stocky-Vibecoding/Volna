package com.metrolist.android.playback

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import coil3.ImageLoader
import com.metrolist.android.custom.VolnaTrackShareHostState
import com.metrolist.android.custom.VolnaTrackShareManager
import com.metrolist.android.ui.theme.PlayerColorExtractor
import com.metrolist.android.utils.artworkUiVisible
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.ui.theme.DefaultThemeColor
import com.metrolist.shared.viewmodels.PlayerArtworkColors
import com.metrolist.shared.viewmodels.PlayerPlatformServices

class AndroidPlayerPlatformServices(
    private val context: Context,
    private val imageLoader: ImageLoader,
) : PlayerPlatformServices {
    override val artworkVisible = artworkUiVisible(context)

    override fun onMemoryPressure(trim: () -> Unit) {
        context.registerComponentCallbacks(
            object : ComponentCallbacks2 {
                override fun onConfigurationChanged(newConfig: Configuration) = Unit

                @Deprecated("Required by ComponentCallbacks on Android versions before API 34")
                override fun onLowMemory() = trim()

                @Suppress("DEPRECATION")
                override fun onTrimMemory(level: Int) {
                    if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) trim()
                }
            },
        )
    }

    override suspend fun extractArtworkColors(
        songId: String,
        thumbnailUrl: String,
    ): PlayerArtworkColors? = PlayerColorExtractor.extractColors(context, imageLoader, thumbnailUrl, DefaultThemeColor)

    override fun shareText(text: String) {
        val intent =
            Intent().apply {
                action = Intent.ACTION_SEND
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
        context.startActivity(Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun shareSong(song: SongItem) {
        VolnaTrackShareHostState.open(song)
    }

    override fun copyText(text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("Volna", text))
    }

    override fun copySongLink(song: SongItem): String {
        val text = VolnaTrackShareManager.buildMultiLinkText(song)
        VolnaTrackShareManager.copyToClipboard(
            context = context,
            label = "Ссылки на трек скопированы",
            text = text,
        )
        return text
    }
}
