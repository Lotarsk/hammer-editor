package com.darkrockstudios.apps.hammer.e2e.collaboration

import com.darkrockstudios.apps.hammer.base.ProjectId
import com.darkrockstudios.apps.hammer.base.http.ApiCopyPolicy
import com.darkrockstudios.apps.hammer.base.http.ApiProjectDefinition
import com.darkrockstudios.apps.hammer.base.http.CollaborationErrorCode
import com.darkrockstudios.apps.hammer.base.http.HttpResponseError
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.net.URLEncoder
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Invitations answered in the app (Little Dragon build): listed in the account sync, accepted or declined. */
class InAppInvitationTest : CollaborationE2eBase() {

	private suspend fun ownerInvites(invitee: String, policy: String = "delete") {
		login(ownerEmail, password).use { owner ->
			val response = owner.post(route("story/$segment/coauthors/invites")) {
				header("HX-Request", "true")
				contentType(ContentType.Application.FormUrlEncoded)
				setBody("email=${URLEncoder.encode(invitee, "UTF-8")}&copyPolicy=$policy")
			}
			assertEquals(HttpStatusCode.OK, response.status)
		}
	}

	private fun isMember(): Boolean =
		database().serverDatabase.projectMemberQueries.isMember(projectRowId(), memberId).executeAsOne()

	@Test
	fun `the account sync lists pending invitations with their terms`(): Unit = runBlocking {
		seed()
		ownerInvites(memberPen, policy = "keep")

		client().apply {
			val listing = beginAccountSync(memberId, memberToken)
			endAccountSync(memberId, memberToken, listing.syncId)
			val invitation = listing.invitations.single()
			assertEquals(ProjectId(projectId), invitation.projectId)
			assertEquals(projectName, invitation.projectName)
			assertEquals(ownerId, invitation.ownerId)
			assertEquals(ownerPen, invitation.ownerName)
			assertEquals(ApiCopyPolicy.KEEP, invitation.copyPolicy)
			assertTrue(listing.projects.isEmpty())

			// The owner's own listing carries no invitation.
			assertTrue(beginAccountSync(ownerId, ownerToken).invitations.isEmpty())
		}
	}

	@Test
	fun `accepting in the app joins, inside an account sync, and lists the book`(): Unit = runBlocking {
		seed()
		ownerInvites(memberEmail)

		client().apply {
			val listing = beginAccountSync(memberId, memberToken)
			val inviteId = listing.invitations.single().inviteId

			val accepted = post(api("projects/$memberId/invitation/$inviteId/accept")) { auth(memberToken) }
			assertEquals(HttpStatusCode.OK, accepted.status)
			val project = accepted.body<ApiProjectDefinition>()
			assertEquals(ProjectId(projectId), project.uuid)
			assertEquals(ownerId, project.ownerId)
			assertEquals(ownerPen, project.ownerName)
			assertEquals(ApiCopyPolicy.DELETE, project.copyPolicy)
			endAccountSync(memberId, memberToken, listing.syncId)

			assertTrue(isMember())
			val next = beginAccountSync(memberId, memberToken)
			assertTrue(next.invitations.isEmpty())
			assertEquals(listOf(ProjectId(projectId)), next.projects.map { it.uuid })
			endAccountSync(memberId, memberToken, next.syncId)

			val again = post(api("projects/$memberId/invitation/$inviteId/accept")) { auth(memberToken) }
			assertEquals(HttpStatusCode.Gone, again.status)
			assertEquals(CollaborationErrorCode.INVITE_NOT_FOUND, again.body<HttpResponseError>().errorCode)
		}
	}

	@Test
	fun `declining in the app removes the invitation`(): Unit = runBlocking {
		seed()
		ownerInvites(memberEmail)

		client().apply {
			val inviteId = beginAccountSync(memberId, memberToken).also { endAccountSync(memberId, memberToken, it.syncId) }
				.invitations.single().inviteId
			assertEquals(HttpStatusCode.OK, post(api("projects/$memberId/invitation/$inviteId/decline")) { auth(memberToken) }.status)
			assertEquals(HttpStatusCode.Gone, post(api("projects/$memberId/invitation/$inviteId/decline")) { auth(memberToken) }.status)
			assertTrue(beginAccountSync(memberId, memberToken).invitations.isEmpty())
		}
		assertTrue(!isMember())
	}

	@Test
	fun `accepting needs a pen name, and only the invitee can answer`(): Unit = runBlocking {
		seed(memberPenName = null)
		ownerInvites(memberEmail)

		client().apply {
			val inviteId = beginAccountSync(memberId, memberToken).also { endAccountSync(memberId, memberToken, it.syncId) }
				.invitations.single().inviteId

			val noPenName = post(api("projects/$memberId/invitation/$inviteId/accept")) { auth(memberToken) }
			assertEquals(HttpStatusCode.Conflict, noPenName.status)
			assertEquals(CollaborationErrorCode.PEN_NAME_REQUIRED, noPenName.body<HttpResponseError>().errorCode)

			val stranger = post(api("projects/$otherId/invitation/$inviteId/accept")) { auth(otherToken) }
			assertEquals(HttpStatusCode.Gone, stranger.status)
			assertEquals(HttpStatusCode.Gone, post(api("projects/$otherId/invitation/$inviteId/decline")) { auth(otherToken) }.status)
		}
		assertTrue(!isMember())
	}
}
