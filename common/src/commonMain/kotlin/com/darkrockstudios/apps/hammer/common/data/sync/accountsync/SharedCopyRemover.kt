package com.darkrockstudios.apps.hammer.common.data.sync.accountsync

import com.darkrockstudios.apps.hammer.common.data.ProjectDef
import com.darkrockstudios.apps.hammer.common.data.projectbackup.ProjectBackupService
import com.darkrockstudios.apps.hammer.common.data.projectsrepository.ProjectsRepository
import com.darkrockstudios.apps.hammer.common.getCacheDirectory
import io.github.aakira.napier.Napier
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath

/**
 * Little Dragon build: removes this device's copy of a shared book whose owner's copy policy is "delete",
 * once access to it ends: the book's folder, its project caches (statistics and references) and
 * Hammer's own backups of it. Copies made outside Hammer are out of its reach.
 */
open class SharedCopyRemover(
	private val fileSystem: FileSystem,
	private val projectsRepository: ProjectsRepository,
	private val backupService: ProjectBackupService,
	private val cacheRoot: () -> Path = { getCacheDirectory().toPath() / PROJECTS_CACHE_DIRECTORY },
) {
	/** True when the book's folder is gone; caches and backups are removed on a best-effort basis. */
	open fun removeCopy(projectDef: ProjectDef): Boolean {
		val name = projectDef.name
		if (!projectsRepository.deleteProject(projectDef)) return false

		try {
			val cacheDir = cacheRoot() / ProjectsRepository.encodeForFilename(name)
			if (fileSystem.exists(cacheDir)) fileSystem.deleteRecursively(cacheDir)
		} catch (e: IOException) {
			Napier.w("Could not remove the caches of '$name'", e)
		}

		try {
			backupService.getBackups(name).forEach { backupService.deleteBackup(it) }
		} catch (e: IOException) {
			Napier.w("Could not remove every backup of '$name'", e)
		}
		return true
	}

	companion object {
		/** Matches the statistics and reference caches' directory under the cache root. */
		const val PROJECTS_CACHE_DIRECTORY = "projects"
	}
}
