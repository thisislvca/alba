package me.lvca.alba.app.ui.shared

import android.content.Intent
import android.provider.ContactsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.lvca.alba.app.R
import me.lvca.alba.app.ui.SharedActions
import me.lvca.alba.app.ui.collections.AlbumNameDialog
import me.lvca.alba.app.ui.collections.CollectionPreview
import me.lvca.alba.app.ui.collections.CoverImage
import me.lvca.alba.app.ui.designsystem.AccountAvatar
import me.lvca.alba.app.ui.designsystem.AlbaBottomSheet
import me.lvca.alba.app.ui.designsystem.AlbaCard
import me.lvca.alba.app.ui.designsystem.AlbaCover
import me.lvca.alba.app.ui.designsystem.AlbaIcons
import me.lvca.alba.app.ui.designsystem.AlbaListDefaults
import me.lvca.alba.app.ui.designsystem.AlbaListGroup
import me.lvca.alba.app.ui.designsystem.AlbaListItem
import me.lvca.alba.app.ui.designsystem.AlbaListRow
import me.lvca.alba.app.ui.designsystem.AlbaLoadState
import me.lvca.alba.app.ui.designsystem.AlbaMenu
import me.lvca.alba.app.ui.designsystem.AlbaMenuDivider
import me.lvca.alba.app.ui.designsystem.AlbaMenuItem
import me.lvca.alba.app.ui.designsystem.AlbaSheetBody
import me.lvca.alba.app.ui.designsystem.AlbaSwitchRow
import me.lvca.alba.app.ui.designsystem.LocalAccountIdentity
import me.lvca.alba.app.ui.designsystem.MonogramAvatar
import me.lvca.alba.app.ui.designsystem.attempt
import me.lvca.alba.app.ui.designsystem.rememberLoadable
import me.lvca.alba.app.ui.designsystem.theme.AlbaSpacing
import me.lvca.alba.app.ui.itemCount
import me.lvca.alba.app.ui.timestampLabel
import me.lvca.alba.app.ui.viewer.reduceGalleryMotion
import me.lvca.alba.engine.model.*
import me.lvca.alba.protocol.fixture.isDemoSharedId

@Composable
internal fun sharedRole(role: SharedAlbumRole): String = stringResource(when (role) {
    SharedAlbumRole.OWNER -> R.string.shared_person_owner
    SharedAlbumRole.MANAGER -> R.string.shared_role_manager
    SharedAlbumRole.CONTRIBUTOR -> R.string.shared_person_contributor
    SharedAlbumRole.COMMENTER -> R.string.shared_role_commenter
    SharedAlbumRole.VIEWER -> R.string.shared_person_viewer
})

