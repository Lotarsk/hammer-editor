package com.darkrockstudios.apps.hammer.project

import com.darkrockstudios.apps.hammer.Project
import com.darkrockstudios.apps.hammer.base.ProjectId
import com.darkrockstudios.apps.hammer.base.http.ApiCopyPolicy
import com.darkrockstudios.apps.hammer.base.validate.EmailValidator
import com.darkrockstudios.apps.hammer.collaboration.CollaborationLog
import com.darkrockstudios.apps.hammer.database.AccountDao
import com.darkrockstudios.apps.hammer.database.ProjectDao
import com.darkrockstudios.apps.hammer.database.ProjectInviteDao
import com.darkrockstudios.apps.hammer.database.ProjectMemberDao
import com.darkrockstudios.apps.hammer.syncsessionmanager.SyncSessionManager
import com.darkrockstudios.apps.hammer.utilities.SResult
import kotlin.time.Instant

/** [copyPolicy] (Little Dragon build): what happens to their copy when their access ends. */
data class ProjectMemberSummary(
	val userId: Long,
	val penName: String?,
	val joinedAt: Instant,
	val copyPolicy: ApiCopyPolicy = ApiCopyPolicy.DELETE,
)

/** [penName] (Little Dragon build) is set when the owner invited by pen name; show it instead of [email]. */
data class ProjectInviteSummary(val id: Long, val email: String, val createdAt: Instant, val penName: String? = null)

/** An invite addressed to the viewing account. */
data class ReceivedInvite(
	val id: Long,
	val projectId: ProjectId,
	val projectName: String,
	val ownerId: Long,
	val ownerName: String?,
	val createdAt: Instant,
	/** Little Dragon build: the terms the owner set, which accepting agrees to. */
	val copyPolicy: ApiCopyPolicy = ApiCopyPolicy.DELETE,
)

/**
 * Who may sync a project besides its owner. Owner-only operations take the caller's id and refuse
 * anyone but the project's owner.
 */
