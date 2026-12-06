package com.darkrockstudios.apps.hammer.e2e

import com.darkrockstudios.apps.hammer.base.http.ApiProjectEntity
import com.darkrockstudios.apps.hammer.base.http.ApiSceneType
import com.darkrockstudios.apps.hammer.e2e.util.E2eTestData
import com.darkrockstudios.apps.hammer.e2e.util.TestProject
import com.darkrockstudios.apps.hammer.e2e.util.WebEndToEndTest
import com.darkrockstudios.apps.hammer.frontend.utils.ProjectName
import io.ktor.client.HttpClient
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
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/**
 * Little Dragon build: the author's per-story "plain page" switch, which drops the site header bar and the
 * site footer from the published story (both layouts) and from its password form, and nothing else.
 */
class PublicStoryPlainPageTest : WebEndToEndTest() {

	private val email = "jane@test.com"
	private val otherEmail = "sam@test.com"
	private val password = "password123!@#"
	private val penName = "JaneAuthor"
	private val projectNameText = "Insurgency"
	private val projectUuid = Uuid.random()
	private val segment = ProjectName.projectSegment(projectNameText, projectUuid.toString())

	private fun userId(email: String = this.email): Long =
		database().serverDatabase.accountQueries.findAccount(email).executeAsOne().id

	private fun projectRowId(): Long =
		database().serverDatabase.projectQueries.findProjectByName(userId(), projectNameText).executeAsOne().id

	private fun storyPath(query: String = ""): String = route("a/$penName/$segment$query")

	/** Two chapters: a group holding two scenes, then a lone top-level scene. */
	private fun seedStory() = runBlocking {
		seedWhitelistedAccount(email, password, penName = penName)
		E2eTestData.createProject(TestProject(name = projectNameText, uuid = projectUuid, userId = userId()), database())
		insert(scene(1, "Part One", "", order = 0, type = ApiSceneType.Group))
		insert(scene(2, "Arrival", "The train came in late.", order = 0, path = listOf(0, 1)))
		insert(scene(3, "The Inn", "Rooms were scarce.", order = 1, path = listOf(0, 1)))
		insert(scene(4, "Epilogue", "Years later, the town remembered.", order = 1))
	}

	private fun scene(
		id: Int,
		name: String,
		content: String,
		order: Int,
		path: List<Int> = listOf(0),
		type: ApiSceneType = ApiSceneType.Scene,
	) = ApiProjectEntity.SceneEntity(
		id = id,
		sceneType = type,
		order = order,
		name = name,
		path = path,
		content = content,
	)

	private fun insert(entity: ApiProjectEntity) =
		E2eTestData.insertEntity(userId(), projectRowId(), entity, database(), encryptor())

	private fun grantAccess(password: String?) {
		database().serverDatabase.projectAccessQueries.insertAccessReturningId(
			project_id = projectRowId(),
			access_password = password,
			expires_at = null,
		).executeAsOne()
	}

	private fun isPlain(): Boolean =
		database().serverDatabase.storyPlainPageQueries.isPlain(projectRowId()).executeAsOne()

	private fun setContinuous() {
		database().serverDatabase.storyContinuousPagesQueries.setContinuous(projectRowId())
	}

	private fun setPlain() {
		database().serverDatabase.storyPlainPageQueries.setPlain(projectRowId())
	}

	/** The page with Mustache's attribute escaping undone, so links read as written. */
	private suspend fun HttpResponse.page(): String = bodyAsText().replace("&#61;", "=").replace("&amp;", "&")

	private fun noRedirects() = HttpClient { followRedirects = false }

	private fun hasHeader(page: String) = page.contains("<header class=\"site-header\">")

	private fun hasFooter(page: String) = page.contains("<footer class=\"site-footer\">")

	/** Every opening script tag on the page, in order: inline ones, includes and head scripts alike. */
	private fun scriptTags(page: String): List<String> = Regex("""<script\b[^>]*>""").findAll(page).map { it.value }.toList()

	/** Checks [plain] is [full] without the header bar and footer, with the rest of the frame kept. */
	private fun assertPlainVersionOf(full: String, plain: String) {
		assertTrue(hasHeader(full), full)
		assertTrue(hasFooter(full), full)
		assertFalse(hasHeader(plain), plain)
		assertFalse(hasFooter(plain), plain)
		assertFalse(plain.contains("footer-social"), "the social links go with the footer")
		assertFalse(plain.contains("lang-select"), "the language selector goes with the footer")
		assertFalse(plain.contains("footer-version"), "the version line goes with the footer")

		val scripts = scriptTags(full)
		assertTrue(scripts.isNotEmpty())
		assertEquals(scripts, scriptTags(plain), "every script stays")
		assertTrue(plain.contains("<head>") && plain.contains("</head>"))
		assertTrue(plain.contains("<body>") && plain.contains("</body>"))
		assertTrue(plain.contains("id=\"toast-container\""))
	}

	// The published page