/**
 * Manage shared album, laid out to be scanned rather than read: the album at a glance (its name, counts and photos),
 * sharing its link as the one prominent action, the people in it as avatars, its settings as switches, and leaving or
 * deleting it set apart at the end. Each person's own changes (role, removal, blocking) sit in their row's menu.
 * [preview] is the cover and photo count the gallery already has; [requestPreview] fetches a missing cover.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SharedAlbumControls(
    album: GalleryCollection,
    actions: SharedActions,
    dismiss: () -> Unit,
    preview: CollectionPreview? = null,
    retry: Int = 0,
    requestPreview: (String) -> Unit = {},
) {
    val management = rememberLoadable<SharedAlbumManagement?>(album.id, initial = null) { actions.sharedManagement(album.id) }
    val data = management.value
    var busy by remember { mutableStateOf(false) }
    var renaming by rememberSaveable(album.id) { mutableStateOf(false) }
    var inviting by rememberSaveable(album.id) { mutableStateOf(false) }
    var email by rememberSaveable(album.id) { mutableStateOf("") }
    var contactFailed by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<SharedCommand?>(null) }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val context = LocalContext.current
    val shareTitle = stringResource(R.string.share)
    fun shareLink(link: String) {
        runCatching { context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, album.name).putExtra(Intent.EXTRA_TEXT, link), shareTitle)) }
    }
    val contactPicker = rememberContactEmailPicker { picked ->
        contactFailed = picked == null
        if (picked != null) email = picked
    }
    val shown = data?.album ?: album
    val canManage = (shown.shared ?: album.shared)?.canManage == true
    AlbaBottomSheet(onDismissRequest = { if (!busy) dismiss() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), modifier = Modifier.testTag("shared-management")) {
        AlbaSheetBody(heading = {
            SharedAlbumHeader(shown, preview, data?.participants?.size, retry, requestPreview, dismiss, enabled = !busy,
                rename = if (canManage) ({ renaming = true }) else null)
        }, spacing = AlbaSpacing.xl) {
            if (isDemoSharedId(album.id)) Text(stringResource(R.string.demo_shared_notice), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            AlbaLoadState(busy || management.loading, management.failed, stringResource(R.string.shared_action_failed),
                onReload = management::reload, reloadEnabled = !busy)
            data?.let { state ->
                val info = requireNotNull(state.album.shared)
                state.publicUrl?.let { SharedLinkActions(it, busy, ::shareLink) }

                SharedPeople(state, busy, change = { pending = it }, invite = if (!info.canManage) null else ({
                    SharedInviteSegment(inviting, { inviting = !inviting }, email, { email = it; contactFailed = false }, contactFailed, busy,
                        invite = { pending = SharedCommand(SharedAction.INVITE, value = email.trim()) }) {
                        contactFailed = false
                        runCatching { contactPicker.launch(Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Email.CONTENT_URI)) }
                            .onFailure { contactFailed = true }
                    }
                }))
                SharedLinkSettings(state, busy, ::shareLink) { pending = it }

                SharedSettings(state, busy, actions) { pending = it }
                // Leaving or deleting is set apart from everything else, in the error colour.
                val owner = info.role == SharedAlbumRole.OWNER
                SharedLeaveRow(owner, busy) { pending = SharedCommand(if (owner) SharedAction.DELETE_ALBUM else SharedAction.LEAVE) }
            }
        }
    }
    if (renaming) AlbumNameDialog(stringResource(R.string.rename_album), shown.name, dismiss = { renaming = false }) { name ->
        renaming = false
        if (name != shown.name) pending = SharedCommand(SharedAction.RENAME, value = name)
    }
    pending?.let { command -> SharedChangeConfirmation(command,
        target = data?.personName(command.subject),
        cancel = { pending = null }) {
        focus.clearFocus(); pending = null; busy = true; management.failed = false
        scope.launch {
            try {
                management.failed = !attempt {
                    actions.changeSharedAlbum(album.id, command)
                    if (command.action in setOf(SharedAction.DELETE_ALBUM, SharedAction.LEAVE)) dismiss()
                    else {
                        if (command.action == SharedAction.INVITE) { email = ""; inviting = false }
                        management.reload()
                    }
                }
            } finally { busy = false }
        }
    } }
}

/** The name of the participant, requester or declined person with [id], for confirmations. */
private fun SharedAlbumManagement.personName(id: String): String? = participants.firstOrNull { it.id == id }?.name
    ?: requests.firstOrNull { it.id == id }?.name ?: blocked.firstOrNull { it.id == id }?.name

/**
 * Picks an email address from the contacts app, which returns one email row and grants read access to it alone: no
 * contacts permission is needed. [picked] gets the address, or null when the contact has none.
 */
