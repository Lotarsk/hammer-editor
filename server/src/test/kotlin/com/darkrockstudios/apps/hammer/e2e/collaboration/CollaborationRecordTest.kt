package com.darkrockstudios.apps.hammer.e2e.collaboration

import com.darkrockstudios.apps.hammer.Collaboration_event
import com.darkrockstudios.apps.hammer.base.http.ApiAccessEnd
import com.darkrockstudios.apps.hammer.base.http.ApiCollaborationEvent
import com.darkrockstudios.apps.hammer.base.http.ApiCopyPolicy
import com.darkrockstudios.apps.hammer.base.http.ApiCopyReport
import com.darkrockstudios.apps.hammer.base.http.ApiLeaveRequest
import com.darkrockstudios.apps.hammer.base.http.ApiLeaveResponse
import com.darkrockstudios.apps.hammer.base.http.CollaborationErrorCode
import com.darkrockstudios.apps.hammer.base.http.CreateProjectResponse
import com.darkrockstudios.apps.hammer.base.http.HEADER_SYNC_ID
import com.darkrockstudios.apps.hammer.base.http.HttpResponseError
import com.darkrockstudios.apps.hammer.base.http.Token
import com.darkrockstudios.apps.hammer.database.UserDataPurgeDao
import com.darkrockstudios.apps.hammer.project.ProjectMemberRepository
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.headers
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.net.URLEncoder
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.uuid.Uuid

/**
 * The collaboration record and copy policy (Little Dragon build, migration 18): every event recorded with
 * names, reasons and policy; append-only; kept after the project's and an account's deletion.
 */
class CollaborationRecordTest : CollaborationE2eBase() {

	private fun events(): List<Collaboration_event> =
		database().serverDatabase.collaborationEventQueries.selectForProject(projectId).executeAsList()

	private fun eventNames(): List<String> = events().map { it.event }

	private fun memberPolicy(): String? =
		database().serverDatabase.projectMemberQueries.getMemberPolicy(projectRowId(), memberId).executeAsOneOrNull()

	private fun isMember(): Boolean =
		database().serverDatabase.projectMemberQueries.isMember(projectRowId(), memberId).executeAsOne()

