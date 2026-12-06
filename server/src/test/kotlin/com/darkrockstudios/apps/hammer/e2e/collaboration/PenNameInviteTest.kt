package com.darkrockstudios.apps.hammer.e2e.collaboration

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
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
import kotlin.test.assertTrue

/** Inviting by pen name as well as email (Little Dragon build, migration 17). */
class PenNameInviteTest : CollaborationE2eBase() {

	private suspend fun HttpClient.invite(invitee: String): HttpResponse =
		post(route("story/$segment/coauthors/invites")) {
			header("HX-Request", "true")
			contentType(ContentType.Application.FormUrlEncoded)
			setBody("email=${URLEncoder.encode(invitee, "UTF-8")}")
		}

	private fun invites() =
		database().serverDatabase.projectInviteQueries.getInvitesForProject(projectRowId()).executeAsList()

	private fun penNames(): Map<Long, String> =
		database().serverDatabase.projectInvitePenNameQueries.getPenNamesForProject(projectRowId()).executeAsList()
			.associate { it.invite_id to it.pen_name }

	@Test
	fun `an invite by pen name is addressed to the account and shows the pen name to the owner`(): Unit = runBlocking {
		seed()

		login(ownerEmail, password).use { owner ->
			val response = owner.invite("member pen")
			assertEquals(HttpStatusCode.OK, response.status)
			val body = response.bodyAsText()
			assertContains(body, "Invitation added for member pen")
			assertContains(body, memberPen)
			assertFalse(body.contains(memberEmail), "The owner never sees the invitee's address")

			val invite = invites().single()
			assertEquals(memberEmail, invite.email)
			assertEquals(mapOf(invite.id to memberPen), penNames())

			assertFalse(owner.get(route("story/$segment")).bodyAsText().contains(memberEmail))
		}
	}

	@Test
	fun `the invitee finds a pen-name invite like any other and can accept it`(): Unit = runBlocking {
		seed()
		login(ownerEmail, password).use { it.invite(memberPen) }
		val inviteId = invites().single().id

		login(memberEmail, password).use { member ->
			assertContains(member.get(route("dashboard")).bodyAsText(), projectName)
			val accepted = member.post(route("dashboard/invites/$inviteId/accept")) { header("HX-Request", "true") }
			assertEquals(HttpStatusCode.OK, accepted.status)
		}
		assertTrue(database().serverDatabase.projectMemberQueries.isMember(projectRowId(), memberId).executeAsOne())
		assertTrue(penNames().isEmpty(), "The pen name goes with the accepted invite")
	}

	@Test
	fun `an unknown pen name, your own, or a member's is refused`(): Unit = runBlocking {
		seed()

		login(ownerEmail, password).use { owner ->
			val unknown = owner.invite("Nobody Here")
			assertEquals(HttpStatusCode.BadRequest, unknown.status)
			assertContains(unknown.bodyAsText(), "No writer on this server has that pen name")

			val own = owner.invite(ownerPen)
			assertEquals(HttpStatusCode.BadRequest, own.status)
			assertContains(own.bodyAsText(), "your own address")

			addMember()
			val member = owner.invite(memberPen)
			assertEquals(HttpStatusCode.BadRequest, member.status)
			assertContains(member.bodyAsText(), "already a co-author")
		}
		assertTrue(invites().isEmpty())
	}

	@Test
	fun `a pen name and the same writer's email make one invite`(): Unit = runBlocking {
		seed()

		login(ownerEmail, password).use { owner ->
			assertEquals(HttpStatusCode.OK, owner.invite(memberEmail).status)
			assertEquals(HttpStatusCode.OK, owner.invite(memberPen).status)
			// Invited by email first, so the owner already knew the address.
			assertContains(owner.get(route("story/$segment")).bodyAsText(), memberEmail)
		}
		assertEquals(1, invites().size)
	}
}
