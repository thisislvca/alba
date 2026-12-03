@file:OptIn(ExperimentalLayoutApi::class)

package me.lvca.alba.app.ui.viewer

import androidx.activity.BackEventCompat
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.lvca.alba.app.R
import me.lvca.alba.app.ui.ExternalUse
import me.lvca.alba.app.ui.MediaScreenActions
import me.lvca.alba.app.ui.adaptive.albaLayout
import me.lvca.alba.app.ui.collections.AlbumChooser
import me.lvca.alba.app.ui.collections.isUserAlbum
import me.lvca.alba.app.ui.dayMonthLabel
import me.lvca.alba.app.ui.designsystem.AlbaCard
import me.lvca.alba.app.ui.designsystem.AlbaIcons
import me.lvca.alba.app.ui.designsystem.AlbaListRow
import me.lvca.alba.app.ui.designsystem.AlbaMenu
import me.lvca.alba.app.ui.designsystem.AlbaMenuDivider
import me.lvca.alba.app.ui.designsystem.AlbaMenuItem
import me.lvca.alba.app.ui.designsystem.FavoriteIcon
import me.lvca.alba.app.ui.designsystem.ICloudIcon
import me.lvca.alba.app.ui.designsystem.theme.AlbaIconSize
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.app.ui.designsystem.theme.ViewerColors
import me.lvca.alba.app.ui.designsystem.theme.sheet
import me.lvca.alba.app.ui.designsystem.theme.viewerTitle
import me.lvca.alba.app.ui.gallery.LocalViewerPhotoPage
import me.lvca.alba.app.ui.gallery.MediaThumbnail
import me.lvca.alba.app.ui.gallery.ViewerPhotoPage
import me.lvca.alba.app.ui.gallery.trashDaysLeftLabel
import me.lvca.alba.app.ui.shared.SharedPhotoControls
import me.lvca.alba.app.ui.timeLabel
import me.lvca.alba.app.ui.transfers.DeviceUploadControls
import me.lvca.alba.engine.model.*
import me.lvca.alba.protocol.account.ICloudAccountState
import me.lvca.alba.protocol.account.SessionStatus