	private fun form(vararg fields: Pair<String, String>) =
		fields.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }

	private suspend fun HttpClient.hxPost(path: String, body: String = ""): HttpResponse =
		post(route(path)) {
			header("HX-Request", "true")
			contentType(ContentType.Application.FormUrlEncoded)
			setBody(body)
		}

	private suspend fun HttpClient.hxDelete(path: String): HttpResponse =
		delete(route(path)) { header("HX-Request", "true") }

	private suspend fun HttpClient.webInvite(invitee: String, policy: String = "delete") =
		hxPost("story/$segment/coauthors/invites", form("email" to invitee, "copyPolicy" to policy))

	private fun inviteId(): Long =
		database().serverDatabase.projectInviteQueries.getInvitesForProject(projectRowId()).executeAsList().single().id

	private suspend fun HttpClient.apiAccept(userId: Long, token: Token, inviteId: Long): HttpResponse =
		post(api("projects/$userId/invitation/$inviteId/accept")) { auth(token) }

	private suspend fun HttpClient.apiLeave(userId: Long, token: Token, reason: String): HttpResponse =
		post(api("projects/$userId/shared/$projectId/leave")) {
			auth(token)
			contentType(ContentType.Application.Json)
			setBody(ApiLeaveRequest(reason))
		}

	private suspend fun HttpClient.apiReport(userId: Long, token: Token, kept: Boolean): HttpResponse =
		post(api("projects/$userId/shared/$projectId/copy")) {
			auth(token)
			contentType(ContentType.Application.Json)
			setBody(ApiCopyReport(kept))
		}

	private suspend fun HttpClient.apiEvents(userId: Long, token: Token): HttpResponse =
		get(api("projects/$userId/collaboration/$projectId/events")) { auth(token) }

	/** Invites the member by email with [policy] on the web, and accepts in the app. */
	private suspend fun join(policy: String = "delete") {
		login(ownerEmail, password).use { assertEquals(HttpStatusCode.OK, it.webInvite(memberEmail, policy).status) }
		assertEquals(HttpStatusCode.OK, client().apiAccept(memberId, memberToken, inviteId()).status)
	}

	@Test
	fun `the owner's first sync of a project starts its record`(): Unit = runBlocking {
		seed(createProject = false)
		val newId = Uuid.random().toString()

		client().apply {
			val syncId = beginAccountSync(ownerId, ownerToken).syncId
			val created = post(api("projects/$ownerId/create")) {
				auth(ownerToken)
				headers { append(HEADER_SYNC_ID, syncId) }
				parameter("projectId", newId)
				parameter("projectName", "Fresh Book")
			}
			assertFalse(created.body<CreateProjectResponse>().alreadyExisted)
			endAccountSync(ownerId, ownerToken, syncId)
		}

		val record = database().serverDatabase.collaborationEventQueries.selectForProject(newId).executeAsList()
		assertEquals(listOf("project_created"), record.map { it.event })
		assertEquals(ownerPen, record.single().owner_name)
		val createdAt = database().serverDatabase.projectQueries.getProjectByUuid(newId).executeAsOne().created_at
		assertTrue(createdAt <= Clock.System.now())
	}

	@Test
	fun `inviting by email or pen name records the invite and its policy`(): Unit = runBlocking {
		seed()

		login(ownerEmail, password).use { owner ->
			assertEquals(HttpStatusCode.OK, owner.webInvite(memberPen, "keep").status)
			assertEquals(HttpStatusCode.OK, owner.webInvite("nobody@test.com").status)
		}

		val invited = events()
		assertEquals(listOf("invited", "invited"), invited.map { it.event })
		assertEquals(memberPen, invited[0].subject_name)
		assertEquals(memberId, invited[0].subject_id)
		assertEquals("keep", invited[0].copy_policy)
		assertEquals("nobody@test.com", invited[1].subject_name)
		assertNull(invited[1].subject_id)
		assertEquals("delete", invited[1].copy_policy)
		assertEquals(projectName, invited[0].project_name)
		assertEquals(ownerPen, invited[0].owner_name)
		assertEquals(ownerId, invited[0].actor_id)

		val policies = database().serverDatabase.projectInviteQueries.getInvitesForProject(projectRowId())
			.executeAsList().map { it.copy_policy }
		assertEquals(listOf("keep", "delete"), policies)
	}

	@Test
	fun `revoking and declining are recorded`(): Unit = runBlocking {
		seed()
		login(ownerEmail, password).use { owner ->
			owner.webInvite("nobody@test.com")
			assertEquals(HttpStatusCode.OK, owner.hxDelete("story/$segment/coauthors/invites/${inviteId()}").status)
			owner.webInvite(memberEmail)
		}
		client().apply {
			assertEquals(HttpStatusCode.OK, post(api("projects/$memberId/invitation/${inviteId()}/decline")) { auth(memberToken) }.status)
		}

		assertEquals(listOf("invited", "invite_revoked", "invited", "invite_declined"), eventNames())
		val declined = events().last()
		assertEquals(memberPen, declined.subject_name)
		assertEquals(memberId, declined.actor_id)
	}

	@Test
	fun `accepting carries the invite's policy over to the membership`(): Unit = runBlocking {
		seed()
		join(policy = "keep")

		assertEquals("keep", memberPolicy())
		val joined = events().last()
		assertEquals("joined", joined.event)
		assertEquals(memberPen, joined.subject_name)
		assertEquals("keep", joined.copy_policy)

		// The shared project is listed with its policy.
		val listed = client().beginAccountSync(memberId, memberToken).projects.single()
		assertEquals(ApiCopyPolicy.KEEP, listed.copyPolicy)
	}

	@Test
	fun `the owner changes the policy later, recorded only when it changes`(): Unit = runBlocking {
		seed()
		join()

		login(ownerEmail, password).use { owner ->
			val page = owner.get(route("story/$segment")).bodyAsText()
			assertContains(page, "Their copy is deleted from their devices")

			val path = "story/$segment/coauthors/members/$memberId/policy"
			assertEquals(HttpStatusCode.OK, owner.hxPost(path, form("copyPolicy" to "keep", "reason" to "Signed an agreement")).status)
			assertEquals(HttpStatusCode.OK, owner.hxPost(path, form("copyPolicy" to "keep")).status)
		}

		assertEquals("keep", memberPolicy())
		val changes = events().filter { it.event == "copy_policy_changed" }
		assertEquals(1, changes.size)
		assertEquals("keep", changes.single().copy_policy)
		assertEquals("Signed an agreement", changes.single().reason)
		assertEquals(ownerId, changes.single().actor_id)
	}

	@Test
	fun `removal requires a reason, warns, and records reason and policy`(): Unit = runBlocking {
		seed()
		join()

		login(ownerEmail, password).use { owner ->
			val dialog = owner.get(route("story/$segment/coauthors/members/$memberId/remove-dialog")) {
				header("HX-Request", "true")
			}.bodyAsText()
			assertContains(dialog, "has not synced yet will be lost")
			assertContains(dialog, "Their copy is deleted from their devices")

			val refused = owner.hxDelete("story/$segment/coauthors/members/$memberId")
			assertEquals(HttpStatusCode.BadRequest, refused.status)
			assertContains(refused.bodyAsText(), "A reason is required")
			assertTrue(isMember())

			val tooLong = owner.hxDelete("story/$segment/coauthors/members/$memberId?reason=${"x".repeat(501)}")
			assertEquals(HttpStatusCode.BadRequest, tooLong.status)

			val choice = URLEncoder.encode("Our agreement has ended", "UTF-8")
			val removed = owner.hxDelete("story/$segment/coauthors/members/$memberId?reasonChoice=$choice&reason=See+email")
			assertEquals(HttpStatusCode.OK, removed.status)
		}

		assertFalse(isMember())
		val removed = events().last()
		assertEquals("removed", removed.event)
		assertEquals("Our agreement has ended: See email", removed.reason)
		assertEquals("delete", removed.copy_policy)
		assertEquals(memberPen, removed.subject_name)
		assertEquals(ownerId, removed.actor_id)
	}

	@Test
	fun `leaving on the website requires a reason and records it with the policy`(): Unit = runBlocking {
		seed()
		join(policy = "keep")

		login(memberEmail, password).use { member ->
			val dialog = member.get(route("story/$segment/leave-dialog")) { header("HX-Request", "true") }.bodyAsText()
			assertContains(dialog, "You may keep your copy")

			val refused = member.hxPost("story/$segment/leave")
			assertEquals(HttpStatusCode.BadRequest, refused.status)
			assertTrue(isMember())

			assertEquals(HttpStatusCode.NoContent, member.hxPost("story/$segment/leave", form("reason" to "Too busy")).status)
		}

		val left = events().last()
		assertEquals("left", left.event)
		assertEquals("Too busy", left.reason)
		assertEquals("keep", left.copy_policy)
		assertEquals(memberId, left.actor_id)
	}

	@Test
	fun `leaving from the app requires a reason and answers the policy`(): Unit = runBlocking {
		seed()
		join()

		client().apply {
			val refused = apiLeave(memberId, memberToken, "   ")
			assertEquals(HttpStatusCode.BadRequest, refused.status)
			assertEquals(CollaborationErrorCode.REASON_REQUIRED, refused.body<HttpResponseError>().errorCode)
			assertTrue(isMember())

			val left = apiLeave(memberId, memberToken, "Finished my chapters")
			assertEquals(HttpStatusCode.OK, left.status)
			assertEquals(ApiCopyPolicy.DELETE, left.body<ApiLeaveResponse>().copyPolicy)

			assertEquals(HttpStatusCode.Forbidden, apiLeave(memberId, memberToken, "Again").status)
		}
		assertEquals("Finished my chapters", events().last().reason)
	}

	@Test
	fun `an ended access is listed per device until that device reports what it did`(): Unit = runBlocking {
		seed()
		join()
		val secondDevice = token(memberId, "member-laptop")

		login(ownerEmail, password).use {
			it.hxDelete("story/$segment/coauthors/members/$memberId?reason=Finished")
		}

		client().apply {
			val ended = beginAccountSync(memberId, memberToken).also { endAccountSync(memberId, memberToken, it.syncId) }
				.endedAccess.single()
			assertEquals(ApiAccessEnd.REMOVED, ended.ended)
			assertEquals("Finished", ended.reason)
			assertEquals(ApiCopyPolicy.DELETE, ended.copyPolicy)
			assertEquals(ownerPen, ended.ownerName)
			assertEquals(projectName, ended.projectName)

			assertEquals(HttpStatusCode.OK, apiReport(memberId, memberToken, kept = false).status)
			assertEquals(HttpStatusCode.OK, apiReport(memberId, memberToken, kept = false).status)

			assertTrue(beginAccountSync(memberId, memberToken).also { endAccountSync(memberId, memberToken, it.syncId) }.endedAccess.isEmpty())
			assertEquals(1, beginAccountSync(memberId, secondDevice).also { endAccountSync(memberId, secondDevice, it.syncId) }.endedAccess.size)

			// The owner never sees their own project as ended.
			assertTrue(beginAccountSync(ownerId, ownerToken).also { endAccountSync(ownerId, ownerToken, it.syncId) }.endedAccess.isEmpty())
		}

		val reports = events().filter { it.event == "copy_deleted" }
		assertEquals(1, reports.size)
		assertEquals("member-install", reports.single().device)
		assertEquals(memberId, reports.single().subject_id)
	}

	@Test
	fun `a copy report needs an ended access, and a rejoin clears the ending`(): Unit = runBlocking {
		seed()
		join()

		client().apply {
			val refused = apiReport(memberId, memberToken, kept = true)
			assertEquals(HttpStatusCode.Conflict, refused.status)
			assertEquals(CollaborationErrorCode.ACCESS_NOT_ENDED, refused.body<HttpResponseError>().errorCode)
			apiLeave(memberId, memberToken, "Short break")
		}
		join()

		client().apply {
			assertTrue(beginAccountSync(memberId, memberToken).also { endAccountSync(memberId, memberToken, it.syncId) }.endedAccess.isEmpty())
			assertEquals(HttpStatusCode.Conflict, apiReport(memberId, memberToken, kept = true).status)
		}
	}

	@Test
	fun `the owner deleting the project ends access with each policy, and the record survives`(): Unit = runBlocking {
		seed()
		join(policy = "keep")

		client().apply {
			val syncId = beginAccountSync(ownerId, ownerToken).syncId
			val deleted = post(api("projects/$ownerId/delete")) {
				auth(ownerToken)
				headers { append(HEADER_SYNC_ID, syncId) }
				parameter("projectId", projectId)
			}
			assertEquals(HttpStatusCode.OK, deleted.status)
			endAccountSync(ownerId, ownerToken, syncId)

			val ended = beginAccountSync(memberId, memberToken).also { endAccountSync(memberId, memberToken, it.syncId) }
				.endedAccess.single()
			assertEquals(ApiAccessEnd.PROJECT_DELETED, ended.ended)
			assertEquals(ApiCopyPolicy.KEEP, ended.copyPolicy)

			assertEquals(HttpStatusCode.OK, apiReport(memberId, memberToken, kept = true).status)

			// The owner still reads the whole record of a deleted project.
			val record = apiEvents(ownerId, ownerToken).body<List<ApiCollaborationEvent>>()
			assertEquals(listOf("invited", "joined", "project_deleted", "copy_kept"), record.map { it.event })
		}
		assertTrue(database().serverDatabase.projectQueries.getProjectByUuid(projectId).executeAsOneOrNull() == null)
	}

	@Test
	fun `the owner reads the whole record, a co-author only their own rows, anyone else nothing`(): Unit = runBlocking {
		seed()
		join()
		login(ownerEmail, password).use { it.webInvite("nobody@test.com") }

		client().apply {
			val owners = apiEvents(ownerId, ownerToken)
			assertEquals(HttpStatusCode.OK, owners.status)
			assertEquals(listOf("invited", "joined", "invited"), owners.body<List<ApiCollaborationEvent>>().map { it.event })

			val members = apiEvents(memberId, memberToken).body<List<ApiCollaborationEvent>>()
			assertEquals(listOf("invited", "joined"), members.map { it.event })
			assertTrue(members.all { it.subjectId == memberId })

			assertEquals(HttpStatusCode.Forbidden, apiEvents(otherId, otherToken).status)
		}
	}

	@Test
	fun `account deletion keeps the record, names frozen, and ends a deleted owner's projects`(): Unit = runBlocking {
		seed()
		join()
		val before = events().size

		// The owner's account is purged: its projects go, and the record says so for the co-author.
		database().serverDatabase.accountQueries.markDeleted(Clock.System.now(), ownerId)
		assertTrue(UserDataPurgeDao(database()).purgeUserData(ownerId))

		val record = events()
		assertEquals(before + 1, record.size)
		val ended = record.last()
		assertEquals("project_deleted", ended.event)
		assertEquals(ownerPen, ended.owner_name)
		assertEquals(memberPen, ended.subject_name)
		assertEquals("delete", ended.copy_policy)
		assertTrue(record.all { it.owner_name == ownerPen }, "Names stay as they were")
	}

	@Test
	fun `an older app's leave works as upstream's and the record says no reason was given`(): Unit = runBlocking {
		seed()
		join(policy = "keep")

		client().apply {
			// Upstream's own route: a co-author's account-sync delete of a shared project is a leave.
			val syncId = beginAccountSync(memberId, memberToken).syncId
			val left = post(api("projects/$memberId/delete")) {
				auth(memberToken)
				headers { append(HEADER_SYNC_ID, syncId) }
				parameter("projectId", projectId)
			}
			assertEquals(HttpStatusCode.OK, left.status)
			endAccountSync(memberId, memberToken, syncId)
		}

		assertFalse(isMember())
		val event = events().last()
		assertEquals("left", event.event)
		assertEquals(ProjectMemberRepository.REASON_OLDER_APP, event.reason)
		assertEquals("keep", event.copy_policy)
	}

	@Test
	fun `a co-author deleting their account leaves every shared project, recorded under their pen name`(): Unit =
		runBlocking {
			seed()
			join(policy = "keep")

			login(memberEmail, password).use { member ->
				val deleted = member.hxPost("dashboard/delete-account", form("confirmEmail" to memberEmail))
				assertEquals(HttpStatusCode.NoContent, deleted.status)
			}

			assertFalse(isMember())
			val event = events().last()
			assertEquals("left", event.event)
			assertEquals(ProjectMemberRepository.REASON_ACCOUNT_DELETED, event.reason)
			assertEquals(memberPen, event.subject_name)
			assertEquals("keep", event.copy_policy)

			// The owner's project and its record are untouched.
			assertTrue(database().serverDatabase.projectQueries.getProjectByUuid(projectId).executeAsOneOrNull() != null)
		}

	@Test
	fun `an invitee deleting their account ends the invite, recorded`(): Unit = runBlocking {
		seed()
		login(ownerEmail, password).use { assertEquals(HttpStatusCode.OK, it.webInvite(memberEmail).status) }

		login(memberEmail, password).use { member ->
			assertEquals(
				HttpStatusCode.NoContent,
				member.hxPost("dashboard/delete-account", form("confirmEmail" to memberEmail)).status,
			)
		}

		assertTrue(
			database().serverDatabase.projectInviteQueries.getInvitesForProject(projectRowId()).executeAsList().isEmpty()
		)
		val event = events().last()
		assertEquals("invite_declined", event.event)
		assertEquals(ProjectMemberRepository.REASON_ACCOUNT_DELETED, event.reason)
		assertEquals(memberPen, event.subject_name)
	}
}
