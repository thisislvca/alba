package me.lvca.alba.app.ui.transfers

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.lvca.alba.app.ui.collections.coverReference
import me.lvca.alba.app.ui.gallery.CompactThumbnail
import me.lvca.alba.app.ui.gallery.LocalCompactThumbnail
import me.lvca.alba.app.ui.gallery.MediaThumbnail
import me.lvca.alba.engine.model.GalleryMedia
import me.lvca.alba.engine.model.TransferView

/**
 * Finds a transfer's photo in the library, for its thumbnail. The index is built the first time a row asks for one, so
 * a sheet with no transfers costs nothing.
 */
internal class MediaLookup(items: List<GalleryMedia>) {
    private val byId by lazy { items.associateBy { it.id } }

    operator fun get(id: String?): GalleryMedia? = id?.let(byId::get)
}

/** The library as [MediaLookup]; empty where no library is shown, and rows fall back to their state's glyph. */
internal val LocalMediaLookup = staticCompositionLocalOf { MediaLookup(emptyList()) }

/** Provides [items] as the [LocalMediaLookup] to [content], so the transfer rows in it show their photos. */
@Composable
internal fun ProvideMediaLookup(items: List<GalleryMedia>, content: @Composable () -> Unit) {
    val lookup = remember(items) { MediaLookup(items) }
    CompositionLocalProvider(LocalMediaLookup provides lookup, content = content)
}

/**
 * A transfer's photo as a small rounded square: its preview when there is one, its accent colours while it loads, or
 * the transfer state's glyph when the photo isn't in the library (a picker upload, a file since deleted) or its
 * preview can't be decoded (a RAW format Android can't read, a missing file).
 */
@Composable
internal fun TransferThumbnail(item: TransferView, modifier: Modifier = Modifier, size: Dp = 48.dp) {
    val media = LocalMediaLookup.current[item.mediaId]
    val background = media?.let { Brush.linearGradient(listOf(Color(it.accentStartArgb), Color(it.accentEndArgb))) }
        ?: Brush.linearGradient(List(2) { MaterialTheme.colorScheme.surfaceContainerHighest })
    Box(modifier.size(size).clip(MaterialTheme.shapes.small).background(background).testTag("transfer-thumbnail-${item.id.value}"),
        contentAlignment = Alignment.Center) {
        val reference = media?.coverReference()
        when {
            reference != null -> CompositionLocalProvider(
                LocalCompactThumbnail provides CompactThumbnail(item.state.icon(), "transfer-preview-${item.id.value}"),
            ) { MediaThumbnail(reference, null, Modifier.fillMaxSize(), sourceRevision = media.sourceRevision) }
            media == null -> Icon(item.state.icon(), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