@Composable
internal fun MediaDetailScreen(
    media: GalleryMedia,
    items: List<GalleryMedia>,
    collections: List<GalleryCollection>,
    currentAlbumId: String?,
    accountState: ICloudAccountState,
    uploadTransfer: TransferView?,
    isWorking: Boolean,
    isDownloadingOriginal: Boolean,
    actions: MediaScreenActions,
    onPageSettled: (String) -> Unit,
    gallerySnapshot: GraphicsLayer? = null,
    onViewerLightBars: (Boolean) -> Unit = {},
) {
    // AlbaRoot owns system-bar contrast for the active destination. Restoring an
    // outgoing viewer's captured values here races the gallery after its exit animation.
    val latestItems by rememberUpdatedState(items)
    val pager = remember { PagerState(currentPage = items.indexOfFirst { it.id == media.id }.coerceAtLeast(0), pageCount = { latestItems.size }) }
    val latestSelect by rememberUpdatedState(onPageSettled)
    val playback: PlaybackReader = remember(actions) { actions::openPlayback }
    var controls by rememberSaveable { mutableStateOf(true) }
    // A playing video hides the chrome by itself; that must not leave the next photo without its controls.
    var leavingVideo by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(media.id) {
        if (leavingVideo && media.kind != MediaKind.VIDEO) controls = true
        leavingVideo = media.kind == MediaKind.VIDEO
    }
    // An upload that could not be confirmed is settled by its bytes when its photo is opened, if a copy is in iCloud.
    val uncertain = uploadTransfer?.takeIf { it.state == TransferViewState.UNRESOLVED }?.id
    LaunchedEffect(uncertain) { uncertain?.let(actions::checkUncertain) }
    var videoPlaying by remember(media.id) { mutableStateOf(false) }
    var videoOptions by remember(media.id) { mutableStateOf(false) }
    var videoSpeedSheet by remember(media.id) { mutableStateOf(false) }
    var videoLoop by rememberSaveable(media.id) { mutableStateOf(true) }
    var zoomed by remember(media.id) { mutableStateOf(false) }
    LaunchedEffect(pager) {
        snapshotFlow { pager.settledPage }.distinctUntilChanged().collect { page -> latestItems.getOrNull(page)?.let { latestSelect(it.id) } }
    }
    val itemIds = remember(items) { items.map { it.id } }
    LaunchedEffect(itemIds) {
        val index = items.indexOfFirst { it.id == media.id }
        if (index >= 0 && !pager.isScrollInProgress && pager.currentPage != index) pager.scrollToPage(index)
    }
    var details by rememberSaveable(media.id) { mutableStateOf(false) }
    var playingLive by rememberSaveable(media.id) { mutableStateOf(false) }
    var sharedControls by rememberSaveable(media.id) { mutableStateOf(false) }
    if (sharedControls && media.isShared) SharedPhotoControls(media, actions) { sharedControls = false }
    var choosingAlbum by rememberSaveable(media.id) { mutableStateOf(false) }
    val activeScreen = LocalPhotoTransition.current?.active != false
    val canEdit = !isWorking && (media.origin == MediaOrigin.DEVICE || accountState == ICloudAccountState.Demo ||
        (accountState as? ICloudAccountState.SignedIn)?.status == SessionStatus.VERIFIED)
    val scope = rememberCoroutineScope()
    if (choosingAlbum) AlbumChooser(collections, dismiss = { choosingAlbum = false }, create = { name ->
        actions.createAlbumWithPhotos(name, listOf(media.id)); choosingAlbum = false
    }) { id ->
        actions.addToAlbum(id, listOf(media.id)); choosingAlbum = false
    }
    val darkViewer = AlbaTheme.colors.isDark
    val haptics = LocalHapticFeedback.current
    val colors = viewerColors()
    val reduceMotion = reduceGalleryMotion()
    // Keyed by photo only: a resize or rotation must not drop an in-flight drag (B3).
    val motionScheme = MaterialTheme.motionScheme
    val motion = remember(media.id, motionScheme) { ViewerMotion(details, motionScheme) }
    // Wide windows and phones in landscape open Info beside the photo; compact portrait keeps the sheet below it.
    val sidePane = albaLayout().infoSidePane
    BoxWithConstraints(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
        val density = LocalDensity.current
        val widthPx = with(density) { maxWidth.toPx() }
        val heightPx = with(density) { maxHeight.toPx() }
        val statusBarPx = WindowInsets.statusBarsIgnoringVisibility.getTop(density).toFloat()
        val paneWidth = infoPaneWidth(maxWidth)
        // How far Info travels as it opens: the sheet's height, or the side pane's width. Swiping up opens either.
        val detailsTravelPx = if (sidePane) with(density) { paneWidth.toPx() } else detailsSheetHeight(widthPx, heightPx, statusBarPx)
        val fullEffectPx = with(density) { ViewerSpec.DismissFullEffect.toPx() }
        val pose = { motion.pose(fullEffectPx, widthPx) }
        val panelSize = with(density) { (motion.details * detailsTravelPx).toDp() }
        val expanded = panelSize > 0.dp
        // Like Google Photos, a tap on a playing video brings back the whole chrome (top bar, actions and the playback
        // overlay) over a black canvas; the overlay hides it all again after a few seconds of playback.
        val chromeOn = controls
        val playingVideo = media.kind == MediaKind.VIDEO && videoPlaying
        val chromeFade = motionScheme.fastEffectsSpec<Float>()
        val canvasColor by animateColorAsState(if ((chromeOn && !playingVideo) || expanded) colors.canvas else colors.immersive,
            if (reduceMotion) snap() else motionScheme.fastEffectsSpec(), label = "viewer-canvas")
        SideEffect { onViewerLightBars(!darkViewer && (chromeOn || expanded)) }
        // GP hides the status and navigation bars with the chrome; an edge swipe reveals them briefly.
        ImmersiveSystemBars(activeScreen && !controls && !expanded)
        gallerySnapshot?.let { layer -> Box(Modifier.fillMaxSize().drawWithContent { drawLayer(layer) }) }
        Box(Modifier.fillMaxSize().drawBehind { drawRect(canvasColor, alpha = pose().backdrop) })
        var dragMode by remember { mutableStateOf<ViewerDrag?>(null) }
        fun showDetails(show: Boolean) {
            details = show
            controls = true
            motion.settleDetails(scope, show, reduceMotion)
        }
        val dragEnabled = !zoomed && !pager.isScrollInProgress && activeScreen
        // Like Google Photos, a swipe down ticks once as it passes the point where letting go closes the photo.
        var pastDismiss by remember { mutableStateOf(false) }
        val startDrag: (ViewerDrag) -> Unit = { mode -> dragMode = mode; pastDismiss = false; motion.begin() }
        val moveDrag: (ViewerDrag, Offset) -> Unit = { mode, delta ->
            if (mode == ViewerDrag.DISMISS) {
                motion.dragDismiss(delta)
                val past = shouldDismiss(motion.travel, fullEffectPx)
                if (past && !pastDismiss) haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                pastDismiss = past
            } else motion.dragDetails(delta.y, detailsTravelPx)
        }
        val stopDrag: (ViewerDrag, Velocity) -> Unit = { mode, velocity ->
            dragMode = null
            if (mode == ViewerDrag.DETAILS) showDetails(detailsOpenAfterRelease(motion.details, velocity.y))
            else if (shouldDismiss(motion.travel, fullEffectPx)) {
                // Keep the pose: the shared element returns to its tile from where the finger left it.
                motion.dragging = false
                actions.closeMedia()
            } else motion.settleDismiss(scope, reduceMotion)
        }
        // GP: pinching in at fit scale shrinks the photo with the fingers and fades the canvas like a swipe down;
        // released past half the fade it closes to its tile, otherwise it returns to fit.
        val latestActions by rememberUpdatedState(actions)
        val latestReduceMotion by rememberUpdatedState(reduceMotion)
        val pinchToClose = remember(motion) { object : PinchToClose {
            override fun pinch(scale: Float, translation: Offset) {
                if (!motion.dragging) motion.begin()
                motion.pinchClose(scale, translation)
            }
            override fun release(cancelled: Boolean) {
                if (!cancelled && shouldClosePinch(motion.pinchScale)) {
                    // Keep the pose: the shared element returns to its tile from where the fingers left it.
                    motion.dragging = false
                    latestActions.closeMedia()
                } else motion.settleDismiss(scope, latestReduceMotion)
            }
        } }
        val pagerDrag = Modifier.viewerDrag(dragEnabled, { details || motion.details > 0f }, startDrag, moveDrag, stopDrag)
        val handleDrag = Modifier.viewerDrag(dragEnabled, { true }, startDrag, moveDrag, stopDrag)
        PredictiveBackHandler(enabled = activeScreen) { progress ->
            val wasExpanded = details || expanded
            motion.begin()
            var startY = Float.NaN
            try {
                progress.collect { event ->
                    if (startY.isNaN()) startY = event.touchY
                    if (wasExpanded) motion.moveDetails(1f - event.progress)
                    else motion.moveBack(event.progress, if (event.swipeEdge == BackEventCompat.EDGE_RIGHT) -1f else 1f, event.touchY - startY)
                }
                if (wasExpanded) showDetails(false) else {
                    // Commit runs the same close-to-tile transition as a swipe down.
                    motion.dragging = false
                    actions.closeMedia()
                }
            } catch (cancelled: CancellationException) {
                if (wasExpanded) showDetails(true) else motion.settleBack(scope, reduceMotion)
            }
        }
        val detailsScroll = remember(media.id, motion, detailsTravelPx) { object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y < 0 && motion.details < 1f) {
                    motion.begin(); val before = motion.details; motion.dragDetails(available.y, detailsTravelPx)
                    return Offset(0f, (before - motion.details) * detailsTravelPx)
                }
                return Offset.Zero
            }
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (available.y > 0) {
                    motion.begin(); val before = motion.details; motion.dragDetails(available.y, detailsTravelPx)
                    return Offset(0f, (before - motion.details) * detailsTravelPx)
                }
                return Offset.Zero
            }
            override suspend fun onPreFling(available: Velocity): Velocity {
                if (motion.details < 1f) { showDetails(detailsOpenAfterRelease(motion.details, available.y)); return available }
                return Velocity.Zero
            }
        } }
        val detailsLabel = stringResource(R.string.details)
        val backLabel = stringResource(R.string.back_to_gallery)
        val viewport: @Composable (Modifier) -> Unit = { viewportModifier ->
            Box(viewportModifier.testTag("viewer-photo-viewport")) {
                HorizontalPager(state = pager, key = { latestItems.getOrNull(it)?.id ?: "removed:$it" },
                    userScrollEnabled = !zoomed && !expanded && !motion.dragging,
                    pageSpacing = ViewerSpec.PageSpacing,
                    // GP keeps one decoded page on either side, so a swipe reveals a sharp neighbour.
                    beyondViewportPageCount = 1,
                    modifier = Modifier.fillMaxSize()
                        .then(pagerDrag).semantics { customActions = listOf(
                            CustomAccessibilityAction(detailsLabel) { showDetails(true); true },
                            CustomAccessibilityAction(backLabel) { actions.closeMedia(); true },
                        ) }.testTag("media-pager")) { page ->
                    val item = latestItems.getOrNull(page) ?: return@HorizontalPager
                    val active = page == pager.settledPage
                    var loading by remember(item.id) { mutableStateOf(false) }
                    var failed by remember(item.id) { mutableStateOf(false) }
                    var retry by remember(item.id) { mutableIntStateOf(0) }
                    LaunchedEffect(item.id) { actions.requestPreview(item.id) }
                    LaunchedEffect(item.id, active, retry) {
                        if (active && item.origin == MediaOrigin.ICLOUD && item.kind != MediaKind.VIDEO) {
                            loading = true; failed = false
                            try { actions.loadViewer(item.id) }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { failed = true }
                            finally { loading = false }
                        }
                    }
                    LaunchedEffect(active) { if (active) {
                        items.getOrNull(page - 1)?.let { actions.requestPreview(it.id) }; items.getOrNull(page + 1)?.let { actions.requestPreview(it.id) }
                    } }
                    val playing = active && (item.kind == MediaKind.VIDEO || (item.id == media.id && playingLive))
                    // Only the current page follows a swipe down or back gesture. Photos take the scale as
                    // layout size (see MediaThumbnail) so the return transition starts from it.
                    Box(Modifier.fillMaxSize().then(if (active) Modifier.offset { pose().translation.round() }
                        .then(if (playing) Modifier.graphicsLayer { pose().scale.let { scaleX = it; scaleY = it } } else Modifier)
                        else Modifier), contentAlignment = Alignment.Center) {
                        if (playing) {
                            VideoPlayer(item.id, playback, Modifier.fillMaxSize(), autoPlay = true,
                                localReference = item.originalReference?.takeIf { item.origin == MediaOrigin.DEVICE },
                                onPlayingChanged = { playingNow ->
                                    // GP: pausing (or the end of the clip) brings the full chrome back.
                                    if (videoPlaying && !playingNow) controls = true
                                    videoPlaying = playingNow
                                }, optionsOpen = videoSpeedSheet,
                                onDismissOptions = { videoSpeedSheet = false }, loopEnabled = videoLoop,
                                showPlaybackControls = !expanded,
                                controlsVisible = controls, onControlsVisibleChange = { controls = it },
                                // Playing a video hides the chrome after a few seconds; a Live Photo's motion, like
                                // GP's motion photos, keeps it so "Show still photo" stays at hand.
                                playbackHidesChrome = item.kind == MediaKind.VIDEO)
                        } else CompositionLocalProvider(LocalViewerPhotoPage provides
                            ViewerPhotoPage(retry = { retry += 1; actions.requestPreview(item.id) }, statusVisible = !(active && (loading || failed)))) {
                            MediaThumbnail(reference = item.linkedDeviceReference ?: item.originalReference ?: item.viewerReference ?: item.previewReference,
                                sourceRevision = item.sourceRevision,
                                fallbackReference = item.previewReference, sharedMediaId = if (active) item.id else null,
                                contentDescription = item.fileName,
                                contentScale = ContentScale.Fit, zoomable = active && !expanded, onTap = { if (!expanded) controls = !controls },
                                onZoomChanged = { if (active) zoomed = it }, sourceSize = IntSize(item.width, item.height),
                                presentationScale = if (active) { { pose().scale } } else { { 1f } },
                                pinchToClose = pinchToClose.takeIf { active && activeScreen },
                                modifier = Modifier.fillMaxSize().testTag("viewer-image-${item.id}"))
                        }
                        // Centred on the photo or its placeholder, like Google Photos' loading ring.
                        if (active && loading) CircularProgressIndicator(Modifier.align(Alignment.Center).size(AlbaIconSize.standard).testTag("viewer-loading"),
                            color = colors.foreground, trackColor = colors.chip, strokeWidth = 2.dp)
                        if (active && failed) FilledTonalButton(onClick = { retry++; actions.requestPreview(item.id) }, modifier = Modifier.align(Alignment.Center).testTag("retry-viewer")) {
                            Text(stringResource(R.string.retry_photo))
                        }
                    }
                }
                val chromeAlpha = Modifier.graphicsLayer { alpha = pose().backdrop }
                val detailsDragging = dragMode == ViewerDrag.DETAILS
                androidx.compose.animation.AnimatedVisibility((chromeOn || expanded) && !detailsDragging,
                    modifier = Modifier.align(Alignment.TopCenter).photoChrome().then(chromeAlpha),
                    enter = fadeIn(chromeFade), exit = fadeOut(chromeFade)) {
                    // Beside the pane the photo keeps its own bar; the pane closes from its own button.
                    if (expanded && !sidePane) ViewerDetailsBackButton(backLabel, { showDetails(false) })
                    else ViewerTopBar(media, backLabel, actions::closeMedia,
                        favoriteEnabled = canEdit && !media.isTrashed && !media.isShared && !pager.isScrollInProgress,
                        onFavorite = {
                            haptics.performHapticFeedback(if (media.isFavorite) HapticFeedbackType.ToggleOff else HapticFeedbackType.ToggleOn)
                            actions.setFavorite(media.id, !media.isFavorite)
                        },
                        onMore = { videoOptions = true },
                        videoOptionsOpen = videoOptions, onDismissVideoOptions = { videoOptions = false },
                        videoLoop = videoLoop, onToggleLoop = { videoLoop = !videoLoop; videoOptions = false },
                        onPlaybackSpeed = { videoOptions = false; videoSpeedSheet = true },
                        onDetails = { videoOptions = false; showDetails(true) },
                        externalUseEnabled = !isWorking && !media.isTrashed,
                        onUseElsewhere = { use -> videoOptions = false; actions.useElsewhere(media, use) })
                }
                androidx.compose.animation.AnimatedVisibility(chromeOn && (!expanded || sidePane) && !detailsDragging,
                    modifier = Modifier.align(Alignment.BottomCenter).photoChrome().then(chromeAlpha),
                    enter = fadeIn(chromeFade), exit = fadeOut(chromeFade)) {
                    ViewerActionBar(
                        media = media, enabled = !isWorking && !pager.isScrollInProgress,
                        canEdit = canEdit,
                        onShare = { actions.share(listOf(media)) },
                        onEdit = { actions.edit(media) },
                        onDetails = { showDetails(true) },
                        onTrash = {
                            if (media.origin == MediaOrigin.DEVICE) actions.trashOnPhone(listOf(media), media.isTrashed)
                            else actions.confirmCloudTrash(listOf(media.id), !media.isTrashed)
                        },
                        onLive = { playingLive = !playingLive }, playingLive = playingLive,
                        canvas = canvasColor,
                        onAddToAlbum = if (media.canJoinAlbum) ({ choosingAlbum = true }) else null,
                    )
                }
            }
        }
        // Everything under Info's pinned title: facts, then the actions.
        val infoBody: @Composable ColumnScope.() -> Unit = {
                        Spacer(Modifier.height(8.dp))
                        PhotoInfoContent(media, accountState, uploadTransfer)
                        if (media.origin == MediaOrigin.DEVICE || media.linkedDeviceReference != null) {
                            Spacer(Modifier.height(16.dp))
                            DetailAction(stringResource(if (media.isTrashed) R.string.restore_photo else R.string.trash_phone_copy), !isWorking,
                                { actions.trashOnPhone(listOf(media), media.isTrashed) }, { Icon(AlbaIcons.DeleteOutline, null) },
                                Modifier.testTag("detail-phone-trash"))
                            Text(stringResource(if (media.isTrashed) R.string.trash_restore_explanation else R.string.trash_phone_explanation), style = MaterialTheme.typography.bodySmall)
                        }
                        Spacer(Modifier.height(24.dp))
                        if (media.origin == MediaOrigin.ICLOUD) {
                            AlbaCard(color = colors.card, contentColor = colors.foreground) {
                                Column {
                                    // iCloud refuses favorites, albums and the trash for a hidden photo; it can only be unhidden.
                                    val inHidden = media.isHidden && !media.isTrashed
                                    if (!media.isShared && !inHidden) {
                                    DetailAction(stringResource(if (media.isFavorite) R.string.unfavorite else R.string.favorite), canEdit && !media.isTrashed,
                                        { actions.setFavorite(media.id, !media.isFavorite) }, { FavoriteIcon(media.isFavorite, null, tint = if (media.isFavorite) AlbaTheme.colors.favorite else MaterialTheme.colorScheme.primary) },
                                        Modifier.testTag("detail-favorite"))
                                    DetailAction(stringResource(R.string.add_to_album), canEdit && !media.isTrashed, { choosingAlbum = true }, { ICloudIcon(R.drawable.icloud_albums) },
                                        Modifier.testTag("detail-add-to-album"))
                                    collections.firstOrNull { it.id == currentAlbumId && it.isUserAlbum }?.let { album ->
                                        if (!media.isTrashed) DetailAction(stringResource(R.string.remove_from_album), canEdit,
                                            { actions.confirmRemoveFromAlbum(album.id, listOf(media.id)) }, { ICloudIcon(R.drawable.icloud_albums) })
                                    }
                                    DetailAction(stringResource(if (media.isTrashed) R.string.restore_from_icloud else R.string.trash_in_icloud), canEdit,
                                        { actions.confirmCloudTrash(listOf(media.id), !media.isTrashed) }, { Icon(AlbaIcons.DeleteOutline, null) },
                                        Modifier.testTag("detail-cloud-trash"))
                                    }
                                    if (!media.isShared && !media.isTrashed) HideAction(media, canEdit, actions)
                                    BurstAction(media, actions) { showDetails(false) }
                                    if (media.isShared) {
                                        DetailAction(stringResource(R.string.shared_discussion), canEdit, { sharedControls = true },
                                            { Icon(AlbaIcons.Info, null) })
                                        Text(stringResource(R.string.shared_copy_notice), Modifier.padding(18.dp))
                                    }
                                    DetailAction(stringResource(if (media.kind == MediaKind.LIVE_PHOTO) R.string.save_photo_and_video_to_gallery else R.string.save_to_phone_gallery),
                                        !isWorking, { actions.saveToGallery(media) }, { Icon(AlbaIcons.PhoneAndroid, null) })
                                    DetailAction(stringResource(R.string.export_original), !isWorking, { actions.exportOriginal(media) },
                                        { Icon(AlbaIcons.Share, null) })
                                    if (media.kind == MediaKind.LIVE_PHOTO) {
                                        LiveVideoActions(media, !isWorking, actions)
                                        DetailAction(stringResource(R.string.export_live_photo_originals_zip), !isWorking,
                                            { actions.exportLivePhoto(media) }, { ICloudIcon(R.drawable.icloud_live_photos) })
                                    }
                                    HorizontalDivider(color = colors.canvas, thickness = 2.dp)
                                    if (media.availability == MediaAvailability.ORIGINAL_CACHED) {
                                        DetailAction(stringResource(R.string.remove_offline_copy), !isWorking, { actions.removeCachedOriginal(media.id) }, { Icon(AlbaIcons.DeleteOutline, null) })
                                    } else {
                                        DetailAction(stringResource(if (isWorking) R.string.downloading_original else R.string.keep_original_offline), !isWorking,
                                            { actions.keepOriginalOffline(media.id) }, {
                                                if (isWorking) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                                                else Icon(AlbaIcons.DownloadForOffline, null)
                                            })
                                    }
                                }
                            }
                            Spacer(Modifier.height(16.dp))
                            if (isDownloadingOriginal) TextButton(onClick = actions::cancelOfflineDownload) { Text(stringResource(R.string.cancel_download)) }
                            Text(stringResource(R.string.offline_copies_live_only_in_alba_s_private_storage_this_action_never_removes_a_photo_),
                                style = MaterialTheme.typography.bodySmall, color = colors.secondary)
                            if (media.kind == MediaKind.LIVE_PHOTO) {
                                Spacer(Modifier.height(12.dp))
                                Text(stringResource(R.string.the_zip_preserves_the_original_still_image_and_motion_clip_your_gallery_may_show_them),
                                    style = MaterialTheme.typography.bodySmall, color = colors.secondary)
                            }
                        } else if (!media.isTrashed && media.kind == MediaKind.PHOTO) {
                            DeviceUploadControls(
                                uploadTransfer = uploadTransfer,
                                demo = accountState == ICloudAccountState.Demo,
                                isSignedIn = (accountState as? ICloudAccountState.SignedIn)?.status == SessionStatus.VERIFIED,
                                isWorking = isWorking,
                                onRequestUpload = { actions.requestUpload(media.id) },
                                onContinuePastUnresolved = { uploadTransfer?.let { actions.continuePastUnresolved(it.id) } },
                                onMoveVerifiedPhotoToTrash = { actions.moveVerifiedPhotoToTrash(media.id) },
                                onOpenAccount = actions::openAccount,
                                onRetry = { uploadTransfer?.let { actions.retryTransfer(it.id) } },
                            )
                        }
                        Spacer(Modifier.height(24.dp))
        }
        // The side pane has no drag handle to pin the title above, so it scrolls with the rest.
        val infoContent: @Composable ColumnScope.() -> Unit = {
            PhotoInfoHeader(media, onClose = { showDetails(false) })
            infoBody()
        }
        if (sidePane) Row(Modifier.fillMaxSize()) {
            // The open pane meets the window's end edge, so the photo's controls need not clear what is there.
            viewport(Modifier.weight(1f).fillMaxHeight()
                .then(if (expanded) Modifier.consumeWindowInsets(ViewerSideInsets.only(WindowInsetsSides.End)) else Modifier))
            if (expanded) InfoSidePane(width = panelSize, contentWidth = paneWidth, colors = colors, content = infoContent)
        } else Column(Modifier.fillMaxSize()) {
            viewport(Modifier.fillMaxWidth().weight(1f))
            if (expanded) Surface(Modifier.fillMaxWidth().height(panelSize).clipToBounds().testTag("photo-details-panel"),
                shape = MaterialTheme.shapes.sheet, color = colors.canvas, contentColor = colors.foreground) {
                Column {
                    Box(Modifier.fillMaxWidth().height(32.dp).then(handleDrag).testTag("details-drag-handle"), contentAlignment = Alignment.Center) {
                        Surface(Modifier.size(32.dp, 4.dp), shape = CircleShape, color = AlbaTheme.colors.sheetHandle) {}
                    }
                    // The date is Info's title. Pinned above the scrolling facts, it can never scroll or clip out of reach.
                    PhotoInfoHeader(media, onClose = { showDetails(false) },
                        modifier = Modifier.then(handleDrag).padding(horizontal = 20.dp))
                    Column(Modifier.fillMaxWidth().weight(1f).nestedScroll(detailsScroll).verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp).windowInsetsPadding(WindowInsets.navigationBarsIgnoringVisibility).testTag("photo-info-scroll"),
                        content = infoBody)
                }
            }
        }
    }
}

