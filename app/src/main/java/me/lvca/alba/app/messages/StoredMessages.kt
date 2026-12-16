package me.lvca.alba.app.messages

import me.lvca.alba.app.R
import me.lvca.alba.engine.model.StoredMessage

/** Read both stable codes and pre-code journals without rewriting queued work. */
internal fun localizedStoredMessage(message: String?, fallback: Int = R.string.operation_needs_attention): UiMessage =
    UiMessage(StoredMessage.decode(message)?.let(::storedMessageResource) ?: fallback)

/**
 * The string for [message]. The mapping is split in two only to keep each function short; StoredMessageTest checks
 * that every entry has a string.
 */
internal fun storedMessageResource(message: StoredMessage): Int =
    firstMessageResources(message) ?: secondMessageResources(message) ?: error("No string for stored message $message")

private fun firstMessageResources(message: StoredMessage): Int? = when (message) {
    StoredMessage.PHONE_STORAGE_LOW -> R.string.phone_storage_low
    StoredMessage.CHECK_PHONE_GALLERY_BEFORE_RETRY -> R.string.check_phone_gallery_before_retry
    StoredMessage.AUTOMATIC_BACKUP_IS_OFF -> R.string.message_automatic_backup_is_off
    StoredMessage.BACKUP_PAUSED_ALLOW_FULL_PHOTO_AND_MEDIA_LOCATION_ACCESS -> R.string.message_backup_paused_allow_full_photo_and_media_location_access
    StoredMessage.BACKUP_PAUSED_WAITING_FOR_AN_UNMETERED_NETWORK -> R.string.message_backup_paused_waiting_for_an_unmetered_network
    StoredMessage.NEW_CAMERA_JPEGS_WILL_BACK_UP_AUTOMATICALLY -> R.string.message_new_camera_jpegs_will_back_up_automatically
    StoredMessage.UNKNOWN_DEVICE_PHOTO -> R.string.message_unknown_device_photo
    StoredMessage.ONLY_PHOTOS_ON_THIS_PHONE_CAN_BE_UPLOADED -> R.string.message_only_photos_on_this_phone_can_be_uploaded
    StoredMessage.THIS_PHOTO_IS_NO_LONGER_AVAILABLE_ON_THE_PHONE -> R.string.message_this_photo_is_no_longer_available_on_the_phone
    StoredMessage.THIS_BACKUP_SETUP_HAS_EXPIRED_START_AGAIN -> R.string.message_this_backup_setup_has_expired_start_again
    StoredMessage.SIGN_IN_TO_ICLOUD_BEFORE_ENABLING_AUTOMATIC_BACKUP -> R.string.message_sign_in_to_icloud_before_enabling_automatic_backup
    StoredMessage.THE_DESTINATION_ACCOUNT_CHANGED_START_BACKUP_SETUP_AGAIN -> R.string.message_the_destination_account_changed_start_backup_setup_again
    StoredMessage.THIS_BACKUP_SETUP_IS_NO_LONGER_ACTIVE -> R.string.message_this_backup_setup_is_no_longer_active
    StoredMessage.BACKUP_SETUP_EXPIRED -> R.string.message_backup_setup_expired
    StoredMessage.ACCEPT_THE_BACKUP_DISCLOSURE_FIRST -> R.string.message_accept_the_backup_disclosure_first
    StoredMessage.AUTOMATIC_BACKUP_NEEDS_FULL_PHOTO_ACCESS_AND_PRECISE_MEDIA_LOCATION_ACCESS -> R.string.message_automatic_backup_needs_full_photo_access_and_precise_media_location_access
    StoredMessage.THE_ACCOUNT_CHANGED_WHILE_BACKUP_WAS_BEING_ENABLED -> R.string.message_the_account_changed_while_backup_was_being_enabled
    StoredMessage.THIS_BACKUP_SETUP_WAS_ALREADY_COMPLETED -> R.string.message_this_backup_setup_was_already_completed
    StoredMessage.AUTOMATIC_JPEG_BACKUP_IS_ON -> R.string.message_automatic_jpeg_backup_is_on
    StoredMessage.SELECT_AT_LEAST_ONE_VERIFIED_PHOTO -> R.string.message_select_at_least_one_verified_photo
    StoredMessage.THIS_PHOTO_DOES_NOT_HAVE_A_CURRENT_EXACT_ICLOUD_PROOF -> R.string.message_this_photo_does_not_have_a_current_exact_icloud_proof
    StoredMessage.THE_LOCAL_PROOF_SOURCE_IS_UNAVAILABLE -> R.string.message_the_local_proof_source_is_unavailable
    StoredMessage.THE_ICLOUD_RECORD_PROOF_IS_UNAVAILABLE -> R.string.message_the_icloud_record_proof_is_unavailable
    StoredMessage.THE_CURRENT_LOCAL_AND_ICLOUD_ORIGINALS_NO_LONGER_MATCH -> R.string.message_the_current_local_and_icloud_originals_no_longer_match
    StoredMessage.THE_ACCOUNT_CHANGED_DURING_THE_FINAL_ICLOUD_CHECK -> R.string.message_the_account_changed_during_the_final_icloud_check
    StoredMessage.TRASH_PROPOSAL_EXPIRED -> R.string.message_trash_proposal_expired
    StoredMessage.TRASH_PROPOSAL_HAS_NO_PHOTOS -> R.string.message_trash_proposal_has_no_photos
    StoredMessage.THE_ICLOUD_ACCOUNT_CHANGED_BEFORE_ANDROID_CONSENT -> R.string.message_the_icloud_account_changed_before_android_consent
    StoredMessage.THE_ACCOUNT_CHANGED_BEFORE_ANDROID_CONSENT -> R.string.message_the_account_changed_before_android_consent
    StoredMessage.THIS_TRASH_REQUEST_WAS_ALREADY_USED -> R.string.message_this_trash_request_was_already_used
    StoredMessage.THIS_ANDROID_TRASH_RESULT_IS_NO_LONGER_ACTIVE -> R.string.message_this_android_trash_result_is_no_longer_active
    StoredMessage.A_SYSTEM_TRASH_REQUEST_MAY_STILL_EXECUTE_FINISH_THE_ANDROID_DIALOG_OR_RESTART_YOUR_DEVICE_AND_R -> R.string.message_a_system_trash_request_may_still_execute_finish_the_android_dialog_or_restart_your_device_and_r
    StoredMessage.THE_ICLOUD_ACCOUNT_CHANGED_BEFORE_UPLOAD_SELECT_THIS_PHOTO_AGAIN_FOR_THE_NEW_ACCOUNT -> R.string.message_the_icloud_account_changed_before_upload_select_this_photo_again_for_the_new_account
    StoredMessage.SIGN_IN_TO_ICLOUD_BEFORE_UPLOADING -> R.string.message_sign_in_to_icloud_before_uploading
    StoredMessage.THE_ICLOUD_ACCOUNT_CHANGED_WHILE_STAGING_THIS_PHOTO -> R.string.message_the_icloud_account_changed_while_staging_this_photo
    StoredMessage.AUTOMATIC_BACKUP_PERMISSION_OR_CONSENT_CHANGED -> R.string.message_automatic_backup_permission_or_consent_changed
    StoredMessage.THESE_EXACT_BYTES_ARE_ALREADY_QUEUED_OR_VERIFIED_IN_ICLOUD -> R.string.message_these_exact_bytes_are_already_queued_or_verified_in_icloud
    StoredMessage.A_PREVIOUS_UPLOAD_OF_THESE_BYTES_IS_UNRESOLVED_AND_WILL_NOT_BE_REPEATED -> R.string.message_a_previous_upload_of_these_bytes_is_unresolved_and_will_not_be_repeated
    StoredMessage.WAITING_TO_UPLOAD -> R.string.message_waiting_to_upload
    StoredMessage.THE_STAGED_ORIGINAL_CHANGED_OR_IS_MISSING_SELECT_THE_PHOTO_AGAIN -> R.string.message_the_staged_original_changed_or_is_missing_select_the_photo_again
    StoredMessage.COULD_NOT_READ_THE_ICLOUD_CHANGE_CURSOR -> R.string.message_could_not_read_the_icloud_change_cursor
    StoredMessage.COULD_NOT_PREPARE_THE_ICLOUD_UPLOAD -> R.string.message_could_not_prepare_the_icloud_upload
    StoredMessage.WAITING_FOR_UPLOAD_AUTHORIZATION_AND_AN_ELIGIBLE_NETWORK -> R.string.message_waiting_for_upload_authorization_and_an_eligible_network
    StoredMessage.THE_ACCOUNT_CHANGED_BEFORE_UPLOAD -> R.string.message_the_account_changed_before_upload
    StoredMessage.THE_STAGED_SOURCE_NO_LONGER_HAS_WRITE_AUTHORITY -> R.string.message_the_staged_source_no_longer_has_write_authority
    StoredMessage.THIS_UPLOAD_IS_SUPPRESSED_BECAUSE_AN_EARLIER_OUTCOME_IS_UNRESOLVED -> R.string.message_this_upload_is_suppressed_because_an_earlier_outcome_is_unresolved
    StoredMessage.ANOTHER_UPLOAD_IS_UNRESOLVED -> R.string.message_another_upload_is_unresolved
    StoredMessage.COULD_NOT_CHECK_ICLOUD_YET_THE_UPLOAD_WILL_NOT_BE_REPEATED -> R.string.message_could_not_check_icloud_yet_the_upload_will_not_be_repeated
    StoredMessage.COULD_NOT_VERIFY_AN_ICLOUD_CANDIDATE_YET_THE_UPLOAD_WILL_NOT_BE_REPEATED -> R.string.message_could_not_verify_an_icloud_candidate_yet_the_upload_will_not_be_repeated
    StoredMessage.ICLOUD_RETURNED_AN_INCOMPLETE_CHANGE_PAGE_THE_UPLOAD_WILL_NOT_BE_REPEATED -> R.string.message_icloud_returned_an_incomplete_change_page_the_upload_will_not_be_repeated
    StoredMessage.MORE_THAN_ONE_EXACT_ICLOUD_COPY_MATCHED_ALBA_WILL_NOT_UPLOAD_AGAIN -> R.string.message_more_than_one_exact_icloud_copy_matched_alba_will_not_upload_again
    StoredMessage.NO_EXACT_ICLOUD_COPY_WAS_OBSERVED_BEFORE_THE_CHECK_DEADLINE_ALBA_WILL_NOT_UPLOAD_AGAIN -> R.string.message_no_exact_icloud_copy_was_observed_before_the_check_deadline_alba_will_not_upload_again
    StoredMessage.STILL_CHECKING_ICLOUD_THE_UPLOAD_WILL_NOT_BE_REPEATED -> R.string.message_still_checking_icloud_the_upload_will_not_be_repeated
    StoredMessage.AUTOMATIC_BACKUP_WAS_DISABLED_BEFORE_THIS_UPLOAD_STARTED -> R.string.message_automatic_backup_was_disabled_before_this_upload_started
    StoredMessage.A_SYSTEM_TRASH_REQUEST_MAY_STILL_EXECUTE_FOR_THE_PREVIOUS_ICLOUD_ACCOUNT -> R.string.message_a_system_trash_request_may_still_execute_for_the_previous_icloud_account
    StoredMessage.THE_AUTHENTICATED_ICLOUD_SESSION_CHANGED_BEFORE_UPLOAD_SELECT_THIS_PHOTO_AGAIN -> R.string.message_the_authenticated_icloud_session_changed_before_upload_select_this_photo_again
    StoredMessage.ACCOUNT_OPERATION_CANCELED_THE_REMAINING_BATCH -> R.string.message_account_operation_canceled_the_remaining_batch
    StoredMessage.ACCOUNT_CHANGED -> R.string.message_account_changed
    StoredMessage.CHECK_THE_UPLOAD_QUEUE_BEFORE_SELECTING_THIS_ITEM_AGAIN -> R.string.message_check_the_upload_queue_before_selecting_this_item_again
    else -> null
}

