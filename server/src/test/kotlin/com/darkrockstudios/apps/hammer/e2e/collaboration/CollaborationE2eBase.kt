package com.darkrockstudios.apps.hammer.e2e.collaboration

import com.darkrockstudios.apps.hammer.base.http.ApiProjectEntity
import com.darkrockstudios.apps.hammer.base.http.BeginProjectsSyncResponse
import com.darkrockstudios.apps.hammer.base.http.ClientEntityState
import com.darkrockstudios.apps.hammer.base.http.HAMMER_PROTOCOL_HEADER
import com.darkrockstudios.apps.hammer.base.http.HAMMER_PROTOCOL_VERSION
import com.darkrockstudios.apps.hammer.base.http.HEADER_ENTITY_HASH
import com.darkrockstudios.apps.hammer.base.http.HEADER_ENTITY_TYPE
import com.darkrockstudios.apps.hammer.base.http.HEADER_ORIGINAL_HASH
import com.darkrockstudios.apps.hammer.base.http.HEADER_SYNC_ID
import com.darkrockstudios.apps.hammer.base.http.ProjectSynchronizationBegan
import com.darkrockstudios.apps.hammer.base.http.Token
import com.darkrockstudios.apps.hammer.base.http.createJsonSerializer
import com.darkrockstudios.apps.hammer.e2e.util.E2eTestData
import com.darkrockstudios.apps.hammer.e2e.util.TestProject
import com.darkrockstudios.apps.hammer.e2e.util.WebEndToEndTest
import com.darkrockstudios.apps.hammer.frontend.utils.ProjectName
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.contentType
import io.ktor.utils.io.core.toByteArray
import korlibs.io.compression.compress
import korlibs.io.compression.deflate.GZIP
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

/**
 * The custom collaboration build's end-to-end fixtures: an owner, a co-author-to-be and a third
 * account, all whitelisted with pen names (the third has none), and one project of the owner's.
 */
abstract class CollaborationE2eBase : WebEndToEndTest() {

	protected val ownerEmail = "owner@test.com"
	protected val memberEmail = "member@test.com"
	protected val otherEmail = "other@test.com"
	protected val password = "password123!@#"
	protected val ownerPen = "Owner Pen"
	protected val memberPen = "Member Pen"
	protected val projectName = "Insurgency"
	protected val projectUuid: Uuid = Uuid.random()
	protected val projectId: String get() = projectUuid.toString()
	protected val segment: String get() = ProjectName.projectSegment(projectName, projectUuid.toString())

	protected val json = createJsonSerializer()

	protected var ownerId = 0L
	protected var memberId = 0L
	protected var otherId = 0L
	protected lateinit var ownerToken: Token
	protected lateinit var memberToken: Token
	protected lateinit var otherToken: Token

	protected fun accountId(email: String): Long =
		database().serverDatabase.accountQueries.findAccount(email).executeAsOne().id

	protected fun projectRowId(): Long =
		database().serverDatabase.projectQueries.getProjectByUuid(projectId).executeAsOne().id

	/** Starts the server and seeds the accounts and the owner's project. */
	protected fun seed(memberPenName: String? = memberPen, createProject: Boolean = true) {
		doStartServer()
		seedWhitelistedAccount(ownerEmail, password, penName = ownerPen)
		seedWhitelistedAccount(memberEmail, password, penName = memberPenName)
		seedWhitelistedAccount(otherEmail, password)
		ownerId = accountId(ownerEmail)
		memberId = accountId(memberEmail)
		otherId = accountId(otherEmail)
		if (createProject) {
			E2eTestData.createProject(TestProject(name = projectName, uuid = projectUuid, userId = ownerId), database())
		}
		ownerToken = token(ownerId, "owner-install")
		memberToken = token(memberId, "member-install")
		otherToken = token(otherId, "other-install")
	}

	protected fun token(userId: Long, installId: String): Token =
		E2eTestData.createAuthToken(userId, installId, database = database(), tokenHasher = tokenHasher())

	/** Makes [userId] a co-author directly, as upstream's own tests do. */
	protected fun addMember(userId: Long = memberId) {
		database().serverDatabase.projectMemberQueries.insertMember(projectRowId(), userId)
	}

	protected fun HttpRequestBuilder.auth(token: Token) = headers {
		append(HAMMER_PROTOCOL_HEADER, HAMMER_PROTOCOL_VERSION.toString())
		append("Authorization", "Bearer ${token.auth}")
	}

	protected suspend fun HttpClient.beginAccountSync(userId: Long, token: Token): BeginProjectsSyncResponse {
		val response = post(api("projects/$userId/begin_sync")) { auth(token) }
		assertEquals(HttpStatusCode.OK, response.status)
		return response.body()
	}

	protected suspend fun HttpClient.endAccountSync(userId: Long, token: Token, syncId: String) {
		post(api("projects/$userId/end_sync")) {
			auth(token)
			headers { append(HEADER_SYNC_ID, syncId) }
		}
	}

	protected suspend fun HttpClient.beginProjectSync(userId: Long, token: Token): ProjectSynchronizationBegan {
		val response = post(api("project/$userId/$projectId/begin_sync")) {
			auth(token)
			contentType(ContentType.Application.OctetStream)
			val state = json.encodeToString(ClientEntityState.serializer(), ClientEntityState(entities = emptySet()))
			setBody(state.toByteArray().compress(GZIP))
		}
		assertEquals(HttpStatusCode.OK, response.status)
		return response.body()
	}

	protected suspend fun HttpClient.endProjectSync(userId: Long, token: Token, began: ProjectSynchronizationBegan) {
		val response = post(api("project/$userId/$projectId/end_sync")) {
			auth(token)
			headers { append(HEADER_SYNC_ID, began.syncId) }
			contentType(ContentType.Application.FormUrlEncoded)
			setBody(FormDataContent(Parameters.build { append("lastId", began.lastId.toString()) }))
		}
		assertEquals(HttpStatusCode.OK, response.status)
	}

	protected suspend fun HttpClient.upload(
		userId: Long,
		token: Token,
		syncId: String,
		entity: ApiProjectEntity.SceneEntity,
		originalHash: String? = null,
	): HttpResponse = post(api("project/$userId/$projectId/upload_entity/${entity.id}")) {
		auth(token)
		headers {
			append(HEADER_SYNC_ID, syncId)
			append(HEADER_ENTITY_TYPE, entity.type.toString())
			if (originalHash != null) append(HEADER_ORIGINAL_HASH, originalHash)
		}
		contentType(ContentType.Application.Json)
		setBody(entity)
	}

	protected suspend fun HttpClient.download(
		userId: Long,
		token: Token,
		syncId: String,
		entityId: Int,
		localHash: String? = null,
	): HttpResponse = get(api("project/$userId/$projectId/download_entity/$entityId")) {
		auth(token)
		headers {
			append(HEADER_SYNC_ID, syncId)
			if (localHash != null) append(HEADER_ENTITY_HASH, localHash)
		}
	}

	protected fun scene(id: Int, text: String) =
		E2eTestData.createTestScene(id).copy(content = text)
}
