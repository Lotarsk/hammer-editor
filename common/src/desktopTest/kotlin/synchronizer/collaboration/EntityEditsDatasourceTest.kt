package synchronizer.collaboration

import com.darkrockstudios.apps.hammer.base.ProjectId
import com.darkrockstudios.apps.hammer.base.http.ServerEdit
import com.darkrockstudios.apps.hammer.common.data.ProjectDef
import com.darkrockstudios.apps.hammer.common.data.sync.projectsync.EntityEditsDatasource
import com.darkrockstudios.apps.hammer.common.fileio.okio.toHPath
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.time.Instant

/** "Last edited by" (Little Dragon build): the per-entity record a shared book keeps on this device. */
class EntityEditsDatasourceTest {
	private val fileSystem = FakeFileSystem()
	private val projectPath = "/projects/Shared Book".toPath()
	private val projectDef = ProjectDef(ProjectId("p-1"), "Shared Book", projectPath.toHPath())
	private val json = Json { ignoreUnknownKeys = true }

	private fun datasource() = EntityEditsDatasource(projectDef, fileSystem, json)

	private val edit = ServerEdit("Zoë Vex", Instant.parse("2026-11-07T20:15:00Z"))

	@Test
	fun `an entity with no recorded edit has none`() = runTest {
		fileSystem.createDirectories(projectPath)
		assertNull(datasource().get(3))
		assertFalse(fileSystem.exists(projectPath / EntityEditsDatasource.FILE_NAME))
	}

	@Test
	fun `a recorded edit survives a new datasource`() = runTest {
		fileSystem.createDirectories(projectPath)
		datasource().record(3, edit)

		assertEquals(edit, datasource().get(3))
		assertNull(datasource().get(4))
	}

	@Test
	fun `a later edit replaces the earlier one, and removal forgets it`() = runTest {
		fileSystem.createDirectories(projectPath)
		val store = datasource()
		store.record(3, edit)
		val later = ServerEdit("Owner Pen", Instant.parse("2026-11-08T09:00:00Z"))
		store.record(3, later)
		assertEquals(later, store.get(3))

		store.remove(3)
		assertNull(store.get(3))
	}

	@Test
	fun `an unreadable file reads as empty`() = runTest {
		fileSystem.createDirectories(projectPath)
		fileSystem.write(projectPath / EntityEditsDatasource.FILE_NAME) { writeUtf8("not json") }

		assertNull(datasource().get(3))
		datasource().record(3, edit)
		assertEquals(edit, datasource().get(3))
	}
}