	@Test
	fun `a chapter page drops the site header and footer and keeps everything else`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = null)

		val full = client().get(storyPath("?chapter=2")).page()
		setPlain()
		val plain = client().get(storyPath("?chapter=2")).page()

		assertPlainVersionOf(full, plain)
		assertTrue(plain.contains("Years later"), plain)
		assertTrue(plain.contains("public-story-footer"), "Written with Hammer stays")
		assertTrue(plain.contains("reader-toc"), "the chapter tools stay")
	}

	@Test
	fun `a continuous page drops the site header and footer and keeps everything else`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = null)
		setContinuous()

		val full = client().get(storyPath("?page=1")).page()
		setPlain()
		val plain = client().get(storyPath("?page=1")).page()

		assertPlainVersionOf(full, plain)
		assertTrue(plain.contains("id=\"story-page-content\""), plain)
		assertTrue(plain.contains("Years later"), plain)
		assertTrue(plain.contains("public-story-footer"), "Written with Hammer stays")
	}

	@Test
	fun `the mature content warning drops the site header and footer too`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = null)
		database().serverDatabase.storyMatureWarningQueries.setOn(projectRowId())

		val full = noRedirects().get(storyPath("")).page()
		setPlain()
		val plain = noRedirects().get(storyPath("")).page()

		assertTrue(full.contains("age-ok"), full)
		assertTrue(plain.contains("age-ok"), plain)
		assertTrue(hasHeader(full) && hasFooter(full), full)
		assertFalse(hasHeader(plain), plain)
		assertFalse(hasFooter(plain), plain)
		assertFalse(plain.contains("Years later"), "the warning shows nothing of the story")
	}

	@Test
	fun `turning the plain page on changes the validator`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = null)

		val before = assertNotNull(client().get(storyPath()).headers[HttpHeaders.ETag])
		setPlain()
		val response = client().get(storyPath()) { header(HttpHeaders.IfNoneMatch, before) }

		assertEquals(HttpStatusCode.OK, response.status)
		assertNotEquals(before, response.headers[HttpHeaders.ETag])
		assertFalse(hasHeader(response.page()))
	}

	// The password form

	@Test
	fun `the password form drops the site header and footer too`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = "secret")

		val full = client().get(storyPath()).page()
		assertTrue(full.contains("name=\"password\""), full)
		setPlain()
		val plain = client().get(storyPath()).page()

		assertTrue(plain.contains("name=\"password\""), plain)
		assertPlainVersionOf(full, plain)

		// A wrong password re-renders the form, still plain.
		val wrong = noRedirects().use { client ->
			client.post(storyPath()) {
				header("HX-Request", "true")
				contentType(ContentType.Application.FormUrlEncoded)
				setBody("password=wrong")
			}.page()
		}
		assertTrue(wrong.contains("name=\"password\""), wrong)
		assertFalse(hasHeader(wrong), wrong)
		assertFalse(hasFooter(wrong), wrong)
	}

	// Other pages

	@Test
	fun `other pages keep the site header and footer`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = null)
		setPlain()

		val login = client().get(route("login")).page()
		assertTrue(hasHeader(login), login)
		assertTrue(hasFooter(login), login)

		login(email, password).use { author ->
			// The story's own dashboard page, where the switch is, keeps its frame.
			val dashboard = author.get(route("story/$segment")).page()
			assertTrue(hasHeader(dashboard), dashboard)
			assertTrue(hasFooter(dashboard), dashboard)
		}
	}

	// The owner's setting

	private suspend fun HttpClient.postPlain(body: String): HttpResponse =
		post(route("story/$segment/plain-page")) {
			header("HX-Request", "true")
			contentType(ContentType.Application.FormUrlEncoded)
			setBody(body)
		}

	@Test
	fun `the author can set and clear the plain page from the story page`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = null)

		login(email, password).use { author ->
			val page = author.get(route("story/$segment")).page()
			assertTrue(page.contains("id=\"plain-page-setting\""), page)
			assertTrue(page.contains("Plain page (no site header or footer)"))
			assertFalse(Regex("""id="plain-page-input"[^>]*\bchecked\b""").containsMatchIn(page), "off by default")
			assertFalse(isPlain())

			val on = author.postPlain("plain=true")
			assertEquals(HttpStatusCode.OK, on.status)
			assertTrue(isPlain())
			assertTrue(Regex("""id="plain-page-input"[^>]*\bchecked\b""").containsMatchIn(on.page()))
			assertFalse(hasHeader(client().get(storyPath()).page()))

			val off = author.postPlain("")
			assertEquals(HttpStatusCode.OK, off.status)
			assertFalse(isPlain())
			assertTrue(hasHeader(client().get(storyPath()).page()))
		}
	}

	@Test
	fun `nobody but the author can change the plain page`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = null)
		seedWhitelistedAccount(otherEmail, password)

		login(otherEmail, password).use { other ->
			val response = other.postPlain("plain=true")
			assertEquals(HttpStatusCode.NotFound, response.status)
		}
		assertFalse(isPlain())

		// Without a session the route is not reachable at all.
		val anonymous = noRedirects().use { it.postPlain("plain=true") }
		assertNotEquals(HttpStatusCode.OK, anonymous.status)
		assertFalse(isPlain())
	}
}