/**
 * What can cover the viewer's sides in landscape: a three-button navigation bar or a camera cutout. The photo runs
 * edge to edge beneath them; the controls stay clear. Visibility is ignored so controls do not jump as the bars hide.
 */
private val ViewerSideInsets: WindowInsets
    @Composable get() = WindowInsets.navigationBarsIgnoringVisibility.union(WindowInsets.displayCutout)

/** Hides the status and navigation bars while [hidden]; an edge swipe shows them transiently. Leaving restores them. */
@Composable
private fun ImmersiveSystemBars(hidden: Boolean) {
    val window = LocalActivity.current?.window ?: return
    val view = LocalView.current
    DisposableEffect(window, view, hidden) {
        val controller = WindowCompat.getInsetsController(window, view)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (hidden) controller.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { controller.show(WindowInsetsCompat.Type.systemBars()) }
    }
}

/**
 * Info as a pane beside the photo. It opens to [width] as Info does (by a swipe up, the Info action or back), while its
 * content keeps the full [contentWidth] and slides in from the edge rather than reflowing.
 */
@Composable
private fun InfoSidePane(width: Dp, contentWidth: Dp, colors: ViewerColors, content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxHeight().width(width).clipToBounds().testTag("info-side-pane"), color = colors.canvas, contentColor = colors.foreground) {
        Column(Modifier.wrapContentWidth(Alignment.Start, unbounded = true).width(contentWidth).fillMaxHeight()
            .testTag("photo-details-panel").verticalScroll(rememberScrollState())
            // The pane meets the window's top, end and bottom edges: keep its controls clear of the bars and any cutout.
            .windowInsetsPadding(WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout)
                .only(WindowInsetsSides.Top + WindowInsetsSides.End + WindowInsetsSides.Bottom))
            .padding(start = 20.dp, end = 20.dp, top = 8.dp), content = content)
    }
}