@Composable
private fun rememberContactEmailPicker(picked: (String?) -> Unit) = LocalContext.current.let { context ->
    rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data ?: return@rememberLauncherForActivityResult
        picked(runCatching {
            context.contentResolver.query(uri, arrayOf(ContactsContract.CommonDataKinds.Email.ADDRESS), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()?.trim()?.takeIf { it.isNotBlank() })
    }
}

/** The album's own switches, for a manager, and the activity notifications that apply to every shared album. */
@Composable
private fun SharedSettings(state: SharedAlbumManagement, busy: Boolean, actions: SharedActions, change: (SharedCommand) -> Unit) {
    val info = requireNotNull(state.album.shared)
    AlbaListGroup(Modifier.testTag("shared-section-settings"), title = stringResource(R.string.shared_section_settings)) {
        if (info.canManage && info.generation == SharedAlbumGeneration.LEGACY) {
            AlbaSwitchRow(stringResource(R.string.shared_allow_posts), state.allowContributions,
                { change(SharedCommand(SharedAction.CONTRIBUTIONS, enabled = it)) }, enabled = !busy)
        } else if (info.canManage) {
            AlbaSwitchRow(stringResource(R.string.shared_access_requests), state.allowAccessRequests,
                { change(SharedCommand(SharedAction.ACCESS_REQUESTS, enabled = it)) }, enabled = !busy)
            AlbaSwitchRow(stringResource(R.string.shared_temporary), state.temporary,
                { change(SharedCommand(SharedAction.TEMPORARY, enabled = it)) }, enabled = !busy)
        }
        SharedNotificationsToggle(actions)
    }
}

/** Deleting the album (its owner) or leaving it (anyone else), on its own at the end in the error colour. */
@Composable
private fun SharedLeaveRow(owner: Boolean, busy: Boolean, click: () -> Unit) {
    AlbaListGroup(Modifier.padding(top = AlbaSpacing.sm)) {
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.error) {
            AlbaListRow(stringResource(if (owner) R.string.shared_delete_album else R.string.shared_leave), onClick = click,
                modifier = Modifier.alpha(if (busy) DISABLED_ALPHA else 1f).testTag(if (owner) "shared-delete-album" else "shared-leave"),
                enabled = !busy, leading = { Icon(if (owner) AlbaIcons.DeleteOutline else AlbaIcons.ExitToApp, null) })
        }
    }
}

/**
 * The album at a glance: its name and how many photos and people it has, with rename and close, over a strip of its
 * first photos (the cover first). An album with no photos yet has no strip.
 */
@Composable
private fun SharedAlbumHeader(album: GalleryCollection, preview: CollectionPreview?, people: Int?, retry: Int,
    requestPreview: (String) -> Unit, dismiss: () -> Unit, enabled: Boolean, rename: (() -> Unit)?) {
    Column(Modifier.fillMaxWidth().padding(top = AlbaSpacing.sm).testTag("shared-header"), verticalArrangement = Arrangement.spacedBy(AlbaSpacing.lg)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AlbaSpacing.xxs)) {
                Text(album.name, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() })
                val counts = listOfNotNull(preview?.let { itemCount(it.count) },
                    people?.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.shared_participants, it, it) })
                val line = if (counts.size == 2) stringResource(R.string.label_with_detail, counts[0], counts[1]) else counts.firstOrNull()
                line?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("shared-header-counts")) }
            }
            rename?.let {
                IconButton(onClick = it, enabled = enabled, modifier = Modifier.testTag("shared-rename")) {
                    Icon(AlbaIcons.Edit, stringResource(R.string.rename_album), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            IconButton(onClick = dismiss, enabled = enabled) {
                Icon(AlbaIcons.Close, stringResource(R.string.close_surface), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        val media = preview?.media.orEmpty().let { items ->
            val cover = items.firstOrNull { it.id == album.coverMediaId }
            (listOfNotNull(cover) + items.filter { it.id != cover?.id }).take(MOSAIC_TILES)
        }
        if (media.isNotEmpty()) AlbaCover(Modifier.fillMaxWidth().height(MosaicHeight).testTag("shared-header-mosaic")) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(MosaicGap)) {
                media.forEach { CoverImage(it, retry, requestPreview, Modifier.weight(1f).fillMaxHeight()) }
            }
        }
    }
}

/** Sharing the album's link: the sheet's one prominent action, with copying beside it. */
@Composable
private fun SharedLinkActions(url: String, busy: Boolean, share: (String) -> Unit) {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(COPIED_MILLIS); copied = false } }
    val fade = if (reduceGalleryMotion()) snap<Float>() else tween<Float>(ICON_FADE_MILLIS)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AlbaSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
        Button(onClick = { share(url) }, enabled = !busy, contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
            modifier = Modifier.weight(1f).heightIn(min = ActionHeight).testTag("shared-share-link")) {
            Icon(AlbaIcons.Share, null, Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(stringResource(R.string.shared_share_link))
        }
        FilledTonalIconButton(onClick = { clipboard.setText(AnnotatedString(url)); copied = true }, enabled = !busy,
            modifier = Modifier.size(ActionHeight).testTag("shared-copy-link")) {
            // A check confirms the copy for a moment, then the copy glyph returns.
            Crossfade(copied, animationSpec = fade, label = "copied") { done ->
                Icon(if (done) AlbaIcons.Check else AlbaIcons.ContentCopy, stringResource(R.string.shared_copy_link))
            }
        }
    }
}

