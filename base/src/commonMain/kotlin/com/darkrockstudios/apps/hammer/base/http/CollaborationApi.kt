package com.darkrockstudios.apps.hammer.base.http

import com.darkrockstudios.apps.hammer.base.ProjectId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/*
 * Little Dragon build: collaboration records, copy policy and in-app invitations, on top of upstream's
 * co-authoring (#1054). See the Little Dragon build's MIGRATION-TO-1054.md, section 9.
 */

/** A reason for leaving or removal is required, and at most this long. */
const val MAX_COLLABORATION_REASON_LENGTH = 500

/** The reason as stored, or null when it is blank or too long. */
fun normalizeCollaborationReason(reason: String?): String? =
	reason?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_COLLABORATION_REASON_LENGTH }

/**
 * What happens to a co-author's copy of the book when their access ends, by leaving or removal.
 * Set by the owner per co-author when inviting, shown on the invitation, changeable later.
 */
@Serializable
enum class ApiCopyPolicy(val wire: String) {
	/** Hammer deletes the copy, its caches and its backups from the co-author's devices. */
	@SerialName("delete")
	DELETE("delete"),

	/** The copy stays on the co-author's devices, parked: sync off. */
	@SerialName("keep")
	KEEP("keep");

	companion object {
		fun fromWire(value: String?): ApiCopyPolicy? = entries.find { it.wire == value }
	}
}

/** A pending invitation to co-author another account's project, offered in the account sync. */
@Serializable
data class ApiInvitation(
	val inviteId: Long,
	val projectId: ProjectId,
	val projectName: String,
	val ownerId: Long,
	/** The owner's pen name, or email if they have none. */
	val ownerName: String,
	/** The terms: accepting agrees to them. */
	val copyPolicy: ApiCopyPolicy = ApiCopyPolicy.DELETE,
)

/** How a co-author's access to a project ended. */
@Serializable
enum class ApiAccessEnd {
	@SerialName("left")
	LEFT,

	@SerialName("removed")
	REMOVED,

	@SerialName("project_deleted")
	PROJECT_DELETED,
}

/**
 * A shared project this account no longer has access to, which this device has not yet reported
 * acting on: it applies [copyPolicy] to its copy, if it holds one, then reports what it did.
 */
@Serializable
data class ApiEndedAccess(
	val projectId: ProjectId,
	val projectName: String,
	val ownerName: String,
	val ended: ApiAccessEnd,
	val reason: String? = null,
	val copyPolicy: ApiCopyPolicy,
	val endedAt: Instant,
)

@Serializable
data class ApiLeaveRequest(val reason: String)

/** The co-author's copy policy at the moment they left: what their devices now do with the copy. */
@Serializable
data class ApiLeaveResponse(val copyPolicy: ApiCopyPolicy)

/** A device's report that it applied the copy policy: deleted its copy, or kept it parked. */
@Serializable
data class ApiCopyReport(val kept: Boolean)

/** One row of a project's collaboration record. */
@Serializable
data class ApiCollaborationEvent(
	val id: Long,
	val projectId: ProjectId,
	val projectName: String,
	val ownerId: Long? = null,
	val ownerName: String,
	val subjectId: Long? = null,
	val subjectName: String,
	val actorId: Long? = null,
	/** project_created, invited, invite_revoked, invite_declined, joined, left, removed, copy_deleted, copy_kept, copy_policy_changed or project_deleted. */
	val event: String,
	val reason: String? = null,
	val copyPolicy: ApiCopyPolicy? = null,
	val device: String? = null,
	val occurredAt: Instant,
)

/** Error codes of the custom collaboration endpoints. */
object CollaborationErrorCode {
	/** Leaving or removal needs a reason of 1 to [MAX_COLLABORATION_REASON_LENGTH] characters. */
	const val REASON_REQUIRED = "reason_required"

	/** No such invitation is addressed to this account (answered elsewhere, or revoked). */
	const val INVITE_NOT_FOUND = "invite_not_found"

	/** Accepting needs a pen name: set one on the website first. */
	const val PEN_NAME_REQUIRED = "pen_name_required"

	/** A copy report for a project whose access to this account has not ended. */
	const val ACCESS_NOT_ENDED = "access_not_ended"
}
