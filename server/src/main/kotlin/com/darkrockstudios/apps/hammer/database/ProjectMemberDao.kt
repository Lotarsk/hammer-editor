package com.darkrockstudios.apps.hammer.database

import com.darkrockstudios.apps.hammer.GetMembers
import com.darkrockstudios.apps.hammer.GetMembersWithPolicy
import com.darkrockstudios.apps.hammer.Project
import com.darkrockstudios.apps.hammer.utilities.injectIoDispatcher
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent

class ProjectMemberDao(database: Database) : KoinComponent {
	private val ioDispatcher by injectIoDispatcher()
	private val queries = database.serverDatabase.projectMemberQueries

	suspend fun isMember(projectRowId: Long, userId: Long): Boolean = withContext(ioDispatcher) {
		queries.isMember(projectRowId, userId).executeAsOne()
	}

	/** False when the user was not a co-author on the project. */
	suspend fun removeMember(projectRowId: Long, userId: Long): Boolean = withContext(ioDispatcher) {
		queries.deleteMember(projectId = projectRowId, userId = userId).value > 0
	}

	suspend fun getMembers(projectRowId: Long): List<GetMembers> = withContext(ioDispatcher) {
		queries.getMembers(projectRowId).executeAsList()
	}

	suspend fun isMemberEmail(projectRowId: Long, email: String): Boolean = withContext(ioDispatcher) {
		queries.isMemberEmail(projectRowId, email).executeAsOne()
	}

	suspend fun getMemberProjects(userId: Long): List<Project> = withContext(ioDispatcher) {
		queries.getMemberProjects(userId).executeAsList()
	}

	suspend fun countMembers(projectRowId: Long): Long = withContext(ioDispatcher) {
		queries.countMembers(projectRowId).executeAsOne()
	}

	/** Little Dragon build: members with their email and copy policy. */
	suspend fun getMembersWithPolicy(projectRowId: Long): List<GetMembersWithPolicy> = withContext(ioDispatcher) {
		queries.getMembersWithPolicy(projectRowId).executeAsList()
	}

	/** Little Dragon build: the member's copy policy, or null when [userId] is not a member. */
	suspend fun getCopyPolicy(projectRowId: Long, userId: Long): String? = withContext(ioDispatcher) {
		queries.getMemberPolicy(projectRowId, userId).executeAsOneOrNull()
	}

	suspend fun setCopyPolicy(projectRowId: Long, userId: Long, copyPolicy: String) = withContext(ioDispatcher) {
		queries.setMemberPolicy(copyPolicy = copyPolicy, projectId = projectRowId, userId = userId)
	}

	/** Little Dragon build: the copy policy of each of [userId]'s memberships, by project uuid. */
	suspend fun getPoliciesForUser(userId: Long): Map<String, String> = withContext(ioDispatcher) {
		queries.getPoliciesForUser(userId).executeAsList().associate { it.uuid to it.copy_policy }
	}
}