@Composable
private fun ViewerDetailsBackButton(label: String, click: () -> Unit) {
    val colors = viewerColors()
    Box(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.statusBarsIgnoringVisibility)
        .windowInsetsPadding(ViewerSideInsets.only(WindowInsetsSides.Start)).padding(start = 12.dp, top = 12.dp)) {
        Surface(shape = CircleShape, color = colors.canvas, contentColor = colors.foreground, shadowElevation = 4.dp) {
            IconButton(onClick = click, modifier = Modifier.size(48.dp).testTag("details-back")) {
                Icon(AlbaIcons.ArrowBack, label)
            }
        }
    }
}

@Composable
private fun ViewerTopBar(
    media: GalleryMedia,
    backLabel: String,
    onBack: () -> Unit,
    favoriteEnabled: Boolean,
    onFavorite: () -> Unit,
    onMore: () -> Unit,
    videoOptionsOpen: Boolean,
    onDismissVideoOptions: () -> Unit,
    videoLoop: Boolean,
    onToggleLoop: () -> Unit,
    onPlaybackSpeed: () -> Unit,
    onDetails: () -> Unit,
    externalUseEnabled: Boolean,
    onUseElsewhere: (ExternalUse) -> Unit,
) {
    val colors = viewerColors()
    val ink = colors.secondary
    Box(Modifier.fillMaxWidth().background(colors.canvas).windowInsetsPadding(WindowInsets.statusBarsIgnoringVisibility)
        .windowInsetsPadding(ViewerSideInsets.only(WindowInsetsSides.Horizontal)).heightIn(min = 64.dp)) {
        IconButton(onClick = onBack, modifier = Modifier.align(Alignment.CenterStart).padding(start = 4.dp).size(48.dp)
            .testTag("floating-viewer-back")) {
            Icon(AlbaIcons.ArrowBack, backLabel, tint = ink)
        }
        Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(dayMonthLabel(media.capturedAtEpochMillis), color = colors.foreground,
                style = MaterialTheme.typography.viewerTitle)
            Text(timeLabel(media.capturedAtEpochMillis), color = ink,
                style = MaterialTheme.typography.bodyMedium)
            trashDaysLeftLabel(media)?.let { Text(it, color = ink, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.testTag("viewer-trash-days-left")) }
        }
        Row(Modifier.align(Alignment.CenterEnd).padding(end = 4.dp)) {
            if (!media.isShared && !media.isTrashed && !media.isHidden) IconButton(onClick = onFavorite, enabled = favoriteEnabled,
                modifier = Modifier.size(48.dp).testTag("viewer-favorite")) {
                FavoriteIcon(media.isFavorite, stringResource(if (media.isFavorite) R.string.unfavorite else R.string.favorite),
                    tint = if (media.isFavorite) AlbaTheme.colors.favorite else ink)
            }
            Box {
                IconButton(onClick = onMore, modifier = Modifier.size(48.dp).testTag("viewer-more")) {
                    Icon(AlbaIcons.MoreVert, stringResource(R.string.more), tint = ink)
                }
                AlbaMenu(expanded = videoOptionsOpen, onDismissRequest = onDismissVideoOptions,
                    modifier = Modifier.testTag("viewer-more-menu")) {
                    val video = media.kind == MediaKind.VIDEO
                    if (video) {
                        AlbaMenuItem(stringResource(if (videoLoop) R.string.loop_video_on else R.string.loop_video_off),
                            onClick = onToggleLoop, leadingIcon = { Icon(AlbaIcons.Refresh, null) })
                        AlbaMenuItem(stringResource(R.string.playback_speed), onClick = onPlaybackSpeed,
                            leadingIcon = { Icon(AlbaIcons.PlayArrow, null) })
                    } else AlbaMenuItem(stringResource(R.string.details), onClick = onDetails,
                        leadingIcon = { Icon(AlbaIcons.Info, null) }, modifier = Modifier.testTag("viewer-menu-details"))
                    AlbaMenuDivider()
                    // Copies of the original for other apps; an iCloud original downloads first, with progress.
                    val uses = if (video) listOf(ExternalUse.OPEN_WITH, ExternalUse.EDIT_IN) else ExternalUse.entries
                    uses.forEach { use ->
                        AlbaMenuItem(stringResource(use.label), enabled = externalUseEnabled, leadingIcon = { Icon(use.icon, null) },
                            onClick = { onUseElsewhere(use) }, modifier = Modifier.testTag("viewer-use-${use.name.lowercase()}"))
                    }
                }
            }
        }
    }
}

