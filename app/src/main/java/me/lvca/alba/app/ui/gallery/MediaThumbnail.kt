package me.lvca.alba.app.ui.gallery

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.util.LruCache
import android.util.Size
import androidx.compose.animation.core.animate
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.lvca.alba.app.R
import me.lvca.alba.app.ui.designsystem.AlbaIcons
import me.lvca.alba.app.ui.designsystem.theme.AlbaIconSize
import me.lvca.alba.app.ui.designsystem.theme.AlbaSpacing
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.app.ui.viewer.PhotoZoomState
import me.lvca.alba.app.ui.viewer.PinchToClose
import me.lvca.alba.app.ui.viewer.photoTapGestures
import me.lvca.alba.app.ui.viewer.photoZoomGestures
import me.lvca.alba.app.ui.viewer.reduceGalleryMotion
import me.lvca.alba.app.ui.viewer.sharedPhoto
import java.io.DataInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** Whether previews are paused because phone storage is low. A missing preview then blames storage, not the network. */
internal val LocalPreviewStorageLow = compositionLocalOf { false }

/**
 * The viewer's page around a full-screen photo: [retry] asks for the preview again when there is none to show (Try again),
 * and [statusVisible] is false while the viewer shows its own progress or error, so the two never overlap.
 */
internal data class ViewerPhotoPage(val retry: () -> Unit, val statusVisible: Boolean)

internal val LocalViewerPhotoPage = compositionLocalOf<ViewerPhotoPage?> { null }

private data class TransitionThumbnailKey(val mediaId: String, val sourceRevision: String)

// Visible images already own these bitmaps. Keep their identity available to the incoming
// shared element even if background decoding evicts the corresponding LRU cache entry.
// Access is confined to composition/effects on the UI thread; disposal releases each owner.
private val visibleThumbnails = mutableMapOf<TransitionThumbnailKey, MutableMap<Any, Bitmap>>()

// A sharp viewer decode can evict grid thumbnails. Keep small return targets separately
// so the incoming shared element exists immediately, even when the disk decode is cold.
private val transitionThumbnails = object : LruCache<TransitionThumbnailKey, Bitmap>(4 * 1_024) {
    override fun sizeOf(key: TransitionThumbnailKey, value: Bitmap): Int = (value.allocationByteCount / 1_024).coerceAtLeast(1)
}

private data class ThumbnailCacheKey(
    val reference: String,
    val targetSidePx: Int,
    val fullImage: Boolean,
    val sourceRevision: String,
    val isVideo: Boolean,
)

private data class ThumbnailLookupKey(val reference: String, val sourceRevision: String, val isVideo: Boolean)

private val thumbnailCacheKeys = mutableMapOf<ThumbnailLookupKey, MutableSet<ThumbnailCacheKey>>()

// Grid tiles and the viewer's photos keep separate caches. Shared, one full-screen photo (about 10 MB) and its
// neighbours pushed every tile out, so going back to the grid redrew each one from a grey placeholder.
private val thumbnailMemoryCache = bitmapCache(cacheKilobytes(MAX_CACHE_KB))
private val viewerMemoryCache = bitmapCache(cacheKilobytes(MAX_VIEWER_CACHE_KB))

private fun bitmapCache(kilobytes: Int) = object : LruCache<ThumbnailCacheKey, Bitmap>(kilobytes) {
    override fun sizeOf(key: ThumbnailCacheKey, value: Bitmap): Int =
        (value.allocationByteCount / BYTES_PER_KB).coerceAtLeast(1)

    override fun entryRemoved(evicted: Boolean, key: ThumbnailCacheKey, oldValue: Bitmap, newValue: Bitmap?) {
        thumbnailCacheKeys[key.lookupKey]?.let { keys ->
            keys.remove(key)
            if (keys.isEmpty()) thumbnailCacheKeys.remove(key.lookupKey)
        }
    }
}

