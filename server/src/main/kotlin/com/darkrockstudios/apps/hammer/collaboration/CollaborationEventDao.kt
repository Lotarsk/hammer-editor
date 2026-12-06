package com.darkrockstudios.apps.hammer.collaboration

import com.darkrockstudios.apps.hammer.Collaboration_event
import com.darkrockstudios.apps.hammer.base.ProjectId
import com.darkrockstudios.apps.hammer.database.Database
import com.darkrockstudios.apps.hammer.utilities.injectIoDispatcher
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent

/** The events of [CollaborationEvent.sq]'s record (Little Dragon build). */
enum class CollaborationEventType(val wire: String) {
	PROJECT_CREATED("project_created"),
	INVITED("invited"),
	INVITE_REVOKED("invite_revoked"),
	INVITE_DECLINED("invite_declined"),
	JOINED("joined"),
	LEFT("left"),
	REMOVED("removed"),
	COPY_DELETED("copy_deleted"),
	COPY_KEPT("copy_kept"),
	COPY_POLICY_CHANGED("copy_policy_changed"),
	PROJECT_DELETED("project_deleted");

	companion object {
		fun fromWire(value: String): CollaborationEventType? = entries.find { it.wire == value }
	}
}

/** One event to append; names are as they are at the time. */
data class NewCollaborationEvent(
	val projectId: ProjectId,
	val projectName: String,
	val ownerId: Long?,
	val ownerName: String,
	val subjectId: Long?,
	val subjectName: String,
	val actorId: Long?,
	val event: CollaborationEventType,
	val reason: String? = null,
	val copyPolicy: String? = null,
	val device: String? = null,
)

/**
 * Append-only access to the collaboration record (Little Dragon build): it inserts and selects, and has no
 * way to change or remove a row.
 */
class CollaborationEventDao(database: Database) : KoinComponent {
	private val ioDispatcher by injectIoDispatcher()
	private val queries = database.serverDatabase.collaborationEventQueries

	suspend fun append(event: NewCollaborationEvent) = withContext(ioDispatcher) {
		queries.insertEvent(
			projectUuid = event.projectId.id,
			projectName = event.projectName,
			ownerId = event.ownerId,
			ownerName = event.ownerName,
			subjectId = event.subjectId,
			subjectName = event.subjectName,
			actorId = event.actorId,
			event = event.event.wire,
			reason = event.reason,
			copyPolicy = event.copyPolicy,
			device = event.device,
		)
	}

	suspend fun forProject(projectId: ProjectId): List<Collaboration_event> = withContext(ioDispatcher) {
		queries.selectForProject(projectId.id).executeAsList()
	}

	suspend fun forProjectAndSubject(projectId: ProjectId, subjectId: Long): List<Collaboration_event> =
		withContext(ioDispatcher) {
			queries.selectForProjectAndSubject(projectId.id, subjectId).executeAsList()
		}

	/** Whether [ownerId] owns, or owned, the project the record names. */
	suspend fun isOwnerOf(projectId: ProjectId, ownerId: Long): Boolean = withContext(ioDispatcher) {
		queries.selectOwnerOfProject(projectId.id, ownerId).executeAsOne()
	}

	suspend fun hasHadCollaborator(projectId: ProjectId): Boolean = withContext(ioDispatcher) {
		queries.selectHasHadCollaborator(projectId.id).executeAsOne()
	}

	/** The latest end of [subjectId]'s access to the project, unless they joined again since. */
	suspend fun latestEnding(projectId: ProjectId, subjectId: Long): Collaboration_event? = withContext(ioDispatcher) {
		queries.selectLatestEnding(projectId.id, subjectId).executeAsOneOrNull()
	}

	/** Ends of [subjectId]'s access that [device] has not yet reported acting on. */
	suspend fun unreportedEndings(subjectId: Long, device: String?): List<Collaboration_event> =
		withContext(ioDispatcher) {
			queries.selectUnreportedEndings(subjectId = subjectId, device = device).executeAsList()
		}

	suspend fun hasReport(projectId: ProjectId, subjectId: Long, device: String?, afterId: Long): Boolean =
		withContext(ioDispatcher) {
			queries.selectHasReport(projectUuid = projectId.id, subjectId = subjectId, afterId = afterId, device = device).executeAsOne()
		}
}
