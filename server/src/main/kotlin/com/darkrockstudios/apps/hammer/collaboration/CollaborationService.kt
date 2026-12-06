package com.darkrockstudios.apps.hammer.collaboration

import com.darkrockstudios.apps.hammer.Collaboration_event
import com.darkrockstudios.apps.hammer.account.isActive
import com.darkrockstudios.apps.hammer.admin.WhiteListRepository
import com.darkrockstudios.apps.hammer.base.ProjectId
import com.darkrockstudios.apps.hammer.base.http.ApiAccessEnd
import com.darkrockstudios.apps.hammer.base.http.ApiCollaborationEvent
import com.darkrockstudios.apps.hammer.base.http.ApiCopyPolicy
import com.darkrockstudios.apps.hammer.base.http.ApiEndedAccess
import com.darkrockstudios.apps.hammer.base.http.ApiInvitation
import com.darkrockstudios.apps.hammer.base.http.ApiProjectDefinition
import com.darkrockstudios.apps.hammer.database.AccountDao
import com.darkrockstudios.apps.hammer.database.ProjectDao
import com.darkrockstudios.apps.hammer.database.ProjectMemberDao
import com.darkrockstudios.apps.hammer.project.ProjectAccessResolver
import com.darkrockstudios.apps.hammer.project.ProjectMemberRepository
import com.darkrockstudios.apps.hammer.project.ReceivedInvite
import com.darkrockstudios.apps.hammer.utilities.SResult
import com.darkrockstudios.apps.hammer.utilities.ServerResult

/** Why an app's collaboration request was refused. */
sealed class CollaborationFailure(message: String) : Exception(message) {
	class InviteNotFound : CollaborationFailure("No such invitation for this account")
	class PenNameRequired : CollaborationFailure("A pen name is required to accept")
	class NotMember : CollaborationFailure("Not a co-author of this project")
	class AccessNotEnded : CollaborationFailure("This account's access to the project has not ended")
	class NotOwner : CollaborationFailure("Only the project's owner may read its record")
}

/**
 * The Little Dragon build's collaboration API for the apps: invitations answered in the account sync, the
 * ends of access a device must act on, leaving with a reason, copy reports and the owner's record.
 */