private val ThumbnailCacheKey.lookupKey: ThumbnailLookupKey
    get() = ThumbnailLookupKey(reference, sourceRevision, isVideo)

private fun cacheThumbnail(key: ThumbnailCacheKey, bitmap: Bitmap) {
    key.cache.put(key, bitmap)
    // An image larger than the whole cache is evicted by put itself and must not stay in the index.
    if (key.cache.get(key) === bitmap) thumbnailCacheKeys.getOrPut(key.lookupKey, ::mutableSetOf) += key
}

private const val BYTES_PER_KB = 1_024

/** The viewer's fitted photos go to their own cache, so they never evict the grid's tiles. */
private val ThumbnailCacheKey.cache: LruCache<ThumbnailCacheKey, Bitmap>
    get() = if (fullImage) viewerMemoryCache else thumbnailMemoryCache

@Suppress("CyclomaticComplexMethod")
@Composable
fun MediaThumbnail(
    reference: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    zoomable: Boolean = false,
    isVideo: Boolean = false,
    retryVersion: Int = 0,
    sourceRevision: String = "",
    onTap: () -> Unit = {},
    onZoomChanged: (Boolean) -> Unit = {},
    fallbackReference: String? = null,
    sharedMediaId: String? = null,
    cacheMediaId: String? = null,
    sourceSize: IntSize = IntSize.Zero,
    presentationScale: () -> Float = { 1f },
    pinchToClose: PinchToClose? = null,
    reveal: TileReveal? = null,
) {
    val context = LocalContext.current
    val thumbnailCacheId = cacheMediaId ?: sharedMediaId
    var decodeFailure by remember(sharedMediaId ?: reference, sourceRevision) { mutableStateOf<ThumbnailFailure?>(null) }
    var localRetry by remember { mutableIntStateOf(0) }
    var decoding by remember { mutableStateOf(false) }
    var longestSidePx by remember { mutableIntStateOf(0) }
    val motionScheme = MaterialTheme.motionScheme
    val zoomState = remember(sharedMediaId ?: reference, zoomable, motionScheme) { PhotoZoomState(motionScheme) }
    // Derived so a pinch recomposes only when these flip, not on every frame.
    val zoomedIn by remember(zoomState) { derivedStateOf { zoomState.zoom > 1f } }
    val sharpen by remember(zoomState) { derivedStateOf { zoomState.zoom > SHARPEN_ZOOM } }
    val targetSidePx = if (zoomable && sharpen) (longestSidePx * 2).coerceAtMost(4096) else thumbnailSizeBucket(longestSidePx)
    val cacheKey = reference?.takeIf { targetSidePx > 0 }?.let {
        ThumbnailCacheKey(it, targetSidePx, contentScale == ContentScale.Fit, sourceRevision, isVideo)
    }
    val bitmap by rememberDecodedThumbnail(
        context = context, cacheKey = cacheKey,
        reference = reference, fallbackReference = fallbackReference,
        sourceRevision = sourceRevision, isVideo = isVideo,
        thumbnailCacheId = thumbnailCacheId, retryVersion = retryVersion + localRetry,
        onFailure = { decodeFailure = it }, onDecoding = { decoding = it },
    )

    // A tile that had to wait for its decode fades the photo in over the flat placeholder; cached tiles show at once.
    val fadesIn = remember(sharedMediaId ?: reference, sourceRevision) { bitmap == null }
    val placeholder = MaterialTheme.colorScheme.surfaceContainerHigh
    // The tile's badges and scrims read the same reveal, so they change with the photo and never on their own.
    val tileReveal = reveal ?: remember { TileReveal() }
    val shown = bitmap != null
    val tile = contentScale != ContentScale.Fit
    val fades = fadesIn && tile && !reduceGalleryMotion()
    // Applied before this frame is drawn, so a cached photo appears with its scrim and white badges at once.
    SideEffect {
        if (!shown) tileReveal.progress = 0f
        else if (!fades) tileReveal.progress = 1f
    }
    val revealSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    LaunchedEffect(tileReveal, shown) {
        if (shown && fades) {
            animate(tileReveal.progress, 1f, animationSpec = revealSpec) { value, _ -> tileReveal.progress = value }
        }
    }

    val thumbnailOwner = remember { Any() }
    DisposableEffect(thumbnailCacheId, sourceRevision, bitmap) {
        val key = thumbnailCacheId?.let { TransitionThumbnailKey(it, sourceRevision) }
        val loaded = bitmap
        if (key != null && loaded != null) visibleThumbnails.getOrPut(key) { mutableMapOf() }[thumbnailOwner] = loaded
        onDispose {
            if (key != null) visibleThumbnails[key]?.let { owners ->
                owners.remove(thumbnailOwner)
                if (owners.isEmpty()) visibleThumbnails.remove(key)
            }
        }
    }

    val tap by rememberUpdatedState(onTap)
    val zoomChanged by rememberUpdatedState(onZoomChanged)
    LaunchedEffect(zoomedIn) { zoomChanged(zoomedIn) }
    val zoomScope = rememberCoroutineScope()
    val reduceMotion = reduceGalleryMotion()
    val dpi = LocalDensity.current.density * 160f
    SideEffect {
        zoomState.image = bitmap?.let { IntSize(it.width, it.height) } ?: IntSize.Zero
        zoomState.source = sourceSize
        zoomState.dpi = dpi
    }
    val zoomDescription = stringResource(if (zoomedIn) R.string.photo_zoomed else R.string.photo_fit)
    val toggleLabel = stringResource(R.string.toggle_photo_controls)
    val zoomLabel = stringResource(if (zoomedIn) R.string.reset_photo_zoom else R.string.zoom_in_photo)
    Box(
        modifier = modifier
            .onSizeChanged { size -> longestSidePx = maxOf(size.width, size.height); zoomState.viewport = size }
            .then(if (zoomable) Modifier.semantics {
                stateDescription = zoomDescription
                onClick(label = toggleLabel) { tap(); true }
                customActions = listOf(CustomAccessibilityAction(zoomLabel) {
                    val center = Offset(zoomState.viewport.width / 2f, zoomState.viewport.height / 2f)
                    zoomState.launch(zoomScope) { zoomState.toggle(center, reduceMotion) }; true
                })
            }
                .photoZoomGestures(zoomState, reduceMotion, pinchToClose)
                // After the pinch so it sees each touch first and can claim a double-tap drag. A sharper resource is
                // still the same photo; do not cancel an in-flight tap.
                .photoTapGestures(zoomState, reduceMotion, sharedMediaId ?: reference, sourceRevision) { tap() } else Modifier)
            .clipToBounds()
            // Every tile sits on one flat neutral placeholder, as on iCloud.com and in Google Photos: waiting for its
            // preview, decoding it or failing alike. The photo fades in over it; the viewer keeps its own canvas.
            .then(if (contentScale == ContentScale.Fit) Modifier else Modifier.background(placeholder)),
        contentAlignment = Alignment.Center,
    ) {
        val loaded = bitmap
        if (loaded != null) {
            Image(
                bitmap = loaded.asImageBitmap(),
                contentDescription = contentDescription,
                // Both endpoints crop inside the travelling rectangle. The viewer rectangle itself
                // fits the decoded aspect ratio, so the square tile uncrops smoothly without distortion.
                contentScale = ContentScale.Crop,
                modifier = Modifier.then(if (contentScale == ContentScale.Fit) Modifier.layout { measurable, constraints ->
                    // The viewer's swipe-down scale is a layout size, so the shared element returns from it.
                    val fit = minOf(constraints.maxWidth.toFloat() / loaded.width, constraints.maxHeight.toFloat() / loaded.height) *
                        presentationScale()
                    val width = (loaded.width * fit).toInt().coerceAtLeast(1)
                    val height = (loaded.height * fit).toInt().coerceAtLeast(1)
                    val placeable = measurable.measure(Constraints.fixed(width, height))
                    layout(width, height) { placeable.place(0, 0) }
                } else Modifier)
                    .sharedPhoto(sharedMediaId)
                    .fillMaxSize()
                    .then(if (sharedMediaId != null) Modifier.testTag("photo-${if (contentScale == ContentScale.Fit) "viewer" else "tile"}-$sharedMediaId") else Modifier)
                    .then(if (zoomable) Modifier.graphicsLayer {
                        scaleX = zoomState.zoom; scaleY = zoomState.zoom
                        translationX = zoomState.offset.x; translationY = zoomState.offset.y
                    } else Modifier)
                    .clipToBounds(),
            )
            // The placeholder lifting off a newly decoded tile. Drawn, not recomposed, while it fades.
            if (tile) Spacer(Modifier.fillMaxSize().drawBehind {
                (1f - tileReveal.progress).takeIf { it > 0f }?.let { drawRect(placeholder, alpha = it) }
            })
        } else {
            val pageRetry = LocalViewerPhotoPage.current?.retry
            // Decoding the same unsupported or malformed bytes again can't succeed, so those failures offer no retry.
            // Any other failure decodes again and asks the viewer to fetch the photo again.
            val retry: (() -> Unit)? = when {
                decodeFailure?.retryable == false -> null
                reference != null -> { { localRetry += 1; pageRetry?.invoke() } }
                else -> pageRetry
            }
            ThumbnailStatus(decodeFailure, decoding, hasReference = reference != null, fit = contentScale == ContentScale.Fit,
                contentDescription, retry = retry)
        }
    }
}

