package com.darkrockstudios.apps.hammer.e2e.collaboration

import com.darkrockstudios.apps.hammer.base.http.HEADER_EDITED_AT
import com.darkrockstudios.apps.hammer.base.http.HEADER_EDITED_BY
import com.darkrockstudios.apps.hammer.base.http.ServerEdit
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** "Last edited by" (Little Dragon build): recorded on every accepted upload, reported on shared books. */
class LastEditedByTest : CollaborationE2eBase() {

	private fun HttpResponse.edit(): ServerEdit? =
		ServerEdit.fromHeaders(headers[HEADER_EDITED_BY], headers[HEADER_EDITED_AT])

	private fun storedEditor(entityId: Int): Long? =
		database().serverDatabase.storyEntityQueries.getEntity(ownerId, projectRowId(), entityId.toLong())
			.executeAsOne().edited_by

	@Test
	fun `every accepted upload records its caller, owner or co-author`(): Unit = runBlocking {
		seed()
		addMember()

		client().apply {
			val owner = beginProjectSync(ownerId, ownerToken)
			assertEquals(HttpStatusCode.OK, upload(ownerId, ownerToken, owner.syncId, scene(1, "owner's")).status)
			endProjectSync(ownerId, ownerToken, owner)
			assertEquals(ownerId, storedEditor(1))

			val member = beginProjectSync(memberId, memberToken)
			val response = upload(memberId, memberToken, member.syncId, scene(1, "member's"), scene(1, "owner's").hash())
			assertEquals(HttpStatusCode.OK, response.status)
			assertEquals(memberPen, response.edit()?.editorName)
			endProjectSync(memberId, memberToken, member)
			assertEquals(memberId, storedEditor(1))
		}
	}

	@Test
	fun `a shared book's download carries its last editor`(): Unit = runBlocking {
		seed()
		addMember()

		client().apply {
			val member = beginProjectSync(memberId, memberToken)
			upload(memberId, memberToken, member.syncId, scene(1, "member's"))
			endProjectSync(memberId, memberToken, member)

			val owner = beginProjectSync(ownerId, ownerToken)
			val download = download(ownerId, ownerToken, owner.syncId, 1)
			assertEquals(HttpStatusCode.OK, download.status)
			val edit = assertNotNull(download.edit())
			assertEquals(memberPen, edit.editorName)
			endProjectSync(ownerId, ownerToken, owner)
		}
	}

	@Test
	fun `a book never shared reports no editor`(): Unit = runBlocking {
		seed()

		client().apply {
			val owner = beginProjectSync(ownerId, ownerToken)
			val upload = upload(ownerId, ownerToken, owner.syncId, scene(1, "mine"))
			assertNull(upload.edit())
			assertNull(download(ownerId, ownerToken, owner.syncId, 1).edit())
			endProjectSync(ownerId, ownerToken, owner)
		}
	}

	@Test
	fun `a conflict names who saved the server's copy, by email without a pen name`(): Unit = runBlocking {
		seed(memberPenName = null)
		addMember()

		client().apply {
			val member = beginProjectSync(memberId, memberToken)
			upload(memberId, memberToken, member.syncId, scene(1, "member's"))
			endProjectSync(memberId, memberToken, member)

			val owner = beginProjectSync(ownerId, ownerToken)
			val refused = upload(ownerId, ownerToken, owner.syncId, scene(1, "owner's"), originalHash = "stale")
			assertEquals(HttpStatusCode.Conflict, refused.status)
			val edit = assertNotNull(refused.edit())
			assertEquals(memberEmail, edit.editorName)
			endProjectSync(ownerId, ownerToken, owner)
		}
	}

	@Test
	fun `the website shows the last edit to the owner and the co-author`(): Unit = runBlocking {
		seed()
		addMember()

		client().apply {
			val member = beginProjectSync(memberId, memberToken)
			upload(memberId, memberToken, member.syncId, scene(1, "member's"))
			endProjectSync(memberId, memberToken, member)
		}

		login(ownerEmail, password).use { owner ->
			assertContains(owner.get(route("story/$segment")).bodyAsText(), "Last edited by $memberPen on")
		}
		login(memberEmail, password).use { member ->
			assertContains(member.get(route("dashboard")).bodyAsText(), "Last edited by $memberPen on")
		}
	}

	@Test
	fun `the owner's panel shows no last edit before anyone joins`(): Unit = runBlocking {
		seed()

		client().apply {
			val owner = beginProjectSync(ownerId, ownerToken)
			upload(ownerId, ownerToken, owner.syncId, scene(1, "mine"))
			endProjectSync(ownerId, ownerToken, owner)
		}

		login(ownerEmail, password).use { owner ->
			assertFalse(owner.get(route("story/$segment")).bodyAsText().contains("Last edited by"))
		}
	}
}
