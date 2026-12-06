package com.darkrockstudios.apps.hammer.collaboration

import com.darkrockstudios.apps.hammer.Account
import com.darkrockstudios.apps.hammer.Project
import com.darkrockstudios.apps.hammer.base.ProjectId
import com.darkrockstudios.apps.hammer.database.AccountDao
import com.darkrockstudios.apps.hammer.database.ProjectDao
import com.darkrockstudios.apps.hammer.database.ProjectMemberDao

/** How an account is named in the record: its pen name, or its email without one. */
fun Account.recordName(): String = pen_name ?: email

/**
 * Writes the collaboration record (Little Dragon build): who had access to a project, when, and why it
 * ended. Names are looked up now and copied into the row.
 */
class CollaborationLog(
	private val events: CollaborationEventDao,
	private val accountDao: AccountDao,
	private val projectDao: ProjectDao,
	private val projectMemberDao: ProjectMemberDao,
) {
	/** The project as it is before its owner deletes it, with each co-author's copy policy. */
	class DeletionSnapshot(val project: Project, val members: List<Pair<Long, String>>)

	/** Taken before [ownerId] deletes [projectId]; null when it is not theirs. */
	suspend fun beforeDelete(ownerId: Long, projectId: ProjectId): DeletionSnapshot? {
		val project = projectDao.getProjectByUuid(projectId)?.takeIf { it.user_id == ownerId } ?: return null
		val members = projectMemberDao.getMembersWithPolicy(project.id).map { it.user_id to it.copy_policy }
		return DeletionSnapshot(project, members)
	}

	suspend fun projectDeleted(snapshot: DeletionSnapshot) = projectDeleted(snapshot.project, snapshot.members)

	/** Created by the owner's sync; [projectId] names it. */
	suspend fun projectCreated(projectId: ProjectId) {
		projectDao.getProjectByUuid(projectId)?.let { projectCreated(it) }
	}

	private suspend fun ownerName(project: Project): String =
		accountDao.getAccount(project.user_id)?.recordName() ?: UNKNOWN

	private suspend fun append(
		project: Project,
		event: CollaborationEventType,
		subjectId: Long?,
		subjectName: String,
		actorId: Long?,
		reason: String? = null,
		copyPolicy: String? = null,
		device: String? = null,
	) {
		events.append(
			NewCollaborationEvent(
				projectId = ProjectId(project.uuid),
				projectName = project.name,
				ownerId = project.user_id,
				ownerName = ownerName(project),
				subjectId = subjectId,
				subjectName = subjectName,
				actorId = actorId,
				event = event,
				reason = reason,
				copyPolicy = copyPolicy,
				device = device,
			)
		)
	}

	private suspend fun accountName(userId: Long): String = accountDao.getAccount(userId)?.recordName() ?: UNKNOWN

	/** The owner's first sync of the project created it on the server. */
	suspend fun projectCreated(project: Project) {
		append(project, CollaborationEventType.PROJECT_CREATED, project.user_id, ownerName(project), project.user_id)
	}

	/** [subjectName] is what the owner invited: a pen name or an email address. */
	suspend fun invited(project: Project, subjectName: String, copyPolicy: String) {
		val subjectId = if ('@' in subjectName) accountDao.findAccount(subjectName)?.id else accountDao.findAccountByPenName(subjectName)?.id
		append(project, CollaborationEventType.INVITED, subjectId, subjectName, project.user_id, copyPolicy = copyPolicy)
	}

	suspend fun inviteRevoked(project: Project, subjectName: String, subjectId: Long?) {
		append(project, CollaborationEventType.INVITE_REVOKED, subjectId, subjectName, project.user_id)
	}

	/** [reason] is set only when the invite ends because the invitee deleted their account. */
	suspend fun inviteDeclined(project: Project, inviteeId: Long, reason: String? = null) {
		append(project, CollaborationEventType.INVITE_DECLINED, inviteeId, accountName(inviteeId), inviteeId, reason)
	}

	suspend fun joined(project: Project, memberId: Long, copyPolicy: String) {
		append(project, CollaborationEventType.JOINED, memberId, accountName(memberId), memberId, copyPolicy = copyPolicy)
	}

	/**
	 * [reason] is the co-author's own, or one of ProjectMemberRepository's fixed reasons for an older
	 * app's leave and for a deleted account.
	 */
	suspend fun left(project: Project, memberId: Long, reason: String?, copyPolicy: String) {
		append(project, CollaborationEventType.LEFT, memberId, accountName(memberId), memberId, reason, copyPolicy)
	}

	suspend fun removed(project: Project, memberId: Long, reason: String?, copyPolicy: String) {
		append(project, CollaborationEventType.REMOVED, memberId, accountName(memberId), project.user_id, reason, copyPolicy)
	}

	suspend fun copyPolicyChanged(project: Project, memberId: Long, copyPolicy: String, reason: String?) {
		append(
			project, CollaborationEventType.COPY_POLICY_CHANGED, memberId, accountName(memberId), project.user_id,
			reason, copyPolicy,
		)
	}

	/**
	 * The owner deleted the project: one row for each co-author whose access this ends, with their
	 * copy policy; or, with none left but some in the past, one row naming the owner.
	 */
	suspend fun projectDeleted(project: Project, members: List<Pair<Long, String>>) {
		if (members.isEmpty()) {
			if (events.hasHadCollaborator(ProjectId(project.uuid))) {
				append(project, CollaborationEventType.PROJECT_DELETED, project.user_id, ownerName(project), project.user_id)
			}
			return
		}
		members.forEach { (memberId, copyPolicy) ->
			append(
				project, CollaborationEventType.PROJECT_DELETED, memberId, accountName(memberId), project.user_id,
				copyPolicy = copyPolicy,
			)
		}
	}

	private companion object {
		const val UNKNOWN = "?"
	}
}
