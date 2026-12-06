package com.darkrockstudios.apps.hammer.database

import com.darkrockstudios.apps.hammer.utilities.injectIoDispatcher
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent

/**
 * Which published stories the author shows as one continuous text split into pages. A story with
 * no row here is read one chapter per page, the default. [projectId] is the project's row id.
 */
open class StoryContinuousPagesDao(
	database: Database,
) : KoinComponent {

	private val ioDispatcher by injectIoDispatcher()
	private val queries = database.serverDatabase.storyContinuousPagesQueries

	open suspend fun isContinuous(projectId: Long): Boolean = withContext(ioDispatcher) {
		queries.isContinuous(projectId).executeAsOne()
	}

	open suspend fun setContinuous(projectId: Long, continuous: Boolean): Unit = withContext(ioDispatcher) {
		if (continuous) queries.setContinuous(projectId) else queries.clearContinuous(projectId)
	}
}