private val ExternalUse.label: Int get() = when (this) {
    ExternalUse.USE_AS -> R.string.viewer_use_as
    ExternalUse.OPEN_WITH -> R.string.viewer_open_with
    ExternalUse.EDIT_IN -> R.string.viewer_edit_in
    ExternalUse.PRINT -> R.string.viewer_print
}

private val ExternalUse.icon: ImageVector get() = when (this) {
    ExternalUse.USE_AS -> AlbaIcons.AccountBox
    ExternalUse.OPEN_WITH -> AlbaIcons.ExitToApp
    ExternalUse.EDIT_IN -> AlbaIcons.Edit
    ExternalUse.PRINT -> AlbaIcons.Print
}

@Composable
private fun ViewerActionBar(
    media: GalleryMedia,
    enabled: Boolean,
    canEdit: Boolean,
    onShare: () -> Unit,
    onEdit: () -> Unit,
    onDetails: () -> Unit,
    onTrash: () -> Unit,
    onLive: () -> Unit,
    playingLive: Boolean,
    canvas: Color,
    onAddToAlbum: (() -> Unit)?,
) {
    // Photos' actions sit on the canvas itself, solid and edged like the top bar: a photo that reaches the bottom edge (a
    // phone screenshot, say) would otherwise show its own icons and text through the labels. The ink follows the canvas,
    // dark on the light one and light on black.
    val viewer = viewerColors()
    val ink = if (canvas.luminance() > .5f) viewer.foreground else viewer.videoOnDark.ink
    Row(Modifier.fillMaxWidth().background(canvas)
        .windowInsetsPadding(WindowInsets.navigationBarsIgnoringVisibility)
        .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)).offset(y = 5.dp).height(76.dp).testTag("viewer-actions"),
        horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        CompositionLocalProvider(LocalContentColor provides ink) {
        ViewerAction(stringResource(R.string.share), enabled, onShare, Modifier.weight(1f).testTag("viewer-share")) {
            Icon(AlbaIcons.Share, null)
        }
        if (media.kind != MediaKind.VIDEO && !media.isTrashed) ViewerAction(stringResource(R.string.viewer_edit), enabled, onEdit, Modifier.weight(1f).testTag("viewer-edit")) {
            Icon(AlbaIcons.Edit, null)
        } else ViewerAction(stringResource(R.string.details), true, onDetails, Modifier.weight(1f)) {
            Icon(AlbaIcons.Info, null)
        }
        // Photos' "Add to": the same album chooser as the details panel, for iCloud photos that can join an album.
        if (onAddToAlbum != null) ViewerAction(stringResource(R.string.viewer_add_to_album), enabled && canEdit, onAddToAlbum,
            Modifier.weight(1f).testTag("viewer-add-to-album"), description = stringResource(R.string.add_to_album)) {
            Icon(AlbaIcons.Add, null)
        }
        if (!media.isShared && !(media.isHidden && !media.isTrashed)) {
            ViewerAction(stringResource(if (media.isTrashed) R.string.restore_photo else R.string.viewer_trash),
                enabled && canEdit, onTrash, Modifier.weight(1f)) {
                Icon(AlbaIcons.DeleteOutline, null)
            }
        } else ViewerAction(stringResource(R.string.details), true, onDetails, Modifier.weight(1f)) {
            Icon(AlbaIcons.Info, null)
        }
        // A switch with a stable name: TalkBack reads "Live Photo, on" while the motion plays.
        if (media.kind == MediaKind.LIVE_PHOTO) ViewerAction(stringResource(R.string.live_photo), true, onLive,
            Modifier.weight(1f).testTag("viewer-live"), checked = playingLive) {
            ICloudIcon(R.drawable.icloud_live_photos, tint = if (playingLive) MaterialTheme.colorScheme.primary else LocalContentColor.current)
        }
        }
    }
}