/** Owns the decode state and cache continuity, leaving [MediaThumbnail] to layout and gestures. */
@Composable
private fun rememberDecodedThumbnail(
    context: Context,
    cacheKey: ThumbnailCacheKey?,
    reference: String?,
    fallbackReference: String?,
    sourceRevision: String,
    isVideo: Boolean,
    thumbnailCacheId: String?,
    retryVersion: Int,
    onFailure: (ThumbnailFailure?) -> Unit,
    onDecoding: (Boolean) -> Unit,
): State<Bitmap?> = key(thumbnailCacheId ?: reference, sourceRevision) {
    produceState<Bitmap?>(
        initialValue = thumbnailCacheId?.let { visibleThumbnails[TransitionThumbnailKey(it, sourceRevision)]?.values?.firstOrNull() }
            ?: cacheKey?.let { key -> key.cache.get(key) }
            ?: cachedThumbnail(reference, fallbackReference, sourceRevision, isVideo)
            ?: thumbnailCacheId?.let { transitionThumbnails.get(TransitionThumbnailKey(it, sourceRevision)) },
        key1 = cacheKey,
        key2 = retryVersion,
    ) {
        val key = cacheKey ?: return@produceState
        onFailure(null)
        val decoded = decodeForDisplay(context, key, fallbackReference, onFailure, onDecoding)
        decoded?.also { loaded -> cacheThumbnail(key, loaded) }
        if (decoded != null) {
            if (key.fullImage && thumbnailCacheId != null) {
                withContext(Dispatchers.IO) {
                    val ratio = minOf(1f, 512f / maxOf(decoded.width, decoded.height))
                    val small = Bitmap.createScaledBitmap(
                        decoded,
                        (decoded.width * ratio).toInt().coerceAtLeast(1),
                        (decoded.height * ratio).toInt().coerceAtLeast(1),
                        true,
                    )
                    transitionThumbnails.put(TransitionThumbnailKey(thumbnailCacheId, sourceRevision), small)
                }
            }
            value = decoded
        }
    }
}

