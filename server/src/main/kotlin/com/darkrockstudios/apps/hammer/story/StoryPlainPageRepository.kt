package com.darkrockstudios.apps.hammer.story

import com.darkrockstudios.apps.hammer.base.ProjectId
import com.darkrockstudios.apps.hammer.database.ProjectDao
import com.darkrockstudios.apps.hammer.database.StoryPlainPageDao
import com.darkrockstudios.apps.hammer.project.OwnerId
import com.darkrockstudios.apps.hammer.project.UncheckedOwner

/**
 * Little Dragon build: the stories their authors show on a plain public page, without the site
 * header bar and footer (the published story, its password form and its mature content warning).
 */
class StoryPlainPageRepository(
	private val storyPlainPageDao: StoryPlainPageDao,
	private val projectDao: ProjectDao,
) {
	suspend fun isPlain(projectRowId: Long): Boolean = storyPlainPageDao.isPlain(projectRowId)

	/** Whether the story [projectUuid] owned by [ownerId] is plain; false when there is no such story. */
	@OptIn(UncheckedOwner::class)
	suspend fun isPlain(ownerId: Long, projectUuid: ProjectId): Boolean {
		val rowId = projectDao.getProjectIdOrNull(OwnerId.unchecked(ownerId), projectUuid) ?: return false
		return storyPlainPageDao.isPlain(rowId)
	}

	suspend fun setPlain(projectRowId: Long, plain: Boolean) = storyPlainPageDao.setPlain(projectRowId, plain)
}
