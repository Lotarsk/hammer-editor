package com.darkrockstudios.apps.hammer.common.data.sync.projectsync

import com.darkrockstudios.apps.hammer.base.http.ServerEdit
import com.darkrockstudios.apps.hammer.common.data.ProjectDef
import com.darkrockstudios.apps.hammer.common.fileio.okio.toOkioPath
import io.github.aakira.napier.Napier
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.IOException
import okio.Path
import kotlin.time.Instant

/**
 * "Last edited by" (Little Dragon build): who last saved each entity of a shared book on the server, and
 * when, as the server reported it on the entity's last download or accepted upload. Kept in the
 * project's `entity_edits.json`. Only a shared book's sync carries edits, so a book never shared has
 * no file.
 */
class EntityEditsDatasource(
	private val projectDef: ProjectDef,
	private val fileSystem: FileSystem,
	private val json: Json,
) {
	private val lock = Mutex()

	suspend fun get(entityId: Int): ServerEdit? = lock.withLock {
		load()[entityId]?.let { ServerEdit(it.by, it.at) }
	}

	suspend fun record(entityId: Int, edit: ServerEdit) = lock.withLock {
		val current = load()
		val stored = StoredEdit(edit.editorName, edit.editedAt)
		if (current[entityId] == stored) return@withLock
		save(current + (entityId to stored))
	}

	suspend fun remove(entityId: Int) = lock.withLock {
		val current = load()
		if (entityId !in current) return@withLock
		save(current - entityId)
	}

	private fun path(): Path = projectDef.path.toOkioPath() / FILE_NAME

	// A missing or unreadable file only loses the display line, so it reads as empty.
	@Suppress("SwallowedException")
	private fun load(): Map<Int, StoredEdit> {
		val path = path()
		return try {
			if (!fileSystem.exists(path)) return emptyMap()
			fileSystem.read(path) { json.decodeFromString<StoredEdits>(readUtf8()).edits }
		} catch (e: SerializationException) {
			emptyMap()
		} catch (e: IOException) {
			emptyMap()
		}
	}

	private fun save(edits: Map<Int, StoredEdit>) {
		try {
			fileSystem.write(path()) { writeUtf8(json.encodeToString(StoredEdits(edits))) }
		} catch (e: IOException) {
			Napier.w("Could not record who last edited entities of '${projectDef.name}'", e)
		}
	}

	@Serializable
	private data class StoredEdits(val edits: Map<Int, StoredEdit> = emptyMap())

	@Serializable
	private data class StoredEdit(val by: String, val at: Instant)

	companion object {
		const val FILE_NAME = "entity_edits.json"
	}
}
