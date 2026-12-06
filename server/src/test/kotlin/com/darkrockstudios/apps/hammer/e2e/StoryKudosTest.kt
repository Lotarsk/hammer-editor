package com.darkrockstudios.apps.hammer.e2e

import com.darkrockstudios.apps.hammer.e2e.util.E2eTestData
import com.darkrockstudios.apps.hammer.e2e.util.TestProject
import com.darkrockstudios.apps.hammer.e2e.util.WebEndToEndTest
import com.darkrockstudios.apps.hammer.frontend.utils.ProjectName
import com.darkrockstudios.apps.hammer.frontend.utils.SWAP_ERROR_HEADER
import com.darkrockstudios.apps.hammer.utils.TestClock
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.setCookie
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import java.net.URLEncoder
import kotlin.uuid.Uuid

/** Little Dragon build: kudos are chosen, then sent once with the Send button, into the story's tally. */
class StoryKudosTest : WebEndToEndTest() {

	private val testClock = TestClock(Clock.System)
	override val clock: Clock = testClock

	private val authorEmail = "jane@test.com"
	private val readerEmail = "reader@test.com"
	private val password = "password123!@#"
	private val penName = "JaneAuthor"
	private val projectNameText = "Insurgency"
	private val projectUuid = Uuid.random()
	private val segment = ProjectName.projectSegment(projectNameText, projectUuid.toString())

	private fun storyPath(query: String = ""): String = route("a/$penName/$segment$query")
	private fun kudosPath(): String = route("a/$penName/$segment/kudos")

	private fun accountId(email: String): Long =
		database().serverDatabase.accountQueries.findAccount(email).executeAsOne().id

	private fun projectRowId(): Long =
		database().serverDatabase.projectQueries.findProjectByName(accountId(authorEmail), projectNameText)
			.executeAsOne().id

	private val kudos get() = database().serverDatabase.storyKudosQueries

	private fun seedStory() = runBlocking {
		seedWhitelistedAccount(authorEmail, password, penName = penName)
		seedWhitelistedAccount(readerEmail, password)
		val authorId = accountId(authorEmail)
		E2eTestData.createProject(TestProject(name = projectNameText, uuid = projectUuid, userId = authorId), database())
		E2eTestData.insertEntity(
			userId = authorId,
			projectId = projectRowId(),
			entity = E2eTestData.createTestScene(1),
			testDatabase = database(),
			contentEncryptor = encryptor(),
		)
	}

	private fun grantAccess(password: String?) {
		database().serverDatabase.projectAccessQueries.insertAccess(
			project_id = projectRowId(),
			access_password = password,
			expires_at = null,
		)
	}

	private fun publishedStory(allowAnonymous: Boolean = false) {
		seedStory()
		grantAccess(password = null)
		if (allowAnonymous) kudos.allowAnonymous(projectRowId())
	}

	/** A reader's own browser: its own user-agent and cookie jar, from the same address as the others. */
	private fun browser(userAgent: String): HttpClient = HttpClient {
		install(HttpCookies)
		defaultRequest { header(HttpHeaders.UserAgent, userAgent) }
	}

	private suspend fun HttpClient.getFragment(): HttpResponse =
		get(kudosPath()) { header("HX-Request", "true") }

	private suspend fun HttpClient.postForm(path: String, form: String): HttpResponse =
		post(path) {
			header("HX-Request", "true")
			contentType(ContentType.Application.FormUrlEncoded)
			setBody(form)
		}

	private suspend fun HttpClient.sendKudos(vararg kinds: String): HttpResponse =
		postForm(kudosPath(), kinds.joinToString("&") { "kind=$it" })

	private suspend fun HttpClient.draft(kinds: List<String>, shown: List<String> = emptyList()): HttpResponse =
		postForm("${kudosPath()}/draft", (kinds.map { "kind=$it" } + shown.map { "shown=$it" }).joinToString("&"))

	private suspend fun HttpClient.sendComment(comment: String, name: String = "", vararg kinds: String): HttpResponse =
		postForm(
			kudosPath(),
			(kinds.map { "kind=$it" } + "comment=${URLEncoder.encode(comment, "UTF-8")}" +
				"name=${URLEncoder.encode(name, "UTF-8")}").joinToString("&"),
		)

