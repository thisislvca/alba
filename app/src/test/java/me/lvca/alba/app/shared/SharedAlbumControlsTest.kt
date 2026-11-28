package me.lvca.alba.app.shared

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.lvca.alba.app.R
import me.lvca.alba.app.testing.hideKeyboard
import me.lvca.alba.app.testing.testAlbaActions
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.app.ui.shared.SharedAlbumActivity
import me.lvca.alba.app.ui.shared.SharedAlbumControls
import me.lvca.alba.app.ui.shared.SharedInvitations
import me.lvca.alba.app.ui.shared.SharedPhotoControls
import me.lvca.alba.engine.model.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedAlbumControlsTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun label(id: Int) = context.getString(id)
    private val album = GalleryCollection("shared:test:private:owner:album", "Family test", shared = SharedAlbumInfo(SharedAlbumGeneration.MODERN, SharedAlbumRole.OWNER))
    @Test fun incomingInvitationShowsAlbumAndRequiresExplicitJoin() {
        val invitation = SharedInvitation("invitation:test:legacy:album", "Invited family", SharedAlbumGeneration.LEGACY, true)
        var pending = true; val responses = mutableListOf<Pair<String, Boolean>>()
        compose.setContent { AlbaTheme(darkTheme = false) { SharedInvitations(testAlbaActions(pendingSharedInvitations = { if(pending) listOf(invitation) else emptyList() },
            respondSharedInvitation = { id, accept -> responses += id to accept; pending = false }), {}) } }
        compose.waitUntil { compose.onAllNodesWithText("Invited family").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label(R.string.shared_accept)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.shared_accept_notice)).assertIsDisplayed()
        assertTrue(responses.isEmpty())
        compose.onNodeWithText(label(R.string.shared_confirm)).performClick()
        compose.waitUntil { responses.size == 1 && compose.onAllNodesWithText(label(R.string.shared_no_invitations)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(invitation.id to true, responses.single())
    }

    @Test fun invitationsRequireConfirmationAndShowPendingParticipant() {
        val album = GalleryCollection("shared:test:private:owner:album", "Family test", shared = SharedAlbumInfo(SharedAlbumGeneration.MODERN, SharedAlbumRole.OWNER))
        var state = SharedAlbumManagement(album, listOf(SharedParticipant("owner", "You", SharedAlbumRole.OWNER, isCurrentUser = true)))
        val commands = mutableListOf<SharedCommand>()
        compose.setContent { AlbaTheme(darkTheme = false) { SharedAlbumControls(album, testAlbaActions(sharedManagement = { state }, changeSharedAlbum = { _, c ->
            commands += c
            if(c.action == SharedAction.INVITE) state = state.copy(participants = state.participants + SharedParticipant("guest", c.value, SharedAlbumRole.CONTRIBUTOR, pending = true))
        }), {}) } }
        // The form stays folded under its row until asked for.
        compose.waitUntil { compose.onAllNodesWithTag("shared-invite").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("shared-invite-email").assertDoesNotExist()
        compose.onNodeWithTag("shared-invite").performScrollTo().performClick()
        compose.onNodeWithTag("shared-invite-email").performScrollTo().performTextInput("family@example.com")
        compose.hideKeyboard()
        compose.onNodeWithTag("shared-invite-send").performScrollTo().performClick()
        assertTrue(commands.isEmpty())
        compose.onNodeWithText(label(R.string.shared_confirm_access)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.shared_confirm)).performClick()
        // A contributor needs no role line: the new person reads only as invited, and the form folds away.
        compose.waitUntil { commands.size == 1 && compose.onAllNodesWithText(label(R.string.shared_invited)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("shared-invite-email").assertDoesNotExist()
        compose.onNodeWithText("family@example.com").performScrollTo()
        compose.waitForIdle()
        compose.onNodeWithText("family@example.com").assertIsDisplayed()
    }
    @Test fun viewerCannotEditAlbumAndLeavingNeedsConfirmation() {
        val album = GalleryCollection("shared:test:shared:owner:album", "Read-only", shared = SharedAlbumInfo(SharedAlbumGeneration.MODERN, SharedAlbumRole.VIEWER))
        val commands = mutableListOf<SharedCommand>()
        compose.setContent { AlbaTheme(darkTheme = false) { SharedAlbumControls(album, testAlbaActions(sharedManagement = { SharedAlbumManagement(album, emptyList()) }, changeSharedAlbum = { _, c -> commands += c }), {}) } }
        compose.waitUntil { compose.onAllNodesWithText(label(R.string.shared_leave)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("shared-invite").assertDoesNotExist()
        compose.onNodeWithTag("shared-rename").assertDoesNotExist()
        compose.onNodeWithTag("shared-section-link").assertDoesNotExist()
        compose.onNodeWithText(label(R.string.shared_delete_album)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.shared_leave)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.shared_confirm_leave)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.shared_cancel)).performClick()
        assertTrue(commands.isEmpty())
    }
    @Test fun commentsPostAndFailuresKeepDraftWithoutPretendingSuccess() {
        val album = GalleryCollection("shared:test:private:owner:album", "Family", shared = SharedAlbumInfo(SharedAlbumGeneration.MODERN, SharedAlbumRole.OWNER))
        val media = GalleryMedia(id = album.id + ":photo", fileName = "test.jpg", capturedAtEpochMillis = System.currentTimeMillis(), width = 10, height = 10,
            origin = MediaOrigin.ICLOUD, availability = MediaAvailability.CLOUD_ONLY, previewReference = null, originalReference = null, accentStartArgb = 0L, accentEndArgb = 0L)
        val comments = mutableListOf<SharedComment>(); var fail = true
        compose.setContent { AlbaTheme(darkTheme = false) { SharedPhotoControls(media, testAlbaActions(sharedManagement = { SharedAlbumManagement(album, emptyList()) },
            sharedDiscussion = { SharedDiscussion(comments.toList(), true, SharedAlbumGeneration.MODERN) }, changeSharedAlbum = { _, c ->
                if(fail) error("offline")
                comments += SharedComment("comment", "—", c.value, 1L, true, true)
            }), {}) } }
        compose.waitUntil { compose.onAllNodesWithTag("shared-comment-input").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("shared-comment-input").performScrollTo().performTextInput("Hello from Android")
        compose.hideKeyboard()
        compose.onNodeWithTag("shared-post-comment").performScrollTo().performClick()
        compose.waitUntil { compose.onAllNodesWithText(label(R.string.shared_action_failed)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("shared-comment-input").assertTextContains("Hello from Android")
        assertTrue(comments.isEmpty()); fail = false
        compose.onNodeWithTag("shared-post-comment").performScrollTo().performClick()
        compose.waitUntil { comments.size == 1 }
        compose.onNodeWithText(label(R.string.shared_you)).assertExists()
        compose.onNodeWithTag("shared-comment-input").assertTextContains("")
        compose.onNodeWithText("Hello from Android").performScrollTo().assertIsDisplayed()
    }

    @Test fun denyingExplainsBlockAndUnblockingDoesNotInvite() {
        val person = SharedAccessRequest("guest", "Test requester")
        var state = SharedAlbumManagement(album, emptyList(), requests = listOf(person))
        val changes = mutableListOf<SharedCommand>()
        compose.setContent { MaterialTheme { SharedAlbumControls(album, testAlbaActions(sharedManagement = { state }, changeSharedAlbum = { _, c ->
            changes += c
            state = when (c.action) {
                SharedAction.DENY_REQUEST -> state.copy(requests = emptyList(), blocked = listOf(person))
                SharedAction.UNBLOCK -> state.copy(blocked = emptyList())
                else -> error("Unexpected mutation")
            }
        }), {}) } }
        compose.waitUntil { compose.onAllNodesWithTag("shared-deny-guest").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label(R.string.shared_request_detail)).assertExists()
        compose.onNodeWithTag("shared-deny-guest").performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.shared_confirm_deny)).assertIsDisplayed()
        assertTrue(changes.isEmpty())
        compose.onNodeWithText(label(R.string.shared_confirm)).performClick()
        compose.waitUntil { compose.onAllNodesWithText(label(R.string.shared_unblock)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label(R.string.shared_unblock)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.shared_confirm_unblock)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.shared_confirm)).performClick()
        compose.waitUntil { changes.size == 2 && compose.onAllNodesWithText(label(R.string.shared_unblock)).fetchSemanticsNodes().isEmpty() }
        assertTrue(state.participants.isEmpty())
    }

    @Test fun sharedLinkIsPrefilledWithoutResolvingOrJoiningUntilRequested() {
        val link = "https://photos.icloud.com/shared/album/fixture"
        var resolves = 0; var joins = 0
        compose.setContent { MaterialTheme { SharedInvitations(testAlbaActions(resolveSharedInvitation = {
            resolves++; SharedInvitation("invitation", "Private family", SharedAlbumGeneration.MODERN)
        }, respondSharedInvitation = { _, _ -> joins++ }), dismiss = {}, initialUrl = link) } }
        compose.onNodeWithTag("shared-invitation-link").assertTextContains(link)
        compose.waitForIdle(); assertEquals(0, resolves); assertEquals(0, joins)
        compose.onNodeWithText(label(R.string.shared_invitation_preview)).performScrollTo().performClick()
        compose.waitUntil { compose.onAllNodesWithText("Private family").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label(R.string.shared_accept)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.shared_accept_notice)).assertIsDisplayed(); assertEquals(0, joins)
        compose.onNodeWithText(label(R.string.shared_confirm)).performClick()
        compose.waitUntil { joins == 1 }
    }

    @Test fun activityPaginatesAndPostsToTheWholePost() {
        val one = SharedPost("post:${album.id}:one", "Owner", true, 1790205441441, "First post")
        val two = one.copy(id = "post:${album.id}:two", caption = "Earlier post")
        val requests = mutableListOf<Int>(); val writes = mutableListOf<SharedCommand>(); val comments = mutableListOf<SharedComment>()
        val actions = testAlbaActions(sharedActivity = { _, rank -> requests += rank; if(rank == 0) SharedActivityPage(listOf(one), 1) else SharedActivityPage(listOf(two), null) },
            sharedPostPhotos = { listOf("${album.id}:photo1", "${album.id}:photo2") },
            sharedManagement = { SharedAlbumManagement(album, emptyList()) }, sharedPostDiscussion = { SharedDiscussion(comments.toList(), true, SharedAlbumGeneration.MODERN) },
            changeSharedAlbum = { _, c -> writes += c; comments += SharedComment("comment", "Owner", c.value, 1790205441441, true, true) })
        compose.setContent { MaterialTheme { SharedAlbumActivity(album, emptyList(), actions, {}, {}, {}) } }
        compose.waitUntil { compose.onAllNodesWithText("First post").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label(R.string.shared_load_more)).performScrollTo().performClick()
        compose.waitUntil { compose.onAllNodesWithText("Earlier post").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf(0, 1), requests)
        compose.onAllNodesWithText(label(R.string.shared_post_discussion))[0].performScrollTo().performClick()
        compose.waitUntil { compose.onAllNodesWithTag("shared-comment-input").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("shared-comment-input").performScrollTo().performTextInput("Whole post discussion")
        compose.hideKeyboard()
        compose.onNodeWithTag("shared-post-comment").performScrollTo().performClick()
        compose.waitUntil { writes.size == 1 }
        assertEquals(SharedAction.POST_COMMENT, writes.single().action)
        assertEquals(one.id, writes.single().subject)
        compose.onNodeWithText(label(R.string.shared_save_library)).assertDoesNotExist()
    }

    @Test fun blockingAParticipantNeedsConfirmationAndIsOnlyForNewAlbums() {
        val guest = SharedParticipant("guest", "Guest test", SharedAlbumRole.CONTRIBUTOR)
        var state = SharedAlbumManagement(album, listOf(SharedParticipant("owner", "You", SharedAlbumRole.OWNER, isCurrentUser = true), guest))
        val commands = mutableListOf<SharedCommand>()
        compose.setContent { MaterialTheme { SharedAlbumControls(album, testAlbaActions(sharedManagement = { state }, changeSharedAlbum = { _, c ->
            commands += c; state = state.copy(participants = state.participants - guest, blocked = listOf(SharedAccessRequest("guest-identity", guest.name)))
        }), {}) } }
        // Blocking is in the person's menu, not spelled out under every name.
        compose.waitUntil { compose.onAllNodesWithTag("shared-person-menu-guest").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("shared-block-guest").assertDoesNotExist()
        compose.onNodeWithTag("shared-person-menu-owner").assertDoesNotExist()
        compose.onNodeWithTag("shared-person-menu-guest").performScrollTo().performClick()
        compose.onNodeWithTag("shared-block-guest").performClick()
        compose.onNodeWithText(label(R.string.shared_confirm_block)).assertIsDisplayed()
        assertTrue(commands.isEmpty())
        compose.onNodeWithText(label(R.string.shared_confirm)).performClick()
        compose.waitUntil { compose.onAllNodesWithText(label(R.string.shared_unblock)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(SharedCommand(SharedAction.BLOCK, "guest"), commands.single())
    }

    @Test fun legacyAlbumsOfferNoBlock() {
        val legacy = album.copy(id = "shared:test:legacy:owner:album", shared = SharedAlbumInfo(SharedAlbumGeneration.LEGACY, SharedAlbumRole.OWNER))
        val state = SharedAlbumManagement(legacy, listOf(SharedParticipant("owner", "You", SharedAlbumRole.OWNER, isCurrentUser = true),
            SharedParticipant("guest", "Guest test", SharedAlbumRole.CONTRIBUTOR)))
        compose.setContent { MaterialTheme { SharedAlbumControls(legacy, testAlbaActions(sharedManagement = { state }), {}) } }
        compose.waitUntil { compose.onAllNodesWithText("Guest test").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("shared-person-menu-guest").performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.shared_remove_person)).assertExists()
        compose.onNodeWithText(label(R.string.shared_role_manager)).assertDoesNotExist()
        compose.onNodeWithTag("shared-block-guest").assertDoesNotExist()
    }

    @Test fun controlsAreGroupedAndTheLinkCanBeSharedAndNotificationsToggled() {
        val state = SharedAlbumManagement(album, listOf(SharedParticipant("owner", "You", SharedAlbumRole.OWNER, isCurrentUser = true)),
            publicAccess = true, publicUrl = "https://www.icloud.com/sharedalbum/#test")
        val toggles = mutableListOf<Boolean>()
        compose.setContent { MaterialTheme { SharedAlbumControls(album, testAlbaActions(sharedManagement = { state },
            setSharedActivityNotifications = { toggles += it }), {}) } }
        compose.waitUntil { compose.onAllNodesWithTag("shared-share-link").fetchSemanticsNodes().isNotEmpty() }
        // The sheet body is one column, laid out whole: section order is the order of their positions.
        val sections = listOf("shared-section-people", "shared-section-link", "shared-section-settings").map { tag ->
            compose.onNodeWithTag(tag).fetchSemanticsNode().positionInRoot.y
        }
        assertEquals(sections.sorted(), sections)
        compose.onNodeWithTag("shared-invite").performScrollTo().performClick()
        compose.onNodeWithContentDescription(label(R.string.shared_add_people)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("shared-copy-link").performClick()
        val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
        compose.runOnIdle { assertEquals(state.publicUrl, clipboard.primaryClip?.getItemAt(0)?.text?.toString()) }
        compose.onNodeWithText(label(R.string.shared_activity_notifications)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(false), toggles) }
    }

    @Test fun headerShowsTheAlbumAtAGlanceAndPeopleWithoutRepeatingTheUsualRole() {
        val joined = GalleryCollection("shared:test:shared:owner:album", "Summer test",
            shared = SharedAlbumInfo(SharedAlbumGeneration.MODERN, SharedAlbumRole.CONTRIBUTOR))
        val state = SharedAlbumManagement(joined, listOf(SharedParticipant("owner", "Sam Owner", SharedAlbumRole.OWNER),
            SharedParticipant("me", "Robin Test", SharedAlbumRole.CONTRIBUTOR, isCurrentUser = true),
            SharedParticipant("kai", "Kai Test", SharedAlbumRole.CONTRIBUTOR)))
        compose.setContent { MaterialTheme { SharedAlbumControls(joined, testAlbaActions(sharedManagement = { state }), {},
            preview = me.lvca.alba.app.ui.collections.CollectionPreview(count = 12)) } }
        compose.waitUntil { compose.onAllNodesWithText("Kai Test").fetchSemanticsNodes().isNotEmpty() }
        val counts = context.getString(R.string.label_with_detail, context.resources.getQuantityString(R.plurals.item_count, 12, 12),
            context.resources.getQuantityString(R.plurals.shared_participants, 3, 3))
        compose.onNodeWithTag("shared-header-counts").assertTextEquals(counts)
        compose.onNodeWithText("Summer test").assertIsDisplayed()
        // Without photos to show yet, the header has no empty strip.
        compose.onNodeWithTag("shared-header-mosaic").assertDoesNotExist()
        compose.onNodeWithText(label(R.string.shared_manage)).assertDoesNotExist()
        // Only what sets someone apart gets a line: the owner, and You. Contributors are the norm and say nothing.
        compose.onNodeWithText(label(R.string.shared_person_owner)).assertExists()
        compose.onNodeWithText(label(R.string.shared_you)).assertExists()
        compose.onNodeWithText(label(R.string.shared_person_contributor)).assertDoesNotExist()
        compose.onNodeWithTag("shared-person-menu-kai").assertDoesNotExist()
        compose.onNodeWithTag("shared-share-link").assertDoesNotExist()
        compose.onNodeWithTag("shared-leave").performScrollTo().assertIsDisplayed()
    }

    @Test fun renamingFromTheHeaderNeedsConfirmation() {
        val commands = mutableListOf<SharedCommand>()
        compose.setContent { MaterialTheme { SharedAlbumControls(album, testAlbaActions(sharedManagement = { SharedAlbumManagement(album, emptyList()) },
            changeSharedAlbum = { _, c -> commands += c }), {}) } }
        compose.waitUntil { compose.onAllNodesWithTag("shared-section-people").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("shared-rename").performClick()
        compose.onNodeWithTag("album-name-field").performTextReplacement("Family renamed")
        compose.onNodeWithTag("album-name-save").performClick()
        assertTrue(commands.isEmpty())
        compose.onNodeWithTag("shared-confirm").performClick()
        compose.waitUntil { commands.isNotEmpty() }
        assertEquals(SharedCommand(SharedAction.RENAME, value = "Family renamed"), commands.single())
    }

    @Test fun deletingSaysEveryoneElseLosesTheAlbum() {
        val actions = testAlbaActions(sharedManagement = { SharedAlbumManagement(album, emptyList()) })
        compose.setContent { MaterialTheme { SharedAlbumControls(album, actions, {}) } }
        compose.waitUntil { compose.onAllNodesWithText(label(R.string.shared_delete_album)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label(R.string.shared_delete_album)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.shared_confirm_delete)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.shared_cancel)).performClick()
    }

    @Test fun activityLoadsPreviewsOncePerPageAndShowsMoreCountReactionsAndPostPhotos() {
        val posts = (1..3).map { SharedPost("post:${album.id}:p$it", "Owner", true, 1790205441441, "Post $it") }
        val previewCalls = mutableListOf<List<String>>()
        val photos = (1..6).map { "${album.id}:photo$it" }
        val actions = testAlbaActions(sharedActivity = { _, _ -> SharedActivityPage(posts, null) },
            sharedPostPreviews = { ids -> previewCalls += ids; ids.associateWith { SharedPostPreview(photos.take(4), 6, reactions = 2) } },
            sharedPostPhotos = { photos })
        compose.setContent { MaterialTheme { SharedAlbumActivity(album, emptyList(), actions, {}, {}, {}) } }
        compose.waitUntil { compose.onAllNodesWithTag("shared-post-more", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf(posts.map { it.id }), previewCalls)
        compose.onAllNodesWithTag("shared-post-more", useUnmergedTree = true)[0].assertTextEquals("+2")
        compose.onAllNodesWithText(context.resources.getQuantityString(R.plurals.shared_reactions, 2, 2))[0].assertExists()
        compose.onAllNodesWithText(label(R.string.shared_post_open))[0].performScrollTo().performClick()
        compose.waitUntil { compose.onAllNodesWithTag("shared-post-photos").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(context.resources.getQuantityString(R.plurals.item_count, 6, 6)).assertExists()
    }
}