/** The invite row, which opens the invitation form under it: an email address typed in or picked from contacts. */
@Composable
private fun SharedInviteSegment(open: Boolean, toggle: () -> Unit, email: String, changeEmail: (String) -> Unit, contactFailed: Boolean,
    busy: Boolean, invite: () -> Unit, pickContact: () -> Unit) {
    AlbaListRow(stringResource(R.string.shared_invite_people), onClick = toggle, modifier = Modifier.testTag("shared-invite"), enabled = !busy,
        leading = {
            Surface(Modifier.size(AvatarSize), shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer) {
                Box(contentAlignment = Alignment.Center) { Icon(AlbaIcons.Add, null) }
            }
        })
    // The form unfolds from its row on a critically damped spring; under reduced motion it only fades.
    val reduce = reduceGalleryMotion()
    val unfold = spring(Spring.DampingRatioNoBouncy, Spring.StiffnessMediumLow, IntSize.VisibilityThreshold)
    AnimatedVisibility(open,
        enter = if (reduce) fadeIn() else fadeIn() + expandVertically(unfold, expandFrom = Alignment.Top),
        exit = if (reduce) fadeOut() else fadeOut() + shrinkVertically(unfold, shrinkTowards = Alignment.Top)) {
        AlbaListItem {
            OutlinedTextField(email, changeEmail, label = { Text(stringResource(R.string.shared_invite_email)) }, enabled = !busy, singleLine = true,
                isError = contactFailed, supportingText = if (contactFailed) ({ Text(stringResource(R.string.shared_contact_failed)) }) else null,
                trailingIcon = {
                    IconButton(onClick = pickContact, enabled = !busy, modifier = Modifier.testTag("shared-add-from-contacts")) {
                        Icon(AlbaIcons.Person, stringResource(R.string.shared_add_people))
                    }
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), modifier = Modifier.fillMaxWidth().testTag("shared-invite-email"))
            Button(onClick = invite, enabled = !busy && email.contains('@'), modifier = Modifier.align(Alignment.End).testTag("shared-invite-send")) {
                Text(stringResource(R.string.shared_invite))
            }
        }
    }
}