private fun secondMessageResources(message: StoredMessage): Int? = when (message) {
    StoredMessage.QUEUED -> R.string.message_queued
    StoredMessage.COULD_NOT_STAGE_THIS_JPEG_CHECK_FILE_ACCESS_AND_THE_UPLOAD_QUEUE -> R.string.message_could_not_stage_this_jpeg_check_file_access_and_the_upload_queue
    StoredMessage.COULD_NOT_COMPLETE_THIS_ITEM -> R.string.message_could_not_complete_this_item
    StoredMessage.RECONNECT_TO_ICLOUD_TO_CHECK_STORAGE_SAVED_COPIES_REMAIN_AVAILABLE -> R.string.message_reconnect_to_icloud_to_check_storage_saved_copies_remain_available
    StoredMessage.THE_PHOTO_IS_NO_LONGER_AVAILABLE -> R.string.message_the_photo_is_no_longer_available
    StoredMessage.CHOOSE_BETWEEN_1_AND_50_PHOTOS_TO_SHARE_AT_ONCE -> R.string.message_choose_between_1_and_50_photos_to_share_at_once
    StoredMessage.ANDROID_COULD_NOT_CREATE_A_GALLERY_COPY -> R.string.message_android_could_not_create_a_gallery_copy
    StoredMessage.ANDROID_COULD_NOT_PUBLISH_THE_GALLERY_COPY -> R.string.message_android_could_not_publish_the_gallery_copy
    StoredMessage.COULD_NOT_OPEN_THE_EXPORT_DESTINATION -> R.string.message_could_not_open_the_export_destination
    StoredMessage.UPLOADING_TO_ICLOUD -> R.string.message_uploading_to_icloud
    StoredMessage.CHECKING_THE_EXACT_ORIGINAL_IN_ICLOUD -> R.string.message_checking_the_exact_original_in_icloud
    StoredMessage.UPLOAD_RESULT_WAS_LOST_ALBA_WILL_CHECK_ICLOUD_WITHOUT_UPLOADING_AGAIN -> R.string.message_upload_result_was_lost_alba_will_check_icloud_without_uploading_again
    StoredMessage.THIS_UNCERTAIN_ITEM_REMAINS_BLOCKED_FROM_UPLOAD_OTHER_PHOTOS_MAY_CONTINUE -> R.string.message_this_uncertain_item_remains_blocked_from_upload_other_photos_may_continue
    StoredMessage.VERIFIED_IN_ICLOUD -> R.string.message_verified_in_icloud
    StoredMessage.MEDIASTORE_CHANGED_DURING_BACKUP_SETUP -> R.string.message_mediastore_changed_during_backup_setup
    StoredMessage.SELECT_AT_LEAST_ONE_PHOTO_TO_MOVE_TO_TRASH -> R.string.message_select_at_least_one_photo_to_move_to_trash
    StoredMessage.THIS_PHOTO_CHANGED_BEFORE_IT_COULD_BE_STAGED -> R.string.message_this_photo_changed_before_it_could_be_staged
    StoredMessage.ANDROID_DID_NOT_GRANT_ACCESS_TO_THE_EXACT_ORIGINAL -> R.string.message_android_did_not_grant_access_to_the_exact_original
    StoredMessage.UPLOAD_UNSUPPORTED_FORMAT -> R.string.upload_unsupported_format
    StoredMessage.UPLOAD_ANIMATED_UNSUPPORTED -> R.string.upload_animated_unsupported
    StoredMessage.UPLOAD_UNSUPPORTED_CODEC -> R.string.upload_unsupported_codec
    StoredMessage.UPLOAD_INVALID_MEDIA -> R.string.upload_invalid_media
    StoredMessage.UPLOAD_PROCESSING -> R.string.upload_processing
    StoredMessage.UPLOAD_PROCESSING_FAILED -> R.string.upload_processing_failed
    StoredMessage.UPLOAD_INTERRUPTED_TRYING_AGAIN -> R.string.upload_interrupted_trying_again
    StoredMessage.UPLOAD_INTERRUPTED_REPEATEDLY -> R.string.upload_interrupted_repeatedly
    StoredMessage.UPLOAD_STAGE_FAILED -> R.string.upload_stage_failed
    StoredMessage.ALBA_CURRENTLY_UPLOADS_JPEG_ORIGINALS_ONLY -> R.string.message_alba_currently_uploads_jpeg_originals_only
    StoredMessage.THIS_PHOTO_CHANGED_WHILE_IT_WAS_BEING_STAGED -> R.string.message_this_photo_changed_while_it_was_being_staged
    StoredMessage.THIS_PHOTO_CHANGED_WHILE_IT_WAS_BEING_UPLOADED -> R.string.message_this_photo_changed_while_it_was_being_uploaded
    StoredMessage.THE_SELECTED_PHOTO_WAS_EMPTY -> R.string.message_the_selected_photo_was_empty
    StoredMessage.ANDROID_COULD_NOT_OPEN_THIS_PHOTO -> R.string.message_android_could_not_open_this_photo
    StoredMessage.ACCOUNT_CHANGED_DURING_EDIT_REFRESH_TO_CHECK_THE_RESULT -> R.string.message_account_changed_during_edit_refresh_to_check_the_result
    StoredMessage.SELECT_UP_TO_50_ICLOUD_PHOTOS_AT_A_TIME -> R.string.message_select_up_to_50_icloud_photos_at_a_time
    StoredMessage.MEDIA_COLLECTIONS_CANNOT_BE_EDITED -> R.string.message_media_collections_cannot_be_edited
    StoredMessage.ALBUM_IS_NO_LONGER_AVAILABLE_REFRESH_THE_LIBRARY -> R.string.message_album_is_no_longer_available_refresh_the_library
    StoredMessage.CHOOSE_AN_ALBUM_NOT_A_FOLDER -> R.string.message_choose_an_album_not_a_folder
    StoredMessage.USE_AN_ALBUM_NAME_BETWEEN_1_AND_255_CHARACTERS -> R.string.message_use_an_album_name_between_1_and_255_characters
    StoredMessage.THIS_PHOTO_HAS_NO_MOTION_CLIP -> R.string.message_this_photo_has_no_motion_clip
    StoredMessage.ACCOUNT_CHANGED_DURING_REFRESH -> R.string.message_account_changed_during_refresh
    StoredMessage.SHARE_UP_TO_2_GB_AT_A_TIME_TRY_FEWER_ITEMS -> R.string.message_share_up_to_2_gb_at_a_time_try_fewer_items
    StoredMessage.NOT_ENOUGH_SPACE_TO_PREPARE_THIS_SHARE_TRY_FEWER_OR_SMALLER_ITEMS -> R.string.message_not_enough_space_to_prepare_this_share_try_fewer_or_smaller_items
    StoredMessage.UPLOAD_CANCELED_SELECT_THE_FILE_AGAIN_TO_UPLOAD_IT -> R.string.message_upload_canceled_select_the_file_again_to_upload_it
    StoredMessage.UPLOAD_AVIF_UNSUPPORTED -> R.string.upload_avif_unsupported
    StoredMessage.UPLOAD_IMAGE_SEQUENCE_UNSUPPORTED -> R.string.upload_image_sequence_unsupported
    StoredMessage.UPLOAD_GIF_NOT_ACCEPTED -> R.string.upload_gif_not_accepted
    StoredMessage.UPLOAD_RAW_NOT_ACCEPTED -> R.string.upload_raw_not_accepted
    StoredMessage.UPLOAD_RAW_NOT_ACCEPTED_JPEG_BACKS_UP -> R.string.upload_raw_not_accepted_jpeg_backs_up
    StoredMessage.UPLOAD_TIFF_NOT_ACCEPTED -> R.string.upload_tiff_not_accepted
    StoredMessage.UPLOAD_VIDEO_FORMAT_NOT_ACCEPTED -> R.string.upload_video_format_not_accepted
    StoredMessage.UPLOAD_FORMAT_NOT_ACCEPTED -> R.string.upload_format_not_accepted
    StoredMessage.ICLOUD_STORAGE_FULL -> R.string.icloud_storage_full
    StoredMessage.BACKUP_PAUSED_FOR_AN_ICLOUD_CHANGE -> R.string.message_backup_paused_for_an_icloud_change
    StoredMessage.PAUSED_FOR_AN_ICLOUD_CHANGE -> R.string.message_paused_for_an_icloud_change
    StoredMessage.AUTOMATIC_BACKUP_IS_ON -> R.string.message_automatic_backup_is_on
    StoredMessage.ONLY_ITEMS_THAT_SENT_NOTHING_CAN_BE_RETRIED -> R.string.message_only_items_that_sent_nothing_can_be_retried
    StoredMessage.THIS_ITEM_IS_NO_LONGER_IN_THE_QUEUE -> R.string.message_this_item_is_no_longer_in_the_queue
    StoredMessage.COULD_NOT_REACH_ICLOUD_TO_CHECK -> R.string.could_not_reach_icloud_to_check
    StoredMessage.THE_PHONE_FILE_CHANGED_AFTER_ITS_CHECK -> R.string.the_phone_file_changed_after_its_check
    StoredMessage.COULD_NOT_READ_THIS_FILE_ON_THE_PHONE -> R.string.could_not_read_this_file_on_the_phone
    StoredMessage.ALREADY_IN_ICLOUD -> R.string.already_in_icloud
    StoredMessage.CHECKING_ICLOUD_LIBRARY_FIRST -> R.string.checking_icloud_library_first
    StoredMessage.NOT_FOUND_IN_ICLOUD_YET_CHECKING_AGAIN -> R.string.message_not_found_in_icloud_yet_checking_again
    StoredMessage.SEVERAL_ICLOUD_COPIES_MATCH_CHECKING_AGAIN -> R.string.message_several_icloud_copies_match_checking_again
    StoredMessage.NO_COPY_APPEARED_IN_ICLOUD_UPLOADING_AGAIN -> R.string.message_no_copy_appeared_in_icloud_uploading_again
    StoredMessage.ICLOUD_REJECTED_THIS_FILE -> R.string.message_icloud_rejected_this_file
    StoredMessage.THIS_FILE_IS_NO_LONGER_ON_THE_PHONE -> R.string.message_this_file_is_no_longer_on_the_phone
    StoredMessage.ADDING_THE_LIVE_PHOTO_MOTION -> R.string.message_adding_the_live_photo_motion
    StoredMessage.LIVE_PHOTO_PART_NOT_ATTACHED -> R.string.message_live_photo_part_not_attached
    StoredMessage.MOTION_PHOTO_VIDEO_NOT_BACKED_UP_YET -> R.string.message_motion_photo_video_not_backed_up_yet
    StoredMessage.WAITING_TO_CONVERT -> R.string.message_waiting_to_convert
    StoredMessage.COULD_NOT_CONVERT_THIS_FILE -> R.string.message_could_not_convert_this_file
    StoredMessage.THIS_FORMAT_CANNOT_BE_CONVERTED -> R.string.message_this_format_cannot_be_converted
    StoredMessage.ICLOUD_HAS_A_CONVERTED_COPY_THE_ORIGINAL_STAYS -> R.string.message_icloud_has_a_converted_copy_the_original_stays
    else -> null
}