/** Decodes and prepares new pixels off the frame thread, classifying failures for the existing retry UI. */
private suspend fun decodeForDisplay(
    context: Context,
    key: ThumbnailCacheKey,
    fallbackReference: String?,
    onFailure: (ThumbnailFailure?) -> Unit,
    onDecoding: (Boolean) -> Unit,
): Bitmap? {
    onDecoding(true)
    return try {
        key.cache.get(key) ?: withContext(Dispatchers.IO) {
            // Bitmap GPU upload can be as costly as decoding. Exact cache hits were prepared when first decoded.
            decodeWithFallback(context, key, fallbackReference).also { it.prepareToDraw() }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: SecurityException) {
        onFailure(ThumbnailFailure.ACCESS)
        null
    } catch (_: FileNotFoundException) {
        onFailure(ThumbnailFailure.MISSING)
        null
    } catch (e: ImageDecoder.DecodeException) {
        onFailure(withContext(Dispatchers.IO) { decodeFailureOf(context, key.reference, e) })
        null
    } catch (_: Exception) {
        onFailure(ThumbnailFailure.DECODE)
        null
    } finally {
        onDecoding(false)
    }
}

/**
 * What a thumbnail without pixels shows. A tile stays a plain placeholder while its preview is on the way (not yet
 * requested, downloading or decoding) and shows a glyph only for a real failure or when low storage paused previews;
 * the viewer shows its status card.
 */
@Composable
private fun ThumbnailStatus(failure: ThumbnailFailure?, decoding: Boolean, hasReference: Boolean, fit: Boolean, contentDescription: String?,
    retry: (() -> Unit)?) {
    val storageLow = LocalPreviewStorageLow.current
    val label = stringResource(when (failure) {
        ThumbnailFailure.ACCESS -> R.string.photo_access_lost
        ThumbnailFailure.MISSING -> R.string.photo_file_missing
        ThumbnailFailure.DECODE, ThumbnailFailure.MALFORMED -> R.string.photo_decode_failed
        ThumbnailFailure.UNSUPPORTED -> R.string.photo_format_unsupported
        null -> when {
            decoding -> R.string.loading
            storageLow -> R.string.photo_preview_storage_low
            else -> R.string.photo_preview_unavailable
        }
    })
    val icon = when {
        failure != null -> AlbaIcons.Info
        storageLow -> AlbaIcons.PhoneAndroid
        else -> AlbaIcons.CloudQueue
    }
    val description = listOfNotNull(contentDescription, label).joinToString(". ")
    // A field of spinners or cloud glyphs reads as broken while a screenful of previews downloads, so a waiting tile
    // shows nothing. Without a reference the tile cannot tell a slow download from a failed one; refreshing retries it.
    val tileGlyph = failure != null || (storageLow && !hasReference)
    if (fit) {
        if (LocalViewerPhotoPage.current?.statusVisible != false) ViewerPhotoStatus(decoding, icon, description, label, retry, decodeFailed = hasReference)
    } else if (tileGlyph) Icon(icon, contentDescription = description, tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(12.dp).size(AlbaIconSize.large).testTag("tile-preview-problem"))
}

/**
 * The viewer's loading or error state for a photo it cannot show, centred on a card so it reads on the light canvas
 * and on the black one alike. [decodeFailed] keeps the decode retry's own label; otherwise the action is Try again.
 */
@Composable
private fun ViewerPhotoStatus(decoding: Boolean, icon: ImageVector, description: String, label: String, retry: (() -> Unit)?,
    decodeFailed: Boolean) {
    val colors = AlbaTheme.colors.viewer
    if (decoding) {
        CircularProgressIndicator(Modifier.size(AlbaIconSize.standard).testTag("viewer-photo-loading"), color = colors.foreground, strokeWidth = 2.dp)
        return
    }
    // A short photo slot, such as the photo above the details panel in landscape, drops the icon and the outer margin
    // so the message and a full-height button still fit; anything taller than the slot scrolls instead of squashing.
    BoxWithConstraints(contentAlignment = Alignment.Center) {
        val short = maxHeight < StatusShortSlot
        Surface(Modifier.padding(if (short) AlbaSpacing.md else AlbaSpacing.xxl).widthIn(max = 360.dp).testTag("viewer-photo-status"),
            shape = MaterialTheme.shapes.large, color = colors.card, contentColor = colors.foreground) {
            // Scrolls only when it overflows, so drags on a card that fits still reach the viewer's zoom and paging.
            val scroll = rememberScrollState()
            Column(Modifier.verticalScroll(scroll, enabled = scroll.maxValue > 0)
                .padding(horizontal = AlbaSpacing.xxl, vertical = if (short) AlbaSpacing.md else AlbaSpacing.xl),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(AlbaSpacing.md)) {
                if (!short) Icon(icon, contentDescription = description, tint = colors.secondary, modifier = Modifier.size(AlbaIconSize.large))
                // Without the icon, the message carries its description.
                Text(label, if (short) Modifier.semantics { contentDescription = description } else Modifier,
                    style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
                if (retry != null) {
                    if (decodeFailed) TextButton(onClick = retry, modifier = Modifier.testTag("retry-decode")) { Text(stringResource(R.string.retry_photo)) }
                    else FilledTonalButton(onClick = retry, modifier = Modifier.testTag("retry-preview")) {
                        Text(stringResource(R.string.try_again))
                    }
                }
            }
        }
    }
}

/** Below this height the viewer's photo status leaves out its icon. */
private val StatusShortSlot = 280.dp

/**
 * How far a grid tile's photo has appeared: 0 while the tile has no pixels, rising to 1 as the photo fades in over the
 * placeholder (at once under reduced motion or from the memory cache). Badges and scrims drawn over the tile read it
 * while drawing, so they follow the photo's own fade without recomposing.
 */
@Stable
class TileReveal {
    var progress by mutableFloatStateOf(0f)
}

private fun cachedThumbnail(reference: String?, fallback: String?, revision: String, isVideo: Boolean): Bitmap? =
    listOfNotNull(reference, fallback).asSequence().distinct()
        .flatMap { path ->
            thumbnailCacheKeys[ThumbnailLookupKey(path, revision, isVideo)].orEmpty().asSequence()
                .mapNotNull { key -> key.cache.get(key) }
        }
        .maxByOrNull { bitmap -> bitmap.width.toLong() * bitmap.height }

/** Why a thumbnail has no pixels. Only a [retryable] failure can turn out differently on another try. */
private enum class ThumbnailFailure(val retryable: Boolean) {
    ACCESS(true),
    MISSING(true),

    /** Reading or decoding failed in a way that may not happen again, such as a file that was still incomplete. */
    DECODE(true),

    /** The decoder rejected the bytes themselves. */
    MALFORMED(false),

    /** A format this phone has no working decoder for, such as a HEIC its HEVC decoder can't read. */
    UNSUPPORTED(false),
}

/**
 * Decodes [key]'s reference. When that fails, a file this phone can't decode (a HEIC its HEVC decoder rejects, say)
 * still has iCloud's JPEG preview in [fallback]: that is shown rather than an error. Without one, the original failure
 * is thrown, to explain what happened.
 */
private fun decodeWithFallback(context: Context, key: ThumbnailCacheKey, fallback: String?): Bitmap = try {
    decodeThumbnail(context, key.reference, key.targetSidePx, key.fullImage, key.isVideo)
} catch (e: IOException) {
    fallback?.takeIf { it != key.reference }
        ?.let { runCatching { decodeThumbnail(context, it, key.targetSidePx, key.fullImage, key.isVideo) }.getOrNull() }
        ?: throw e
}

/** Classifies a failed decode of [reference]: an ISO-BMFF image (HEIC, AVIF, CR3) the decoder rejects is unsupported here. */
private fun decodeFailureOf(context: Context, reference: String, error: ImageDecoder.DecodeException): ThumbnailFailure {
    if (error.error == ImageDecoder.DecodeException.SOURCE_INCOMPLETE) return ThumbnailFailure.DECODE
    val header = runCatching {
        val stream = if (reference.startsWith("content://")) context.contentResolver.openInputStream(reference.toUri()) else File(reference).inputStream()
        stream?.use { input -> ByteArray(ISO_BMFF_HEADER_BYTES).also { DataInputStream(input).readFully(it) } }
    }.getOrNull()
    return if (header != null && isCodecImageContainer(header)) ThumbnailFailure.UNSUPPORTED else ThumbnailFailure.MALFORMED
}

/** An ISO-BMFF file opens with a box: its size, its type ("ftyp") and the major brand, four bytes each. */
private const val ISO_BMFF_HEADER_BYTES = 12
private const val BOX_TYPE_OFFSET = 4
private const val BRAND_OFFSET = 8
private const val FOUR_CC = 4

/** ISO-BMFF image brands, whose decoding depends on the phone's video decoders rather than on Android itself. */
private val codecImageBrands = setOf("heic", "heix", "hevc", "hevx", "heim", "heis", "hevm", "hevs", "mif1", "msf1", "avif", "avis", "crx ")

/** Whether [header], a file's first bytes, opens an ISO-BMFF image (HEIC, HEIF, AVIF, CR3) that needs a video decoder. */
internal fun isCodecImageContainer(header: ByteArray): Boolean {
    if (header.size < ISO_BMFF_HEADER_BYTES) return false
    val box = String(header, BOX_TYPE_OFFSET, FOUR_CC, Charsets.US_ASCII)
    val brand = String(header, BRAND_OFFSET, FOUR_CC, Charsets.US_ASCII)
    return box == "ftyp" && brand in codecImageBrands
}

internal fun loadThumbnail(
    context: Context,
    reference: String,
    targetSidePx: Int,
    fullImage: Boolean,
    isVideo: Boolean = false,
): Bitmap? = runCatching {
    decodeThumbnail(context, reference, targetSidePx, fullImage, isVideo)
}.getOrNull()

private fun decodeThumbnail(context: Context, reference: String, targetSidePx: Int, fullImage: Boolean, isVideo: Boolean): Bitmap {
    val contentReference = reference.startsWith("content://")
    val contentIsVideo = contentReference && context.contentResolver.getType(reference.toUri())?.startsWith("video/") == true
    val bitmap = if (isVideo || (contentIsVideo && fullImage)) {
        val retriever = MediaMetadataRetriever()
        try {
            if (contentReference) retriever.setDataSource(context, reference.toUri()) else retriever.setDataSource(reference)
            retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, targetSidePx, targetSidePx)
        } finally { retriever.release() }
    } else if (contentReference && !fullImage) {
        context.contentResolver.loadThumbnail(reference.toUri(), Size(targetSidePx, targetSidePx), null)
    } else {
        // ImageDecoder applies EXIF rotation/mirroring, and sizes before allocating pixels.
        val source = if (contentReference) ImageDecoder.createSource(context.contentResolver, reference.toUri())
            else ImageDecoder.createSource(File(reference))
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val longest = maxOf(info.size.width, info.size.height)
            val ratio = minOf(1.0, targetSidePx.toDouble() / longest)
            decoder.setTargetSize((info.size.width * ratio).toInt().coerceAtLeast(1), (info.size.height * ratio).toInt().coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }
    if (!contentReference) File(reference).setLastModified(System.currentTimeMillis())
    return bitmap ?: throw IOException("No decodable frame")
}

/** An eighth of the heap, within bounds. The viewer's larger cap holds the photo on screen and one either side. */
private fun cacheKilobytes(maxKb: Int): Int = (Runtime.getRuntime().maxMemory() / 1_024L / 8L)
    .coerceIn(MIN_CACHE_KB.toLong(), maxKb.toLong())
    .toInt()

/** Above this zoom the viewer decodes at twice the screen size. */
private const val SHARPEN_ZOOM = 1.1f

private const val MIN_CACHE_KB = 4 * 1_024
private const val MAX_CACHE_KB = 16 * 1_024
private const val MAX_VIEWER_CACHE_KB = 32 * 1_024