/** Access requests, the participants as avatars with names, and declined people. */
@Composable
private fun SharedPeople(state: SharedAlbumManagement, busy: Boolean, change: (SharedCommand) -> Unit, invite: (@Composable () -> Unit)?) {
    val info = requireNotNull(state.album.shared)
    val modern = info.generation == SharedAlbumGeneration.MODERN
    AlbaListGroup(Modifier.testTag("shared-section-people"), title = stringResource(R.string.shared_people)) {
        invite?.invoke()
        if (info.canManage) state.requests.forEach { request ->
            AlbaListRow(request.name, onClick = null, modifier = Modifier.testTag("shared-request-${request.id}"),
                subtitle = stringResource(R.string.shared_request_detail), leading = { MonogramAvatar(request.name, AvatarSize) },
                contentPadding = PersonRowPadding, trailing = {
                    Row(horizontalArrangement = Arrangement.spacedBy(AlbaSpacing.xs)) {
                        IconButton(onClick = { change(SharedCommand(SharedAction.DENY_REQUEST, request.id)) }, enabled = !busy,
                            modifier = Modifier.testTag("shared-deny-${request.id}")) {
                            Icon(AlbaIcons.Close, stringResource(R.string.shared_deny))
                        }
                        FilledTonalIconButton(onClick = { change(SharedCommand(SharedAction.APPROVE_REQUEST, request.id)) }, enabled = !busy,
                            modifier = Modifier.testTag("shared-approve-${request.id}")) {
                            Icon(AlbaIcons.Check, stringResource(R.string.shared_approve))
                        }
                    }
                })
        }
        state.participants.forEach { person -> SharedPersonRow(person, info.canManage, modern, busy, change) }
        if (state.participants.isEmpty() && (!info.canManage || state.requests.isEmpty())) AlbaListItem {
            Text(stringResource(R.string.shared_no_people), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (info.canManage && state.blocked.isNotEmpty()) AlbaListGroup(title = stringResource(R.string.shared_blocked)) {
        state.blocked.forEach { person ->
            AlbaListRow(person.name, onClick = null, leading = { MonogramAvatar(person.name, AvatarSize, Modifier.alpha(PENDING_ALPHA)) },
                contentPadding = PersonRowPadding, trailing = {
                    TextButton(onClick = { change(SharedCommand(SharedAction.UNBLOCK, person.id)) }, enabled = !busy) {
                        Text(stringResource(R.string.shared_unblock))
                    }
                })
        }
    }
}

/**
 * One person: their avatar and name, with a short line only when it says something (You, a role other than the usual
 * contributor, a pending invitation). A manager changes someone's role, removes or blocks them from the row's menu.
 */
@Composable
private fun SharedPersonRow(person: SharedParticipant, canManage: Boolean, modern: Boolean, busy: Boolean, change: (SharedCommand) -> Unit) {
    val details = listOfNotNull(
        stringResource(R.string.shared_you).takeIf { person.isCurrentUser },
        sharedRole(person.role).takeIf { person.role != SharedAlbumRole.CONTRIBUTOR },
        stringResource(R.string.shared_invited).takeIf { person.pending },
    )
    var detail: String? = details.firstOrNull()
    details.drop(1).forEach { next -> detail = stringResource(R.string.label_with_detail, detail.orEmpty(), next) }
    val manageable = canManage && person.role != SharedAlbumRole.OWNER && !person.isCurrentUser
    AlbaListRow(person.name, onClick = null, modifier = Modifier.testTag("shared-person-${person.id}"), subtitle = detail,
        contentPadding = if (manageable) ActionRowPadding else PersonRowPadding,
        leading = {
            val faded = Modifier.alpha(if (person.pending) PENDING_ALPHA else 1f)
            if (person.isCurrentUser) {
                val account = LocalAccountIdentity.current
                AccountAvatar(account.photo, account.name ?: person.name, AvatarSize, faded)
            } else MonogramAvatar(person.name, AvatarSize, faded)
        },
        trailing = if (!manageable) null else ({ SharedPersonMenu(person, modern, busy, change) }))
}

@Composable
private fun SharedPersonMenu(person: SharedParticipant, modern: Boolean, busy: Boolean, change: (SharedCommand) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, enabled = !busy, modifier = Modifier.testTag("shared-person-menu-${person.id}")) {
            Icon(AlbaIcons.MoreVert, stringResource(R.string.shared_person_options, person.name), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        AlbaMenu(expanded = open, onDismissRequest = { open = false }) {
            if (modern) {
                listOf("contributor" to SharedAlbumRole.CONTRIBUTOR, "commenter" to SharedAlbumRole.COMMENTER, "manager" to SharedAlbumRole.MANAGER)
                    .forEach { (wire, role) ->
                        val current = person.role == role
                        AlbaMenuItem(sharedRole(role), onClick = { open = false; change(SharedCommand(SharedAction.ROLE, person.id, wire)) },
                            enabled = !current, trailingIcon = if (current) ({ Icon(AlbaIcons.Check, null) }) else null)
                    }
                AlbaMenuDivider()
            }
            AlbaMenuItem(stringResource(R.string.shared_remove_person),
                onClick = { open = false; change(SharedCommand(SharedAction.REMOVE_PARTICIPANT, person.id)) },
                modifier = Modifier.testTag("shared-remove-${person.id}"))
            // Blocking needs an Apple identity, so it is offered once the person has joined.
            if (modern && !person.pending) AlbaMenuItem(stringResource(R.string.shared_block),
                onClick = { open = false; change(SharedCommand(SharedAction.BLOCK, person.id)) }, modifier = Modifier.testTag("shared-block-${person.id}"))
        }
    }
}

/** A manager's link settings: whether anyone with the link can open the album, and one-time invitation links. */
@Composable
private fun SharedLinkSettings(state: SharedAlbumManagement, busy: Boolean, share: (String) -> Unit, change: (SharedCommand) -> Unit) {
    val info = requireNotNull(state.album.shared)
    if (!info.canManage) return
    val clipboard = LocalClipboardManager.current
    AlbaListGroup(Modifier.testTag("shared-section-link"), title = stringResource(R.string.shared_section_link)) {
        AlbaSwitchRow(stringResource(R.string.shared_public), state.publicAccess, { change(SharedCommand(SharedAction.PUBLIC_ACCESS, enabled = it)) },
            enabled = !busy)
        if (info.generation != SharedAlbumGeneration.MODERN || state.publicAccess) return@AlbaListGroup
        state.invitationLinks.forEachIndexed { index, link ->
            AlbaListRow(stringResource(R.string.shared_share_invite_link, index + 1), onClick = { share(link) }, enabled = !busy,
                leading = { Icon(AlbaIcons.Share, null) }, contentPadding = ActionRowPadding, trailing = {
                    IconButton(onClick = { clipboard.setText(AnnotatedString(link)) }, enabled = !busy) {
                        Icon(AlbaIcons.ContentCopy, stringResource(R.string.shared_copy_invite_link, index + 1))
                    }
                })
        }
        AlbaListRow(stringResource(R.string.shared_create_link), onClick = { change(SharedCommand(SharedAction.CREATE_INVITE_LINK)) },
            modifier = Modifier.testTag("shared-create-link"), enabled = !busy, leading = { Icon(AlbaIcons.Add, null) })
        if (state.invitationLinks.isNotEmpty()) AlbaListRow(stringResource(R.string.shared_revoke_links),
            onClick = { change(SharedCommand(SharedAction.REVOKE_INVITE_LINKS)) }, enabled = !busy, leading = { Icon(AlbaIcons.DeleteOutline, null) })
    }
}

/**
 * The switch for Shared Album activity notifications, which applies to every shared album. While Android doesn't allow
 * Alba's notifications the switch shows off, and a line under it offers Android's settings.
 */
@Composable
internal fun SharedNotificationsToggle(actions: SharedActions) {
    val enabled = LocalSharedActivity.current.notificationsEnabled
    val access = LocalNotificationAccess.current
    Column(Modifier.fillMaxWidth().testTag("shared-notifications"), verticalArrangement = Arrangement.spacedBy(AlbaListDefaults.SegmentGap)) {
        AlbaSwitchRow(stringResource(R.string.shared_activity_notifications), enabled && access.granted, { on ->
            if (!on) actions.setSharedActivityNotifications(false)
            else if (access.granted) actions.setSharedActivityNotifications(true)
            else { actions.sharedNotificationsAsked(); access.request() }
        }, subtitle = stringResource(R.string.shared_activity_notifications_detail))
        if (!access.granted) AlbaListItem(contentPadding = PaddingValues(start = AlbaListDefaults.Padding, end = AlbaSpacing.xs,
            top = AlbaSpacing.xs, bottom = AlbaSpacing.xs)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.shared_notifications_off_in_android), Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = access.openSettings, modifier = Modifier.testTag("shared-allow-notifications")) {
                    Text(stringResource(R.string.shared_allow_notifications))
                }
            }
        }
    }
}