/** As the details panel offers it: iCloud photos outside shared albums, Hidden and the trash can join an album. */
private val GalleryMedia.canJoinAlbum: Boolean
    get() = origin == MediaOrigin.ICLOUD && !isShared && !(isHidden || isTrashed)

/**
 * One viewer action, as Photos': a 24dp icon over a 14sp label, sharing the row's width evenly. With [checked] it is a
 * switch that keeps its label and reports on or off, rather than a button whose label changes.
 */
@Composable
private fun ViewerAction(label: String, enabled: Boolean, click: () -> Unit, modifier: Modifier = Modifier, description: String = label,
    checked: Boolean? = null, icon: @Composable () -> Unit) {
    val ink = LocalContentColor.current
    val action = if (checked == null) Modifier.clickable(enabled = enabled, role = Role.Button, onClick = click)
        else Modifier.toggleable(checked, enabled = enabled, role = Role.Switch) { click() }
    Column(modifier.then(action)
        .height(76.dp).semantics { contentDescription = description }, horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center) {
        CompositionLocalProvider(LocalContentColor provides if (enabled) ink else ink.copy(alpha = .38f)) {
            Box(Modifier.size(AlbaIconSize.standard), contentAlignment = Alignment.Center) { icon() }
            Spacer(Modifier.height(8.dp))
            Text(label, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun DetailAction(label: String, enabled: Boolean, click: () -> Unit, icon: @Composable () -> Unit, modifier: Modifier = Modifier) {
    val colors = viewerColors()
    CompositionLocalProvider(LocalContentColor provides if (enabled) colors.foreground else colors.disabled) {
        AlbaListRow(label, click, modifier, enabled = enabled, leading = icon, leadingSize = 28.dp, gap = 18.dp,
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp))
    }
}
