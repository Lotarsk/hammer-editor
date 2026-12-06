package com.darkrockstudios.apps.hammer.collaboration

import com.darkrockstudios.apps.hammer.base.ProjectId
import com.darkrockstudios.apps.hammer.base.http.ServerEdit
import com.darkrockstudios.apps.hammer.database.ProjectDao
import com.darkrockstudios.apps.hammer.database.ProjectMemberDao
import com.darkrockstudios.apps.hammer.database.StoryEntityDao
import com.darkrockstudios.apps.hammer.project.OwnerId
import com.darkrockstudios.apps.hammer.project.ProjectAccess
import kotlin.time.Clock

/**
 * "Last edited by" (Little Dragon build): who last saved each entity of a project, and when. Every accepted
 * upload records its caller, owner or co-author alike.
 */
class EntityEditRepository(
	private val projectDao: ProjectDao,
	private val storyEntityDao: StoryEntityDao,
	private val projectMemberDao: ProjectMemberDao,
	private val clock: Clock,
	private val collaborationEvents: CollaborationEventDao,
) {
	/** Records that [editorId] just saved entity [entityId]; the edit to report back, or null. */
	suspend fun recordEdit(access: ProjectAccess, entityId: Int, editorId: Long): ServerEdit? {
		val rowId = projectRowId(access) ?: return null
		val now = clock.now()
		storyEntityDao.markEdited(access.owner.id, rowId, entityId.toLong(), editorId, now)
		return storyEntityDao.entityEdit(access.owner.id, rowId, entityId.toLong())
			?.let { (name, at) -> ServerEdit(name, at) }
	}

	/** Who last saved entity [entityId], when anyone is recorded. */
	suspend fun entityEdit(access: ProjectAccess, entityId: Int): ServerEdit? {
		val rowId = projectRowId(access) ?: return null
		return storyEntityDao.entityEdit(access.owner.id, rowId, entityId.toLong())
			?.let { (name, at) -> ServerEdit(name, at) }
	}

	/**
	 * Whether the project has, or has had, a co-author: only then do downloads and uploads carry
	 * the editor, so a book never shared shows nothing.
	 */
	suspend fun isShared(access: ProjectAccess): Boolean {
		val rowId = projectRowId(access) ?: return false
		return projectMemberDao.countMembers(rowId) > 0 || collaborationEvents.hasHadCollaborator(access.projectDef.uuid)
	}

	/** The most recent recorded save to any entity of [owner]'s project [projectId]. */
	suspend fun lastEdit(owner: OwnerId, projectId: ProjectId): ServerEdit? {
		val rowId = projectDao.getProjectIdOrNull(owner, projectId) ?: return null
		return storyEntityDao.lastProjectEdit(owner.id, rowId)?.let { (name, at) -> ServerEdit(name, at) }
	}

	private suspend fun projectRowId(access: ProjectAccess): Long? =
		projectDao.getProjectIdOrNull(access.owner, access.projectDef.uuid)
}
