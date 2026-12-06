package com.darkrockstudios.apps.hammer.database

import com.darkrockstudios.apps.hammer.utilities.injectIoDispatcher
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent

/**
 * Little Dragon build: which stories the author shows on a plain public page, without the site header
 * bar and footer. A story with no row here gets the full site frame, the default. [projectId] is
 * the project's row id.
 */
open class StoryPlainPageDao(
	database: Database,
) : KoinComponent {

	private val ioDispatcher by injectIoDispatcher()
	private val queries = database.serverDatabase.storyPlainPageQueries

	open suspend fun isPlain(projectId: Long): Boolean = withContext(ioDispatcher) {
		queries.isPlain(projectId).executeAsOne()
	}

	open suspend fun setPlain(projectId: Long, plain: Boolean): Unit = withContext(ioDispatcher) {
		if (plain) queries.setPlain(projectId) else queries.clearPlain(projectId)
	}
}