private val MosaicHeight = 120.dp
private val MosaicGap = 2.dp
private const val MOSAIC_TILES = 3
private val AvatarSize = 40.dp
private val ActionHeight = 48.dp
private val PersonRowPadding = PaddingValues(horizontal = AlbaSpacing.lg, vertical = 10.dp)

/** A row ending in an icon button keeps the button's own padding at its end. */
private val ActionRowPadding = PaddingValues(start = AlbaSpacing.lg, end = AlbaSpacing.xs, top = 10.dp, bottom = 10.dp)
private const val PENDING_ALPHA = .55f
private const val DISABLED_ALPHA = .38f
private const val COPIED_MILLIS = 1_500L
private const val ICON_FADE_MILLIS = 150

@Composable
internal fun SharedPhotoControls(media: GalleryMedia, actions: SharedActions, dismiss: () -> Unit) =
    SharedDiscussionControls(media.id, media.fileName, false, actions, dismiss)

@Composable
internal fun SharedAssetDiscussion(id: String, title: String, actions: SharedActions, dismiss: () -> Unit) =
    SharedDiscussionControls(id, title, false, actions, dismiss)

@Composable
internal fun SharedPostControls(post: SharedPost, actions: SharedActions, dismiss: () -> Unit) =
    SharedDiscussionControls(post.id, post.caption.ifBlank { stringResource(R.string.shared_post_items) }, true, actions, dismiss)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SharedDiscussionControls(id: String, title: String, post: Boolean, actions: SharedActions, dismiss: () -> Unit) {
    val album = id.removePrefix("post:").substringBeforeLast(':')
    var management by remember(id) { mutableStateOf<SharedAlbumManagement?>(null) }
    val thread = rememberLoadable<SharedDiscussion?>(id, initial = null) {
        (if (post) actions.sharedPostDiscussion(id) else actions.sharedDiscussion(id)).also { management = actions.sharedManagement(album) }
    }
    val discussion = thread.value
    var text by rememberSaveable(id) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<SharedCommand?>(null) }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    fun perform(command: SharedCommand) {
        if (busy) return
        focus.clearFocus(); busy = true; thread.failed = false
        scope.launch {
            try {
                thread.failed = !attempt {
                    actions.changeSharedAlbum(album, command)
                    if (command.action == SharedAction.REMOVE_MEDIA) dismiss()
                    else { if (command.action in setOf(SharedAction.COMMENT, SharedAction.POST_COMMENT)) text = ""; thread.reload() }
                }
            } finally { busy = false }
        }
    }
    AlbaBottomSheet(onDismissRequest = { if (!busy) dismiss() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), modifier = Modifier.testTag("shared-discussion")) {
        AlbaSheetBody(stringResource(R.string.shared_discussion), dismiss, subtitle = title, dismissEnabled = !busy) {
            AlbaLoadState(busy || thread.loading, thread.failed, stringResource(R.string.shared_action_failed),
                onReload = thread::reload, reloadEnabled = !busy)
            discussion?.let { thread ->
                if (thread.canComment) {
                    val emojis = if (thread.generation == SharedAlbumGeneration.LEGACY) listOf("👍") else listOf("👍", "❤️", "😍", "🎉", "🔥", "😂")
                    FlowRow(Modifier.fillMaxWidth()) {
                        emojis.forEach { emoji ->
                            val selected = thread.comments.any { it.reaction && it.isMine && it.text == emoji }
                            FilterChip(selected, { perform(SharedCommand(if (post) SharedAction.POST_REACTION else SharedAction.REACTION, id, if (selected) "" else emoji)) }, label = { Text(emoji) }, enabled = !busy)
                        }
                    }
                    OutlinedTextField(text, { text = it.take(1000) }, label = { Text(stringResource(R.string.shared_add_comment)) }, enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("shared-comment-input"))
                    Button(onClick = { perform(SharedCommand(if (post) SharedAction.POST_COMMENT else SharedAction.COMMENT, id, text.trim())) }, enabled = !busy && text.isNotBlank(), modifier = Modifier.testTag("shared-post-comment")) { Text(stringResource(R.string.shared_post)) }
                }
                if (thread.comments.isEmpty()) Text(stringResource(R.string.shared_no_comments))
                thread.comments.forEach { comment ->
                    AlbaCard(contentPadding = PaddingValues(14.dp)) {
                        Column {
                            Text(if (comment.isMine) stringResource(R.string.shared_you) else comment.author, style = MaterialTheme.typography.labelLarge)
                            if (comment.timestamp > 0) Text(timestampLabel(comment.timestamp), style = MaterialTheme.typography.labelSmall)
                            Text(comment.text)
                            if (comment.canDelete) TextButton(onClick = { pending = SharedCommand(if (post) SharedAction.POST_DELETE_COMMENT else SharedAction.DELETE_COMMENT, id, comment.id) }, enabled = !busy) { Text(stringResource(R.string.shared_delete_comment)) }
                        }
                    }
                }
                if (!post) {
                HorizontalDivider()
                OutlinedButton(onClick = { pending = SharedCommand(SharedAction.SAVE_TO_LIBRARY, id) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.shared_save_library)) }
                if (management?.album?.shared?.canManage == true) {
                    if (thread.generation == SharedAlbumGeneration.MODERN) TextButton(onClick = { pending = SharedCommand(SharedAction.COVER, id) }, enabled = !busy) { Text(stringResource(R.string.shared_cover)) }
                }
                if (thread.canRemovePhoto) TextButton(onClick = { pending = SharedCommand(SharedAction.REMOVE_MEDIA, id) }, enabled = !busy) { Text(stringResource(R.string.shared_remove_photo), color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
    pending?.let { command -> SharedChangeConfirmation(command, cancel = { pending = null }) { pending = null; perform(command) } }
}

@Composable
private fun SharedChangeConfirmation(command: SharedCommand, target: String? = null, cancel: () -> Unit, confirm: () -> Unit) {
    val message = when (command.action) {
        SharedAction.CREATE_INVITE_LINK -> R.string.shared_confirm_invite_link
        SharedAction.REVOKE_INVITE_LINKS -> R.string.shared_confirm_revoke_links
        SharedAction.DELETE_ALBUM -> R.string.shared_confirm_delete
        SharedAction.LEAVE -> R.string.shared_confirm_leave
        SharedAction.REMOVE_MEDIA -> R.string.shared_confirm_remove
        SharedAction.DENY_REQUEST -> R.string.shared_confirm_deny
        SharedAction.UNBLOCK -> R.string.shared_confirm_unblock
        SharedAction.BLOCK -> R.string.shared_confirm_block
        SharedAction.APPROVE_REQUEST, SharedAction.INVITE, SharedAction.ROLE, SharedAction.PUBLIC_ACCESS, SharedAction.ACCESS_REQUESTS, SharedAction.CONTRIBUTIONS -> R.string.shared_confirm_access
        SharedAction.TEMPORARY -> if (command.enabled) R.string.shared_confirm_expire else R.string.shared_confirm_change
        SharedAction.SAVE_TO_LIBRARY -> R.string.shared_confirm_save
        else -> R.string.shared_confirm_change
    }
    AlertDialog(onDismissRequest = cancel, title = { Text(stringResource(R.string.shared_confirm_title)) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(AlbaSpacing.md)) {
            Text(stringResource(message))
            val actionLabel = when (command.action) {
                SharedAction.INVITE -> R.string.shared_invite
                SharedAction.APPROVE_REQUEST -> R.string.shared_approve
                SharedAction.DENY_REQUEST -> R.string.shared_deny
                SharedAction.REMOVE_PARTICIPANT -> R.string.shared_remove_person
                SharedAction.BLOCK -> R.string.shared_block
                SharedAction.DELETE_ALBUM -> R.string.shared_delete_album
                SharedAction.PUBLIC_ACCESS -> R.string.shared_public
                SharedAction.ACCESS_REQUESTS -> R.string.shared_access_requests
                SharedAction.CONTRIBUTIONS -> R.string.shared_allow_posts
                SharedAction.TEMPORARY -> R.string.shared_temporary
                SharedAction.DELETE_COMMENT -> R.string.shared_delete_comment
                SharedAction.COVER -> R.string.shared_cover
                else -> null
            }
            actionLabel?.let { Text(stringResource(it), style = MaterialTheme.typography.titleMedium) }
            target?.let { Text(it) }
            if (command.action == SharedAction.ROLE) Text(sharedRole(when(command.value) {
                "manager" -> SharedAlbumRole.MANAGER
                "commenter" -> SharedAlbumRole.COMMENTER
                else -> SharedAlbumRole.CONTRIBUTOR
            }))
            if (command.action in setOf(SharedAction.PUBLIC_ACCESS, SharedAction.ACCESS_REQUESTS, SharedAction.CONTRIBUTIONS, SharedAction.TEMPORARY)) {
                Text(stringResource(if(command.enabled) R.string.shared_turn_on else R.string.shared_turn_off))
            }
            if (command.action == SharedAction.PUBLIC_ACCESS && command.enabled) Text(stringResource(R.string.shared_public_warning))
            if (command.value.isNotBlank() && command.action in setOf(SharedAction.INVITE, SharedAction.RENAME)) Text(command.value)
        }
    }, confirmButton = { TextButton(onClick = confirm, modifier = Modifier.testTag("shared-confirm")) {
        val destructive = command.action in setOf(SharedAction.DELETE_ALBUM, SharedAction.BLOCK, SharedAction.REMOVE_MEDIA)
        Text(stringResource(R.string.shared_confirm), color = if (destructive) MaterialTheme.colorScheme.error else Color.Unspecified)
    } }, dismissButton = { TextButton(onClick = cancel) { Text(stringResource(R.string.shared_cancel)) } })
}