	private fun storedComments(): List<String> =
		kudos.commentsForProject(projectRowId()).executeAsList().map { it.body }

	private fun sends(): Long = kudos.sendsForProject(projectRowId()).executeAsOne()

	private fun picks(): Map<String, Long> =
		kudos.tallyForProject(projectRowId(), listOf("prose", "plot", "voice", "moved_me", "made_me_laugh"))
			.executeAsList().associate { it.kind to it.picks }

	@Test
	fun `a public story page loads the kudos section but a private share does not`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = "secret")
		// A browser that keeps cookies: the ?p= link unlocks the share, then redirects to the clean URL.
		val privateShare = HttpClient { install(HttpCookies) }.get(storyPath("?p=secret")).bodyAsText()
		assertContains(privateShare, "story-content")
		assertFalse(privateShare.contains("story-kudos-slot"))

		grantAccess(password = null)
		assertContains(client().get(storyPath()).bodyAsText(), "story-kudos-slot")
	}

	@Test
	fun `with the switch off a signed-out reader sees a sign-in prompt and can't send`(): Unit = runBlocking {
		doStartServer()
		publishedStory()

		val response = client().getFragment()
		assertEquals(HttpStatusCode.OK, response.status)
		assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
		val body = response.bodyAsText()
		assertContains(body, "story-kudos__signin")
		assertContains(body, "fieldset class=\"story-kudos__group\" disabled")
		assertContains(body, "story-kudos__send\" disabled")

		val sent = client().sendKudos("prose").bodyAsText()
		assertContains(sent, "story-kudos__signin")
		assertContains(sent, "toast-info")
		assertEquals(0L, sends())
	}

	@Test
	fun `picking chips saves nothing until Send`(): Unit = runBlocking {
		doStartServer()
		publishedStory()

		login(readerEmail, password).use { reader ->
			val body = reader.draft(listOf("prose", "moved_me")).bodyAsText()
			assertContains(body, "value=\"prose\" checked")
			assertContains(body, "value=\"moved_me\" checked")
			assertContains(body, "name=\"shown\" value=\"prose\"")
			assertEquals(0L, sends())
			assertFalse(kudos.hasGiven(projectRowId(), accountId(readerEmail)).executeAsOne())
		}
	}

	@Test
	fun `a draft locks the rest once four craft chips are picked, and swaps a second reaction in`(): Unit =
		runBlocking {
			doStartServer()
			publishedStory()

			login(readerEmail, password).use { reader ->
				val full = reader.draft(listOf("prose", "plot", "pacing", "ending")).bodyAsText()
				assertContains(full, "value=\"voice\" disabled")
				assertFalse(full.contains("value=\"prose\" checked disabled"))
				assertFalse(full.contains("value=\"moved_me\" disabled"))

				val swapped = reader.draft(listOf("moved_me", "made_me_laugh"), shown = listOf("moved_me")).bodyAsText()
				assertContains(swapped, "value=\"made_me_laugh\" checked")
				assertFalse(swapped.contains("value=\"moved_me\" checked"))
			}
		}

	@Test
	fun `a signed-in reader sends once, ever, and then sees thanks`(): Unit = runBlocking {
		doStartServer()
		publishedStory()

		login(readerEmail, password).use { reader ->
			val response = reader.sendKudos("prose", "moved_me")
			assertEquals(HttpStatusCode.OK, response.status)
			assertContains(response.bodyAsText(), "story-kudos__thanks")
			assertEquals(1L, sends())
			assertEquals(mapOf("prose" to 1L, "moved_me" to 1L), picks())
			assertTrue(kudos.hasGiven(projectRowId(), accountId(readerEmail)).executeAsOne())

			// The block is never offered to that account again, on any day.
			testClock.advanceTime(3.days)
		}
		login(readerEmail, password).use { reader ->
			val fragment = reader.getFragment().bodyAsText()
			assertContains(fragment, "story-kudos__thanks")
			assertFalse(fragment.contains("story-kudos__form"))

			val again = reader.sendKudos("plot")
			assertContains(again.bodyAsText(), "toast-info")
			assertEquals(1L, sends())
			assertEquals(null, picks()["plot"])
		}
	}

	@Test
	fun `over-cap and empty sends are refused and keep the reader's draft`(): Unit = runBlocking {
		doStartServer()
		publishedStory()

		login(readerEmail, password).use { reader ->
			val overCap = reader.sendKudos("prose", "voice", "plot", "pacing", "ending")
			assertEquals(HttpStatusCode.BadRequest, overCap.status)
			val body = overCap.bodyAsText()
			assertContains(body, "value=\"prose\" checked")
			assertContains(body, "toast-error")
			assertEquals("true", overCap.headers[SWAP_ERROR_HEADER])

			assertEquals(HttpStatusCode.BadRequest, reader.sendKudos().status)
			assertEquals(0L, sends())
			assertFalse(kudos.hasGiven(projectRowId(), accountId(readerEmail)).executeAsOne())
		}
	}

	@Test
	fun `Jane and Tommy on one connection both send from their own browsers`(): Unit = runBlocking {
		doStartServer()
		publishedStory(allowAnonymous = true)

		browser("Jane's phone").use { jane ->
			browser("Tommy's laptop").use { tommy ->
				val janeSend = jane.sendKudos("prose")
				assertContains(janeSend.bodyAsText(), "story-kudos__thanks")
				assertNotNull(janeSend.setCookie().singleOrNull { it.name.startsWith("hammer_kudos_") })

				assertContains(tommy.sendKudos("prose", "made_me_laugh").bodyAsText(), "story-kudos__thanks")

				assertEquals(2L, sends())
				assertEquals(2L, picks()["prose"])

				// Each browser now sees thanks, by its cookie.
				assertContains(jane.getFragment().bodyAsText(), "story-kudos__thanks")
				assertContains(tommy.getFragment().bodyAsText(), "story-kudos__thanks")
			}
		}
	}

	@Test
	fun `an anonymous reader sends once a day, even without the cookie`(): Unit = runBlocking {
		doStartServer()
		publishedStory(allowAnonymous = true)

		// The default client keeps no cookies, so only the visitor hash stands in the way.
		assertContains(client().sendKudos("prose").bodyAsText(), "story-kudos__thanks")
		assertContains(client().getFragment().bodyAsText(), "story-kudos__thanks")
		val again = client().sendKudos("plot")
		assertContains(again.bodyAsText(), "toast-info")
		assertEquals(1L, sends())

		testClock.advanceTime(1.days)
		assertContains(client().getFragment().bodyAsText(), "story-kudos__form")
		assertContains(client().sendKudos("plot").bodyAsText(), "story-kudos__thanks")
		assertEquals(2L, sends())
	}

	@Test
	fun `a fourth send from one address within the hour is refused`(): Unit = runBlocking {
		doStartServer()
		publishedStory(allowAnonymous = true)

		for (i in 1..3) {
			browser("Browser $i").use { assertEquals(HttpStatusCode.OK, it.sendKudos("prose").status) }
		}
		browser("Browser 4").use { fourth ->
			val refused = fourth.sendKudos("prose")
			assertEquals(HttpStatusCode.TooManyRequests, refused.status)
			val body = refused.bodyAsText()
			assertContains(body, "toast-error")
			assertContains(body, "value=\"prose\" checked")
		}
		assertEquals(3L, sends())
	}

	@Test
	fun `turning the switch off requires sign-in again`(): Unit = runBlocking {
		doStartServer()
		publishedStory(allowAnonymous = true)

		assertContains(client().getFragment().bodyAsText(), "story-kudos__send\"")

		login(authorEmail, password).use { author ->
			val on = author.postForm(route("story/$segment/kudos-anonymous"), "anonymous=true")
			assertContains(on.bodyAsText(), "id=\"kudos-anonymous-input\"")
			assertTrue(kudos.allowsAnonymous(projectRowId()).executeAsOne())

			author.postForm(route("story/$segment/kudos-anonymous"), "")
			assertFalse(kudos.allowsAnonymous(projectRowId()).executeAsOne())
		}

		assertContains(client().getFragment().bodyAsText(), "story-kudos__signin")
		assertContains(client().sendKudos("prose").bodyAsText(), "toast-info")
		assertEquals(0L, sends())
	}

	@Test
	fun `the author sees a note instead of chips and cannot kudo their own story`(): Unit = runBlocking {
		doStartServer()
		publishedStory(allowAnonymous = true)

		login(authorEmail, password).use { author ->
			val fragment = author.getFragment().bodyAsText()
			assertContains(fragment, "story-kudos__note")
			assertFalse(fragment.contains("story-kudos__form"))

			assertEquals(HttpStatusCode.Forbidden, author.sendKudos("prose").status)
			assertEquals(0L, sends())
		}
	}

	@Test
	fun `private shares and opted-out stories serve no kudos`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = "secret")

		assertEquals(HttpStatusCode.NoContent, client().getFragment().status)

		grantAccess(password = null)
		kudos.optOut(projectRowId())

		assertEquals(HttpStatusCode.NoContent, client().getFragment().status)
		login(readerEmail, password).use { reader ->
			val response = reader.sendKudos("prose")
			assertEquals(HttpStatusCode.Conflict, response.status)
			assertContains(response.bodyAsText(), "fieldset class=\"story-kudos__group\" disabled")
			assertEquals(0L, sends())
		}
	}

	@Test
	fun `publishing swaps in the kudos panel, which counts kudos given`(): Unit = runBlocking {
		doStartServer()
		seedStory()

		login(authorEmail, password).use { author ->
			val unpublished = author.get(route("story/$segment")).bodyAsText()
			assertContains(unpublished, "id=\"kudos-panel\" hidden")

			val publish = author.post(route("story/$segment/publish")) { header("HX-Request", "true") }
			val body = publish.bodyAsText()
			assertContains(body, "id=\"kudos-panel\" hx-swap-oob=\"true\"")
			assertContains(body, "Let readers leave kudos")
			assertContains(body, "Allow kudos without signing in")
		}

		login(readerEmail, password).use { it.sendKudos("prose") }
		login(authorEmail, password).use { author ->
			val page = author.get(route("story/$segment")).bodyAsText()
			assertContains(page, "kudos given")
			assertContains(page, "reader-total__value\">1<")
		}
	}

	@Test
	fun `the author can turn kudos off and back on from the story page`(): Unit = runBlocking {
		doStartServer()
		publishedStory()

		login(authorEmail, password).use { author ->
			assertContains(author.get(route("story/$segment")).bodyAsText(), "id=\"kudos-panel\"")

			val off = author.postForm(route("story/$segment/kudos-enabled"), "")
			assertEquals(HttpStatusCode.OK, off.status)
			assertTrue(kudos.isOptedOut(projectRowId()).executeAsOne())

			author.postForm(route("story/$segment/kudos-enabled"), "enabled=true")
			assertFalse(kudos.isOptedOut(projectRowId()).executeAsOne())
		}
	}

	@Test
	fun `a comment without picks is sent, and only the author sees it, escaped`(): Unit = runBlocking {
		doStartServer()
		publishedStory(allowAnonymous = true)

		val sent = client().sendComment("Loved <b>this</b> & more", name = "Jane")
		assertEquals(HttpStatusCode.OK, sent.status)
		assertContains(sent.bodyAsText(), "story-kudos__thanks")
		assertEquals(listOf("Loved <b>this</b> & more"), storedComments())
		assertEquals(0L, sends())

		// Never on the public page or its kudos block.
		assertFalse(client().get(storyPath()).bodyAsText().contains("Loved"))
		browser("Someone else").use { assertFalse(it.getFragment().bodyAsText().contains("Loved")) }
		// Nor on the story's dashboard page for anyone but its owner.
		login(readerEmail, password).use { reader ->
			assertEquals(HttpStatusCode.NotFound, reader.get(route("story/$segment")).status)
		}

		login(authorEmail, password).use { author ->
			val page = author.get(route("story/$segment")).bodyAsText()
			assertContains(page, "Loved &lt;b&gt;this&lt;/b&gt; &amp; more")
			assertFalse(page.contains("<b>this</b>"))
			assertContains(page, "kudos-comment__name\">Jane<")
		}
	}

	@Test
	fun `an anonymous comment shows as anonymous`(): Unit = runBlocking {
		doStartServer()
		publishedStory()

		login(readerEmail, password).use { it.sendComment("No name here", name = "", "prose") }
		login(authorEmail, password).use { author ->
			val page = author.get(route("story/$segment")).bodyAsText()
			assertContains(page, "kudos-comment__name--anonymous\">Anonymous<")
			// The signed-in reader's account name is never filled in for them.
			assertFalse(page.contains(readerEmail))
		}
	}

	@Test
	fun `a link refuses the whole send and keeps the draft`(): Unit = runBlocking {
		doStartServer()
		publishedStory()

		login(readerEmail, password).use { reader ->
			val refused = reader.sendComment("Great! www.example.org", name = "", "prose")
			assertEquals(HttpStatusCode.BadRequest, refused.status)
			val body = refused.bodyAsText()
			assertContains(body, "Links aren")
			assertContains(body, "Great! www.example.org</textarea>")
			assertContains(body, "value=\"prose\" checked")

			val namedLink = reader.sendComment("Lovely", name = "shop.example.com", "prose")
			assertEquals(HttpStatusCode.BadRequest, namedLink.status)

			assertEquals(emptyList(), storedComments())
			assertEquals(0L, sends())
			assertFalse(kudos.hasGiven(projectRowId(), accountId(readerEmail)).executeAsOne())
		}
	}

	@Test
	fun `a comment over 1000 characters is refused`(): Unit = runBlocking {
		doStartServer()
		publishedStory()

		login(readerEmail, password).use { reader ->
			assertEquals(HttpStatusCode.BadRequest, reader.sendComment("x".repeat(1001)).status)
			assertEquals(emptyList(), storedComments())
			assertEquals(HttpStatusCode.OK, reader.sendComment("x".repeat(1000)).status)
			assertEquals(1, storedComments().size)
		}
	}

	@Test
	fun `the author sees how many comments are new since the last visit, and can delete one`(): Unit =
		runBlocking {
			doStartServer()
			publishedStory(allowAnonymous = true)

			browser("A").use { it.sendComment("First comment") }
			testClock.advanceTime(1.minutes)
			browser("B").use { it.sendComment("Second comment") }

			login(authorEmail, password).use { author ->
				val first = author.get(route("story/$segment")).bodyAsText()
				assertContains(first, "2 new since your last visit")
				assertTrue(first.indexOf("Second comment") < first.indexOf("First comment"), "newest first")
				assertEquals(2, Regex("kudos-comment--new").findAll(first).count())

				// Deleting within the visit keeps this visit's marks.
				val id = kudos.commentsForProject(projectRowId()).executeAsList().first { it.body == "First comment" }.id
				val since = Regex("""commentsSince": "(\d+)"""").find(first)!!.groupValues[1]
				val afterDelete = author.postForm(
					route("story/$segment/kudos-comments/$id/delete"),
					"commentsSince=$since",
				).bodyAsText()
				assertFalse(afterDelete.contains("First comment"))
				assertContains(afterDelete, "1 new since your last visit")
				assertEquals(listOf("Second comment"), storedComments())

				// The next visit has seen them all.
				val second = author.get(route("story/$segment")).bodyAsText()
				assertFalse(second.contains("new since your last visit"))
				assertFalse(second.contains("kudos-comment--new"))
			}

			testClock.advanceTime(1.minutes)
			browser("C").use { it.sendComment("Third comment") }
			login(authorEmail, password).use { author ->
				val third = author.get(route("story/$segment")).bodyAsText()
				assertContains(third, "1 new since your last visit")
				assertEquals(1, Regex("kudos-comment--new").findAll(third).count())
			}
		}

	@Test
	fun `only the story's owner can delete its comments`(): Unit = runBlocking {
		doStartServer()
		publishedStory()
		login(readerEmail, password).use { it.sendComment("Stay") }
		val id = kudos.commentsForProject(projectRowId()).executeAsList().single().id

		login(readerEmail, password).use { reader ->
			val response = reader.postForm(route("story/$segment/kudos-comments/$id/delete"), "")
			assertEquals(HttpStatusCode.NotFound, response.status)
		}
		assertEquals(listOf("Stay"), storedComments())
	}
}
