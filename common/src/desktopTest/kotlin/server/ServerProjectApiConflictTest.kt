package server

import com.darkrockstudios.apps.hammer.base.ProjectId
import com.darkrockstudios.apps.hammer.base.http.ApiProjectEntity
import com.darkrockstudios.apps.hammer.base.http.ApiSceneType
import com.darkrockstudios.apps.hammer.base.http.HEADER_EDITED_AT
import com.darkrockstudios.apps.hammer.base.http.HEADER_EDITED_BY
import com.darkrockstudios.apps.hammer.base.http.ServerEdit
import com.darkrockstudios.apps.hammer.base.http.synchronizer.EntityConflictException
import com.darkrockstudios.apps.hammer.common.data.globalsettings.GlobalSettingsStore
import com.darkrockstudios.apps.hammer.common.data.globalsettings.ServerSettings
import com.darkrockstudios.apps.hammer.common.server.ServerProjectApi
import com.darkrockstudios.apps.hammer.common.util.DeviceLocaleResolver
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import com.darkrockstudios.apps.hammer.base.http.HEADER_ENTITY_TYPE
import com.darkrockstudios.apps.hammer.base.http.SaveEntityResponse
import io.ktor.serialization.kotlinx.json.json
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.BeforeEach
import org.koin.dsl.module
import utils.BaseTest
import utils.TestStrRes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Instant

/**
 * A 409 on upload carries the server's copy and who saved it; on a shared project an accepted upload
 * and a download carry the editor too ("last edited by", Little Dragon build).
 */
class ServerProjectApiConflictTest : BaseTest() {

	private lateinit var json: Json
	private lateinit var globalSettingsStore: GlobalSettingsStore

	private val scene = ApiProjectEntity.SceneEntity(
		id = 3,
		sceneType = ApiSceneType.Scene,
		name = "Server's",
		order = 0,
		path = emptyList(),
		content = "",
		outline = "",
		notes = "",
	)

	@BeforeEach
	override fun setup() {
		super.setup()
		json = Json { ignoreUnknownKeys = true }
		globalSettingsStore = mockk(relaxed = true)
		every { globalSettingsStore.serverSettings } returns ServerSettings(
			ssl = false,
			url = "example.com",
			email = "user@example.com",
			userId = 42L,
			bearerToken = "token",
			refreshToken = "refresh",
		)
		setupKoin(module { single { DeviceLocaleResolver() } })
	}

	private fun conflictingApi(extraHeaders: List<Pair<String, String>>): ServerProjectApi {
		val engine = MockEngine {
			respond(
				content = json.encodeToString(ApiProjectEntity.SceneEntity.serializer(), scene),
				status = HttpStatusCode.Conflict,
				headers = headersOf(
					*(listOf(HttpHeaders.ContentType to "application/json") + extraHeaders)
						.map { (name, value) -> name to listOf(value) }.toTypedArray()
				),
			)
		}
		val client = HttpClient(engine) { install(ContentNegotiation) { json(json) } }
		return ServerProjectApi(client, globalSettingsStore, json, TestStrRes())
	}

	@Test
	fun `a conflict says who saved the server's copy`() = runTest {
		val edit = ServerEdit("Zoë Vex", Instant.parse("2026-11-07T20:15:00Z"))
		val api = conflictingApi(edit.toHeaders().toList())

		val result = api.uploadEntity(ProjectId("p"), scene.copy(name = "Mine"), "hash", "sync-1", false)

		val conflict = assertIs<EntityConflictException.SceneConflictException>(result.exceptionOrNull())
		assertEquals(scene, conflict.entity)
		assertEquals(edit, conflict.serverEdit)
	}

	@Test
	fun `a conflict from a server that doesn't say has no editor`() = runTest {
		val api = conflictingApi(emptyList())

		val result = api.uploadEntity(ProjectId("p"), scene.copy(name = "Mine"), "hash", "sync-1", false)

		assertNull(assertIs<EntityConflictException>(result.exceptionOrNull()).serverEdit)
	}

	private fun answeringApi(status: HttpStatusCode, body: String, extraHeaders: List<Pair<String, String>>): ServerProjectApi {
		val engine = MockEngine {
			respond(
				content = body,
				status = status,
				headers = headersOf(
					*(listOf(HttpHeaders.ContentType to "application/json") + extraHeaders)
						.map { (name, value) -> name to listOf(value) }.toTypedArray()
				),
			)
		}
		val client = HttpClient(engine) { install(ContentNegotiation) { json(json) } }
		return ServerProjectApi(client, globalSettingsStore, json, TestStrRes())
	}

	@Test
	fun `an accepted upload to a shared book says who the server now records`() = runTest {
		val edit = ServerEdit("Zoë Vex", Instant.parse("2026-11-07T20:15:00Z"))
		val api = answeringApi(
			HttpStatusCode.OK,
			json.encodeToString(SaveEntityResponse.serializer(), SaveEntityResponse(true)),
			edit.toHeaders().toList(),
		)

		val result = api.uploadEntity(ProjectId("p"), scene, "hash", "sync-1", false)

		assertEquals(edit, result.getOrThrow().serverEdit)
	}

	@Test
	fun `a download of a shared book's entity carries its last editor`() = runTest {
		val edit = ServerEdit("Owner Pen", Instant.parse("2026-11-08T09:00:00Z"))
		val api = answeringApi(
			HttpStatusCode.OK,
			json.encodeToString(ApiProjectEntity.SceneEntity.serializer(), scene),
			edit.toHeaders().toList() + (HEADER_ENTITY_TYPE to ApiProjectEntity.Type.SCENE.name),
		)

		val result = api.downloadEntity(ProjectId("p"), scene.id, null, "sync-1")

		assertEquals(scene, result.getOrThrow().entity)
		assertEquals(edit, result.getOrThrow().serverEdit)
	}

	@Test
	fun `a download without the headers has no editor`() = runTest {
		val api = answeringApi(
			HttpStatusCode.OK,
			json.encodeToString(ApiProjectEntity.SceneEntity.serializer(), scene),
			listOf(HEADER_ENTITY_TYPE to ApiProjectEntity.Type.SCENE.name),
		)

		assertNull(api.downloadEntity(ProjectId("p"), scene.id, null, "sync-1").getOrThrow().serverEdit)
	}
}
