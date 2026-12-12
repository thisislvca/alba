package me.lvca.alba.app.ui.transfers

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import me.lvca.alba.app.R
import me.lvca.alba.app.ui.designsystem.AlbaIcons
import me.lvca.alba.app.ui.gallery.MediaThumbnail
import me.lvca.alba.app.ui.viewer.PlaybackReader
import me.lvca.alba.app.ui.viewer.VideoPlayer
import me.lvca.alba.engine.model.TransferView

@Composable
internal fun TransferMediaPreview(transfer: TransferView, reader: PlaybackReader, onDismiss: () -> Unit) {
    val reference = requireNotNull(transfer.previewReference)
    val video = transfer.mimeType?.startsWith("video/") == true
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().testTag("transfer-preview"), color = Color.Black) {
            Box(Modifier.fillMaxSize()) {
                if (video) {
                    VideoPlayer(
                        id = transfer.id.value,
                        reader = reader,
                        modifier = Modifier.fillMaxSize(),
                        autoPlay = true,
                        localReference = reference,
                        playbackHidesChrome = false,
                    )
                } else {
                    MediaThumbnail(
                        reference = reference,
                        contentDescription = transfer.displayName,
                        modifier = Modifier.fillMaxSize().testTag("transfer-preview-image"),
                        contentScale = ContentScale.Fit,
                        zoomable = true,
                        sourceRevision = transfer.id.value,
                        cacheMediaId = transfer.id.value,
                    )
                }
                Row(
                    Modifier.align(Alignment.TopCenter).fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars)
                        .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        transfer.displayName,
                        Modifier.weight(1f),
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(AlbaIcons.Close, stringResource(R.string.close_surface), tint = Color.White)
                    }
                }
            }
        }
    }
}