class ProjectMemberRepository(
	private val projectDao: ProjectDao,
	private val projectMemberDao: ProjectMemberDao,
	private val projectInviteDao: ProjectInviteDao,
	private val accountDao: AccountDao,
	private val projectSessions: SyncSessionManager<ProjectSyncKey, ProjectSynchronizationSession>,
	/** Little Dragon build: the collaboration record; null leaves no record (upstream's own tests). */
	private val collaborationLog: CollaborationLog? = null,
) {
	suspend fun listMembers(callerId: Long, projectId: ProjectId): SResult<List<ProjectMemberSummary>> {
		val project = ownedProject(callerId, projectId).getOrElse { return SResult.failure(it) }
		return SResult.success(
			projectMemberDao.getMembersWithPolicy(project.id).map {
				ProjectMemberSummary(
					it.user_id,
					it.pen_name,
					it.joined_at,
					ApiCopyPolicy.fromWire(it.copy_policy) ?: ApiCopyPolicy.DELETE,
				)
			}
		)
	}

	/** Idempotent. [reason] (Little Dragon build) is kept in the collaboration record with their copy policy. */
	suspend fun removeMember(callerId: Long, projectId: ProjectId, memberId: Long, reason: String? = null): SResult<Unit> {
		val project = ownedProject(callerId, projectId).getOrElse { return SResult.failure(it) }
		leave(project, memberId)?.let { policy -> collaborationLog?.removed(project, memberId, reason, policy) }
		return SResult.success()
	}

	/**
	 * Little Dragon build: changes what happens to [memberId]'s copy when their access ends. Recorded, with
	 * the optional [reason], only when it changes. False when [memberId] is not a co-author.
	 */
	suspend fun setCopyPolicy(
		callerId: Long,
		projectId: ProjectId,
		memberId: Long,
		copyPolicy: ApiCopyPolicy,
		reason: String? = null,
	): SResult<Boolean> {
		val project = ownedProject(callerId, projectId).getOrElse { return SResult.failure(it) }
		val current = projectMemberDao.getCopyPolicy(project.id, memberId) ?: return SResult.success(false)
		if (current != copyPolicy.wire) {
			projectMemberDao.setCopyPolicy(project.id, memberId, copyPolicy.wire)
			collaborationLog?.copyPolicyChanged(project, memberId, copyPolicy.wire, reason)
		}
		return SResult.success(true)
	}

	/**
	 * The same success whether or not an account holds [email], so inviting confirms nothing.
	 * Inviting an address that already has a pending invite succeeds without a second row.
	 */
	suspend fun createInvite(
		callerId: Long,
		projectId: ProjectId,
		email: String,
		copyPolicy: ApiCopyPolicy = ApiCopyPolicy.DELETE,
	): SResult<Unit> {
		val project = ownedProject(callerId, projectId).getOrElse { return SResult.failure(it) }
		val address = email.trim().lowercase()
		if (!EmailValidator.validate(address)) return refused(InviteRefusal.INVALID_EMAIL)

		val owner = accountDao.getAccount(callerId) ?: return SResult.failure(ProjectNotFound(projectId))
		if (owner.pen_name == null) return refused(InviteRefusal.OWNER_PEN_NAME_REQUIRED)
		if (owner.email.equals(address, ignoreCase = true)) return refused(InviteRefusal.OWN_ADDRESS)
		if (projectMemberDao.isMemberEmail(project.id, address)) return refused(InviteRefusal.ALREADY_MEMBER)

		return when (projectInviteDao.insertInvite(project.id, address, callerId, MAX_CO_AUTHORS, copyPolicy = copyPolicy.wire)) {
			ProjectInviteDao.InsertResult.FULL -> refused(InviteRefusal.LIMIT_REACHED)
			ProjectInviteDao.InsertResult.INSERTED -> {
				collaborationLog?.invited(project, address, copyPolicy.wire)
				SResult.success()
			}
			ProjectInviteDao.InsertResult.ALREADY_INVITED -> SResult.success()
		}
	}

	/**
	 * Little Dragon build: invites the account holding [penName]. The invite is addressed to that account's
	 * email, so the invitee finds it like any other, and keeps the pen name for the owner's panel.
	 * An unknown pen name is refused: pen names are public, so that confirms nothing private.
	 */
	suspend fun invitePenName(
		callerId: Long,
		projectId: ProjectId,
		penName: String,
		copyPolicy: ApiCopyPolicy = ApiCopyPolicy.DELETE,
	): SResult<Unit> {
		val project = ownedProject(callerId, projectId).getOrElse { return SResult.failure(it) }
		val owner = accountDao.getAccount(callerId) ?: return SResult.failure(ProjectNotFound(projectId))
		if (owner.pen_name == null) return refused(InviteRefusal.OWNER_PEN_NAME_REQUIRED)

		val invitee = accountDao.findAccountByPenName(penName.trim())
			?.takeIf { it.deleted_at == null }
			?: return refused(InviteRefusal.UNKNOWN_PEN_NAME)
		if (invitee.id == callerId) return refused(InviteRefusal.OWN_ADDRESS)
		if (projectMemberDao.isMember(project.id, invitee.id)) return refused(InviteRefusal.ALREADY_MEMBER)

		val address = invitee.email.lowercase()
		val displayName = invitee.pen_name ?: penName.trim()
		val inserted = projectInviteDao.insertInvite(
			project.id, address, callerId, MAX_CO_AUTHORS, penName = displayName, copyPolicy = copyPolicy.wire,
		)
		return when (inserted) {
			ProjectInviteDao.InsertResult.FULL -> refused(InviteRefusal.LIMIT_REACHED)
			ProjectInviteDao.InsertResult.INSERTED -> {
				collaborationLog?.invited(project, displayName, copyPolicy.wire)
				SResult.success()
			}
			ProjectInviteDao.InsertResult.ALREADY_INVITED -> SResult.success()
		}
	}

	suspend fun listInvites(callerId: Long, projectId: ProjectId): SResult<List<ProjectInviteSummary>> {
		val project = ownedProject(callerId, projectId).getOrElse { return SResult.failure(it) }
		val penNames = projectInviteDao.getInvitePenNames(project.id)
		return SResult.success(
			projectInviteDao.getInvites(project.id).map {
				ProjectInviteSummary(it.id, it.email, it.created_at, penNames[it.id])
			}
		)
	}

	/** Idempotent. */
	suspend fun revokeInvite(callerId: Long, projectId: ProjectId, inviteId: Long): SResult<Unit> {
		val project = ownedProject(callerId, projectId).getOrElse { return SResult.failure(it) }
		val invite = projectInviteDao.getInvites(project.id).find { it.id == inviteId }
		val penName = projectInviteDao.getInvitePenNames(project.id)[inviteId]
		if (projectInviteDao.deleteInvite(inviteId, project.id) && invite != null) {
			val subjectId = accountDao.findAccount(invite.email)?.id
			collaborationLog?.inviteRevoked(project, penName ?: invite.email, subjectId)
		}
		return SResult.success()
	}

	suspend fun receivedInvites(userId: Long): List<ReceivedInvite> {
		val account = accountDao.getAccount(userId) ?: return emptyList()
		return projectInviteDao.getInvitesForEmail(account.email).map {
			ReceivedInvite(
				id = it.id,
				projectId = ProjectId(it.project_uuid),
				projectName = it.project_name,
				ownerId = it.owner_id,
				ownerName = it.owner_name,
				createdAt = it.created_at,
				copyPolicy = ApiCopyPolicy.fromWire(it.copy_policy) ?: ApiCopyPolicy.DELETE,
			)
		}
	}

	/** Requires a pen name, which is how the owner sees the new co-author. */
	suspend fun acceptInvite(userId: Long, inviteId: Long): SResult<ProjectId> {
		val account = accountDao.getAccount(userId) ?: return SResult.failure(InviteNotFoundException(inviteId))
		if (account.pen_name == null) return SResult.failure(PenNameRequiredException())

		val invite = projectInviteDao.findInvite(inviteId, account.email)
			?: return SResult.failure(InviteNotFoundException(inviteId))
		val project = projectDao.getProjectByRowId(invite.project_id)
		if (project == null || project.user_id == userId) return SResult.failure(InviteNotFoundException(inviteId))

		val accepted = projectInviteDao.acceptInvite(inviteId, account.email, userId)
			?: return SResult.failure(InviteNotFoundException(inviteId))
		collaborationLog?.joined(project, userId, accepted.copy_policy)
		return SResult.success(ProjectId(project.uuid))
	}

	/** Idempotent. */
	suspend fun declineInvite(userId: Long, inviteId: Long) {
		val account = accountDao.getAccount(userId) ?: return
		val invite = projectInviteDao.findInvite(inviteId, account.email)
		if (projectInviteDao.deleteInviteForEmail(inviteId, account.email) && invite != null) {
			projectDao.getProjectByRowId(invite.project_id)?.let { collaborationLog?.inviteDeclined(it, userId) }
		}
	}

	/**
	 * Removes [userId]'s membership and ends any project session they hold on it, which would
	 * otherwise refuse the owner's delete, rename and move until it expired. The copy policy the
	 * membership had (Little Dragon build), or null when [userId] was not a member.
	 */
	private suspend fun leave(project: Project, userId: Long): String? {
		val copyPolicy = projectMemberDao.getCopyPolicy(project.id, userId) ?: ApiCopyPolicy.DELETE.wire
		if (!projectMemberDao.removeMember(project.id, userId)) return null
		val projectId = ProjectId(project.uuid)
		projectSessions.terminateSessions { it.userId == userId && it.projectDef.uuid == projectId }
		return copyPolicy
	}

	/**
	 * [userId] leaving [projectId] themselves. False when they were not a member. [reason] (custom
	 * build) is kept in the collaboration record. It is null only on upstream's account-sync delete,
	 * which older apps still use and which works as upstream's does; the record then says so
	 * ([REASON_OLDER_APP]).
	 */
	suspend fun leaveProject(userId: Long, projectId: ProjectId, reason: String? = null): Boolean =
		leaveWithPolicy(userId, projectId, reason) != null

	/** Little Dragon build: [userId]'s copy policy as a co-author of [projectId]; the default when not one. */
	suspend fun memberCopyPolicy(userId: Long, projectId: ProjectId): ApiCopyPolicy {
		val project = projectDao.getProjectByUuid(projectId) ?: return ApiCopyPolicy.DELETE
		return ApiCopyPolicy.fromWire(projectMemberDao.getCopyPolicy(project.id, userId)) ?: ApiCopyPolicy.DELETE
	}

	/** Little Dragon build: as [leaveProject], answering the copy policy that now applies, or null. */
	suspend fun leaveWithPolicy(userId: Long, projectId: ProjectId, reason: String?): ApiCopyPolicy? {
		val project = projectDao.getProjectByUuid(projectId) ?: return null
		val policy = leave(project, userId) ?: return null
		collaborationLog?.left(project, userId, reason ?: REASON_OLDER_APP, policy)
		return ApiCopyPolicy.fromWire(policy) ?: ApiCopyPolicy.DELETE
	}

	private suspend fun ownedProject(callerId: Long, projectId: ProjectId): Result<Project> {
		val project = projectDao.getProjectByUuid(projectId) ?: return Result.failure(ProjectNotFound(projectId))
		return if (project.user_id == callerId) Result.success(project) else Result.failure(NotOwnerException(projectId))
	}

	/**
	 * Little Dragon build: [userId] is deleting their account, so they leave every project they co-author
	 * and every invite addressed to them ends, each recorded with [REASON_ACCOUNT_DELETED]. Run while
	 * the account still has its pen name, so the record names them as others knew them. Idempotent.
	 */
	suspend fun removeAccount(userId: Long) {
		projectMemberDao.getMemberProjects(userId).forEach { project ->
			leave(project, userId)?.let { policy -> collaborationLog?.left(project, userId, REASON_ACCOUNT_DELETED, policy) }
		}
		val email = accountDao.getAccount(userId)?.email ?: return
		projectInviteDao.getInvitesForEmail(email).forEach { invite ->
			if (projectInviteDao.deleteInviteForEmail(invite.id, email)) {
				projectDao.getProjectByUuid(ProjectId(invite.project_uuid))
					?.let { collaborationLog?.inviteDeclined(it, userId, REASON_ACCOUNT_DELETED) }
			}
		}
	}

	private fun refused(reason: InviteRefusal): SResult<Unit> = SResult.failure(InviteRefusedException(reason))

	companion object {
		/** Members plus pending invites. */
		const val MAX_CO_AUTHORS = 5

		/** Little Dragon build: the record's reason when an app older than the Little Dragon build leaves. */
		const val REASON_OLDER_APP = "Left from an older app; no reason given"

		/** Little Dragon build: the record's reason when a co-author or invitee deletes their account. */
		const val REASON_ACCOUNT_DELETED = "Account deleted"
	}
}