class CollaborationService(
	private val projectMemberRepository: ProjectMemberRepository,
	private val projectAccessResolver: ProjectAccessResolver,
	private val events: CollaborationEventDao,
	private val log: CollaborationLog,
	private val accountDao: AccountDao,
	private val projectDao: ProjectDao,
	private val projectMemberDao: ProjectMemberDao,
	private val whiteListRepository: WhiteListRepository,
) {
	/** Invitations addressed to [userId] whose owner is active, as the dashboard offers them. */
	suspend fun invitations(userId: Long): List<ApiInvitation> = visibleInvites(userId).map { it.toApi() }

	private suspend fun visibleInvites(userId: Long): List<ReceivedInvite> {
		val invites = projectMemberRepository.receivedInvites(userId)
		val activeOwners = invites.map { it.ownerId }.distinct()
			.filter { accountDao.getAccount(it)?.isActive(whiteListRepository) == true }
			.toSet()
		return invites.filter { it.ownerId in activeOwners }
	}

	private suspend fun ReceivedInvite.toApi() = ApiInvitation(
		inviteId = id,
		projectId = projectId,
		projectName = projectName,
		ownerId = ownerId,
		ownerName = ownerName ?: accountDao.getAccount(ownerId)?.recordName() ?: "?",
		copyPolicy = copyPolicy,
	)

	/** Each co-authored project's copy policy, by project id. */
	suspend fun memberPolicies(userId: Long): Map<ProjectId, ApiCopyPolicy> =
		projectMemberDao.getPoliciesForUser(userId).entries.associate { (uuid, policy) ->
			ProjectId(uuid) to (ApiCopyPolicy.fromWire(policy) ?: ApiCopyPolicy.DELETE)
		}

	/** Accepting joins the project: the result is how the account sync lists it. */
	suspend fun accept(userId: Long, inviteId: Long): SResult<ApiProjectDefinition> {
		if (visibleInvites(userId).none { it.id == inviteId }) return SResult.failure(CollaborationFailure.InviteNotFound())
		val accepted = projectMemberRepository.acceptInvite(userId, inviteId)
		if (accepted is ServerResult.Failure) {
			return SResult.failure(
				if (accepted.exception is com.darkrockstudios.apps.hammer.project.PenNameRequiredException) {
					CollaborationFailure.PenNameRequired()
				} else {
					CollaborationFailure.InviteNotFound()
				}
			)
		}
		val projectId = (accepted as ServerResult.Success).data
		val shared = projectAccessResolver.memberProjects(userId).find { it.projectDef.uuid == projectId }
			?: return SResult.failure(CollaborationFailure.InviteNotFound())
		val policy = memberPolicies(userId)[projectId] ?: ApiCopyPolicy.DELETE
		return SResult.success(shared.toApi().copy(copyPolicy = policy))
	}

	/** Idempotent: false when no such invitation is addressed to [userId]. */
	suspend fun decline(userId: Long, inviteId: Long): Boolean {
		if (projectMemberRepository.receivedInvites(userId).none { it.id == inviteId }) return false
		projectMemberRepository.declineInvite(userId, inviteId)
		return true
	}

	/** [reason] is already validated; the copy policy that now applies to the caller's copy. */
	suspend fun leave(userId: Long, projectId: ProjectId, reason: String): SResult<ApiCopyPolicy> {
		val policy = projectMemberRepository.leaveWithPolicy(userId, projectId, reason)
			?: return SResult.failure(CollaborationFailure.NotMember())
		return SResult.success(policy)
	}

	/** Ends of [userId]'s access that the device [installId] has not yet acted on. */
	suspend fun endedAccess(userId: Long, installId: String?): List<ApiEndedAccess> =
		events.unreportedEndings(userId, installId).mapNotNull { it.toEndedAccess() }

	private fun Collaboration_event.toEndedAccess(): ApiEndedAccess? {
		val ended = when (CollaborationEventType.fromWire(event)) {
			CollaborationEventType.LEFT -> ApiAccessEnd.LEFT
			CollaborationEventType.REMOVED -> ApiAccessEnd.REMOVED
			CollaborationEventType.PROJECT_DELETED -> ApiAccessEnd.PROJECT_DELETED
			else -> return null
		}
		return ApiEndedAccess(
			projectId = ProjectId(project_uuid),
			projectName = project_name,
			ownerName = owner_name,
			ended = ended,
			reason = reason,
			copyPolicy = ApiCopyPolicy.fromWire(copy_policy) ?: ApiCopyPolicy.DELETE,
			endedAt = occurred_at,
		)
	}

	/**
	 * The device [installId] applied the copy policy to its copy: deleted it, or kept it parked.
	 * Idempotent per device and ending.
	 */
	suspend fun reportCopy(userId: Long, projectId: ProjectId, installId: String?, kept: Boolean): SResult<Unit> {
		val ending = events.latestEnding(projectId, userId)
			?.takeIf { it.owner_id != userId }
			?: return SResult.failure(CollaborationFailure.AccessNotEnded())
		if (events.hasReport(projectId, userId, installId, ending.id)) return SResult.success()

		events.append(
			NewCollaborationEvent(
				projectId = projectId,
				projectName = ending.project_name,
				ownerId = ending.owner_id,
				ownerName = ending.owner_name,
				subjectId = userId,
				subjectName = accountDao.getAccount(userId)?.recordName() ?: ending.subject_name,
				actorId = userId,
				event = if (kept) CollaborationEventType.COPY_KEPT else CollaborationEventType.COPY_DELETED,
				copyPolicy = ending.copy_policy,
				device = installId,
			)
		)
		return SResult.success()
	}

	/**
	 * The record of [projectId]: all of it for its owner (even once the project is deleted), and a
	 * co-author's own rows for them.
	 */
	suspend fun eventsFor(callerId: Long, projectId: ProjectId): SResult<List<ApiCollaborationEvent>> {
		val project = projectDao.getProjectByUuid(projectId)
		val canonicalId = project?.let { ProjectId(it.uuid) } ?: projectId
		val isOwner = project?.user_id == callerId || events.isOwnerOf(canonicalId, callerId)
		val rows = if (isOwner) {
			events.forProject(canonicalId)
		} else {
			events.forProjectAndSubject(canonicalId, callerId)
		}
		if (!isOwner && rows.isEmpty()) return SResult.failure(CollaborationFailure.NotOwner())
		return SResult.success(rows.map { it.toApi() })
	}

	private fun Collaboration_event.toApi() = ApiCollaborationEvent(
		id = id,
		projectId = ProjectId(project_uuid),
		projectName = project_name,
		ownerId = owner_id,
		ownerName = owner_name,
		subjectId = subject_id,
		subjectName = subject_name,
		actorId = actor_id,
		event = event,
		reason = reason,
		copyPolicy = ApiCopyPolicy.fromWire(copy_policy),
		device = device,
		occurredAt = occurred_at,
	)

	/** Recorded when the owner's sync creates [projectId] on the server. */
	suspend fun projectCreated(projectId: ProjectId) = log.projectCreated(projectId)
}
