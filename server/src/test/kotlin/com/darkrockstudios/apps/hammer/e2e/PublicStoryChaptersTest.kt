package com.darkrockstudios.apps.hammer.e2e

import com.darkrockstudios.apps.hammer.base.http.ApiProjectEntity
import com.darkrockstudios.apps.hammer.base.http.ApiSceneType
import com.darkrockstudios.apps.hammer.e2e.util.E2eTestData
import com.darkrockstudios.apps.hammer.e2e.util.TestProject
import com.darkrockstudios.apps.hammer.e2e.util.WebEndToEndTest
import com.darkrockstudios.apps.hammer.frontend.utils.ProjectName
import com.darkrockstudios.apps.hammer.frontend.COOKIE_SHARE_ACCESS_SESSION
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
import io.ktor.http.setCookie
import korlibs.crypto.encoding.Base64
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.uuid.Uuid

/**
 * The public story page read one chapter per page (the default), and the author's "continuous
 * pages" choice that keeps the size-based layout.
 */
class PublicStoryChaptersTest : WebEndToEndTest() {

	private val email = "jane@test.com"
	private val otherEmail = "sam@test.com"
	private val password = "password123!@#"
	private val penName = "JaneAuthor"
	private val projectNameText = "Insurgency"
	private val projectUuid = Uuid.random()
	private val segment = ProjectName.projectSegment(projectNameText, projectUuid.toString())
	private val storyBase = "/a/$penName/$segment"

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

	/** Rewrites scene [id]'s prose the way a sync would. */
	private fun rewrite(entity: ApiProjectEntity.SceneEntity) {
		database().serverDatabase.storyEntityQueries.deleteEntity(userId(), projectRowId(), entity.id.toLong())
		insert(entity)
	}

	private fun grantAccess(password: String?, sceneIds: List<Int> = emptyList()) {
		val queries = database().serverDatabase
		val accessId = queries.projectAccessQueries.insertAccessReturningId(
			project_id = projectRowId(),
			access_password = password,
			expires_at = null,
		).executeAsOne()
		sceneIds.forEach { queries.projectAccessSceneQueries.insertScene(access_id = accessId, scene_id = it) }
	}

	private fun seedCover() {
		val png = java.util.Base64.getDecoder().decode(
			"iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg=="
		)
		insert(
			ApiProjectEntity.ImageEntity(id = 20, name = "Cover", fileExtension = "png", base64 = Base64.encode(png, url = true))
		)
		database().serverDatabase.projectDataQueries.upsert(
			userId = userId(),
			projectId = projectRowId(),
			content = """{"coverImageId":20}""",
			hash = "cover",
			updatedAt = Clock.System.now(),
		)
	}

	private fun isContinuous(): Boolean =
		database().serverDatabase.storyContinuousPagesQueries.isContinuous(projectRowId()).executeAsOne()

	private fun setContinuous() {
		database().serverDatabase.storyContinuousPagesQueries.setContinuous(projectRowId())
	}

	/** The page with Mustache's attribute escaping undone, so links read as written. */
	private suspend fun HttpResponse.page(): String = bodyAsText().replace("&#61;", "=").replace("&amp;", "&")

	private fun noRedirects() = HttpClient { followRedirects = false }

	/**
	 * Unlocks the share with an old password link, as upstream does it: the link sets the share
	 * cookie and redirects to the same address without the password. Returns the Cookie header.
	 */
	private suspend fun shareCookie(password: String, query: String = ""): String = noRedirects().use { client ->
		val sep = if (query.isEmpty()) "?" else "&"
		val response = client.get(storyPath("$query${sep}p=$password"))
		assertEquals(HttpStatusCode.Found, response.status)
		assertEquals("$storyBase$query", response.headers[HttpHeaders.Location], "the password leaves the address")
		val cookie = assertNotNull(response.setCookie().find { it.name == COOKIE_SHARE_ACCESS_SESSION })
		"${cookie.name}=${cookie.value}"
	}

	// Chapter mode, the default

	@Test
	fun `a published story opens on its first chapter, laid out like the reader`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = null)

		val response = client().get(storyPath())
		val body = response.page()

		assertEquals(HttpStatusCode.OK, response.status)
		assertTrue(body.contains("The train came in late."), body)
		assertTrue(body.contains("Rooms were scarce."))
		assertFalse(body.contains("Years later"), "the next chapter waits for its own page")
		assertTrue(body.contains("""<h1 class="reader-chapter__title">Part One</h1>"""))
		assertTrue(body.contains("""<section class="reader-scene" id="scene-2">"""))
		assertTrue(body.contains("Chapter 1 of 2"), "the reading bar shows the position")
		// The contents dialog lists both chapters, at public URLs.
		assertTrue(body.contains("""<dialog class="reader-toc" id="reader-toc""""))
		assertTrue(body.contains("""<a href="$storyBase?chapter=2" class="reader-toc__chapter""""))
		assertTrue(body.contains("""data-reader-action="contents""""))
		// Next chapter, nothing before the first.
		assertTrue(body.contains("""<a href="$storyBase?chapter=2" class="reader-nav__link reader-nav__link--next""""))
		assertFalse(body.contains("reader-nav__link--prev"))
		assertFalse(body.contains("story-kudos-slot"), "kudos wait for the last chapter")
		assertFalse(body.contains("pagination-button"), "chapters, not size-based pages")
		// The reader wiring for the dialog and arrow keys, and still the dwell beacon.
		assertTrue(body.contains("/assets/js/story-read.js"))
		assertTrue(body.contains("/assets/js/story-reader.js"))
		assertTrue(body.contains("/assets/js/story-reader-logic.js"))
		assertTrue(body.contains("reader-prefs.js"))
		assertFalse(body.contains("data-project-key"), "the author's last-read chapter is not the public page's")
		// The stats cover the whole story.
		assertTrue(body.contains("13 words"), body)
		assertTrue(Regex("""<link rel="canonical" href="[^"]*$storyBase">""").containsMatchIn(body))
	}

	@Test
	fun `the last chapter leads back and offers kudos`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = null)

		val body = client().get(storyPath("?chapter=2")).page()

		assertTrue(body.contains("Years later, the town remembered."), body)
		assertFalse(body.contains("The train came in late."))
		assertTrue(body.contains("""<a href="$storyBase?chapter=1" class="reader-nav__link reader-nav__link--prev""""))
		assertFalse(body.contains("reader-nav__link--next"))
		assertTrue(body.contains("reader-nav__end"))
		assertTrue(body.contains("story-kudos-slot"), "the end of the story offers kudos")
		assertTrue(Regex("""<link rel="canonical" href="[^"]*$storyBase\?chapter=2">""").containsMatchIn(body))
		assertTrue(body.contains("<title>Epilogue · $projectNameText · $penName — Hammer</title>"), body)
	}

	@Test
	fun `a lone top-level scene is a chapter of its own`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = null)

		val body = client().get(storyPath("?chapter=2")).page()

		assertTrue(body.contains("""<h1 class="reader-chapter__title">Epilogue</h1>"""), body)
	}

	@Test
	fun `an out of range chapter shows the last one and names it as its address`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = null)

		val body = client().get(storyPath("?chapter=99")).page()

		assertTrue(body.contains("Years later"), body)
		assertTrue(Regex("""<link rel="canonical" href="[^"]*$storyBase\?chapter=2">""").containsMatchIn(body))
	}

	@Test
	fun `a private share never shows kudos and is not indexable`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = "secret")
		val cookie = shareCookie("secret")

		val response = client().get(storyPath("?chapter=2")) { header(HttpHeaders.Cookie, cookie) }
		val body = response.page()

		assertTrue(body.contains("Years later"), body)
		assertFalse(body.contains("story-kudos-slot"))
		assertTrue(response.headers["X-Robots-Tag"].orEmpty().contains("noindex"), "a private share is never indexed")
	}

	@Test
	fun `a cover comes first and chapter one leads back to it`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = null)
		seedCover()

		val cover = client().get(storyPath()).page()
		assertTrue(cover.contains("reader-cover__image"), cover)
		assertFalse(cover.contains("The train came in late."))
		assertTrue(cover.contains("""href="$storyBase?chapter=1""""), "Start reading goes to chapter one")

		val first = client().get(storyPath("?chapter=1")).page()
		assertTrue(first.contains("The train came in late."), first)
		assertTrue(
			Regex("""<a href="$storyBase" class="reader-nav__link reader-nav__link--prev" rel="prev" data-reader-prev>\s*<i[^>]*></i>\s*Cover""")
				.containsMatchIn(first),
			first,
		)
		// The contents list the cover too.
		assertTrue(first.contains("""<a href="$storyBase" class="reader-toc__chapter">"""), first)
	}

	@Test
	fun `a private share's chapter links never carry its password`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = "secret")
		seedCover()

		// An old ?p= link unlocks the share; the access cookie, not the links, carries it on.
		val cookie = shareCookie("secret")
		val cover = client().get(storyPath()) { header(HttpHeaders.Cookie, cookie) }.page()
		assertTrue(cover.contains("""href="$storyBase?chapter=1""""), cover)
		assertFalse(cover.contains("p=secret"), cover)

		val first = client().get(storyPath("?chapter=1")) { header(HttpHeaders.Cookie, cookie) }.page()
		assertTrue(first.contains("""<a href="$storyBase?chapter=2" class="reader-nav__link reader-nav__link--next""""), first)
		assertTrue(first.contains("""<a href="$storyBase" class="reader-nav__link reader-nav__link--prev""""))
		assertTrue(first.contains("""<a href="$storyBase?chapter=2" class="reader-toc__chapter""""))
		assertTrue(first.contains("""<a href="$storyBase" class="reader-toc__chapter">"""))
		assertFalse(first.contains("p=secret"), first)
		assertFalse(Regex("""[?&]p=""").containsMatchIn(first), "no link may carry a p parameter")
	}

	@Test
	fun `the password form opens the chapter that was asked for, at its own address`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = "secret")

		noRedirects().use { client ->
			val form = client.get(storyPath("?chapter=2")).page()
			assertTrue(form.contains("""name="chapter" value="2""""), form)

			val unlock = client.post(storyPath()) {
				header("HX-Request", "true")
				contentType(ContentType.Application.FormUrlEncoded)
				setBody("password=secret&chapter=2")
			}
			// A full navigation, so the address bar and the reader's head scripts match the chapter.
			assertEquals("$storyBase?chapter=2", unlock.headers["HX-Redirect"])
			val cookie = assertNotNull(unlock.setCookie().find { it.name == COOKIE_SHARE_ACCESS_SESSION })

			val chapter = client.get(route(unlock.headers["HX-Redirect"]!!.removePrefix("/"))) {
				header(HttpHeaders.Cookie, "${cookie.name}=${cookie.value}")
			}
			val body = chapter.page()
			assertTrue(body.contains("Years later"), body)
			assertTrue(body.contains("/assets/js/story-read-logic.js"), "the reader's head scripts load")
			assertFalse(body.contains("p=secret"))
		}
	}

	@Test
	fun `a wrong password still asks for the password`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = "secret")

		val body = client().get(storyPath("?chapter=1&p=wrong")).page()

		assertFalse(body.contains("The train came in late."))
		assertTrue(body.contains("name=\"password\""), body)
	}

	@Test
	fun `a scene-limited share shows only its scenes, chapter by chapter`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = "secret", sceneIds = listOf(3, 4))
		val cookie = shareCookie("secret")

		val first = client().get(storyPath("?chapter=1")) { header(HttpHeaders.Cookie, cookie) }.page()
		assertTrue(first.contains("Rooms were scarce."), first)
		assertFalse(first.contains("The train came in late."), "an unshared scene must not leak into the share")
		assertFalse(first.contains("Arrival"), "not even its name, in the contents")
		assertTrue(first.contains("Chapter 1 of 2"))
		// Only the shared scenes count.
		assertTrue(first.contains("8 words"), first)

		val second = client().get(storyPath("?chapter=2")) { header(HttpHeaders.Cookie, cookie) }.page()
		assertTrue(second.contains("Years later"), second)
		assertFalse(second.contains("The train came in late."))
	}

	@Test
	fun `a chapter with no shared scene drops out of a limited share`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = "secret", sceneIds = listOf(4))
		val cookie = shareCookie("secret")

		val body = client().get(storyPath()) { header(HttpHeaders.Cookie, cookie) }.page()

		assertTrue(body.contains("Years later"), body)
		assertTrue(body.contains("Chapter 1 of 1"))
		assertFalse(body.contains("Part One"), "a chapter none of whose scenes is shared is not listed")
		assertFalse(body.contains("Rooms were scarce."))
	}

	@Test
	fun `each chapter has its own validator, and an unchanged one is answered 304`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = null)

		val one = assertNotNull(client().get(storyPath("?chapter=1")).headers[HttpHeaders.ETag])
		val two = assertNotNull(client().get(storyPath("?chapter=2")).headers[HttpHeaders.ETag])
		assertNotEquals(one, two)

		val again = client().get(storyPath("?chapter=2")) { header(HttpHeaders.IfNoneMatch, two) }
		assertEquals(HttpStatusCode.NotModified, again.status)
	}

	@Test
	fun `switching to continuous pages changes the validator`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = null)

		val before = assertNotNull(client().get(storyPath()).headers[HttpHeaders.ETag])
		setContinuous()
		val response = client().get(storyPath()) { header(HttpHeaders.IfNoneMatch, before) }

		assertEquals(HttpStatusCode.OK, response.status)
		assertNotEquals(before, response.headers[HttpHeaders.ETag])
	}

	// Old ?page=N links

	/** Three scenes of 1,500 words: one per size-based page, so page 3 starts the second chapter. */
	private fun makeScenesLong() {
		val long = List(1_500) { "word" }.joinToString(" ")
		rewrite(scene(2, "Arrival", long, order = 0, path = listOf(0, 1)))
		rewrite(scene(3, "The Inn", long, order = 1, path = listOf(0, 1)))
		rewrite(scene(4, "Epilogue", long, order = 1))
	}

	@Test
	fun `an old page link is sent to the chapter where that page began`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = null)
		makeScenesLong()

		noRedirects().use { client ->
			val page2 = client.get(storyPath("?page=2"))
			assertEquals(HttpStatusCode.Found, page2.status)
			assertEquals("$storyBase?chapter=1", page2.headers[HttpHeaders.Location])

			val page3 = client.get(storyPath("?page=3"))
			assertEquals(HttpStatusCode.Found, page3.status)
			assertEquals("$storyBase?chapter=2", page3.headers[HttpHeaders.Location])

			val beyond = client.get(storyPath("?page=99"))
			assertEquals("$storyBase?chapter=2", beyond.headers[HttpHeaders.Location])
		}
	}

	@Test
	fun `an old page link into a private share opens its chapter without a password in the url`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = "secret")
		makeScenesLong()

		// The password link unlocks and drops the password, keeping ?page=3; that page then goes
		// to the chapter it began in.
		val cookie = shareCookie("secret", "?page=3")
		noRedirects().use { client ->
			val response = client.get(storyPath("?page=3")) { header(HttpHeaders.Cookie, cookie) }
			assertEquals(HttpStatusCode.Found, response.status)
			assertEquals("$storyBase?chapter=2", response.headers[HttpHeaders.Location])

			val body = client.get(storyPath("?chapter=2")) { header(HttpHeaders.Cookie, cookie) }.page()
			assertTrue(body.contains("<title>Epilogue · "), body)
			assertFalse(body.contains("p=secret"))
		}
	}

	@Test
	fun `an old page link into a limited share counts only the shared pages`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = "secret", sceneIds = listOf(3, 4))
		makeScenesLong()

		// Shared: The Inn (chapter 1), Epilogue (chapter 2), a page each.
		val cookie = shareCookie("secret", "?page=2")
		noRedirects().use { client ->
			val response = client.get(storyPath("?page=2")) { header(HttpHeaders.Cookie, cookie) }
			assertEquals("$storyBase?chapter=2", response.headers[HttpHeaders.Location])
		}
	}

	// Continuous pages

	@Test
	fun `a story set to continuous pages reads as size-based pages`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = null)
		setContinuous()

		val body = client().get(storyPath()).page()

		assertTrue(body.contains("The train came in late."), body)
		assertTrue(body.contains("Years later"), "one continuous text, not a chapter")
		assertTrue(body.contains("id=\"story-page-content\""))
		assertFalse(body.contains("reader-toc"))
		assertFalse(body.contains("/assets/js/story-read.js"))
		assertTrue(body.contains("/assets/js/story-reader.js"))
	}

	@Test
	fun `continuous pages keep page links and send a chapter link to the first page`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = "secret")
		setContinuous()
		makeScenesLong()

		val cookie = shareCookie("secret", "?page=2")
		noRedirects().use { client ->
			val page2 = client.get(storyPath("?page=2")) { header(HttpHeaders.Cookie, cookie) }
			assertEquals(HttpStatusCode.OK, page2.status)
			val page2Body = page2.page()
			assertTrue(page2Body.contains("""href="$storyBase?page=3""""), page2Body)
			assertFalse(page2Body.contains("p=secret"))

			// An old chapter link with the password unlocks first, then starts the pages from the top.
			assertEquals("$storyBase?chapter=2", client.get(storyPath("?chapter=2&p=secret")).headers[HttpHeaders.Location])
			val chapter = client.get(storyPath("?chapter=2")) { header(HttpHeaders.Cookie, cookie) }
			assertEquals(HttpStatusCode.Found, chapter.status)
			assertEquals("$storyBase?page=1", chapter.headers[HttpHeaders.Location])
		}
	}

	// The owner's setting

	private suspend fun HttpClient.postContinuous(body: String): HttpResponse =
		post(route("story/$segment/continuous-pages")) {
			header("HX-Request", "true")
			contentType(ContentType.Application.FormUrlEncoded)
			setBody(body)
		}

	@Test
	fun `the author can set and clear continuous pages from the story page`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = null)

		login(email, password).use { author ->
			val page = author.get(route("story/$segment")).page()
			assertTrue(page.contains("id=\"continuous-pages-setting\""), page)
			assertTrue(page.contains("Continuous pages"))
			assertFalse(Regex("""id="continuous-pages-input"[^>]*\bchecked\b""").containsMatchIn(page), "off by default")

			val on = author.postContinuous("continuous=true")
			assertEquals(HttpStatusCode.OK, on.status)
			assertTrue(isContinuous())
			assertTrue(Regex("""id="continuous-pages-input"[^>]*\bchecked\b""").containsMatchIn(on.page()))
			assertTrue(client().get(storyPath()).page().contains("id=\"story-page-content\""))

			val off = author.postContinuous("")
			assertEquals(HttpStatusCode.OK, off.status)
			assertFalse(isContinuous())
			assertTrue(client().get(storyPath()).page().contains("reader-toc"))
		}
	}

	@Test
	fun `nobody but the author can change the layout`(): Unit = runBlocking {
		doStartServer()
		seedStory()
		grantAccess(password = null)
		seedWhitelistedAccount(otherEmail, password)

		login(otherEmail, password).use { other ->
			val response = other.postContinuous("continuous=true")
			assertEquals(HttpStatusCode.NotFound, response.status)
		}
		assertFalse(isContinuous())

		// Without a session the route is not reachable at all.
		val anonymous = noRedirects().use { it.postContinuous("continuous=true") }
		assertNotEquals(HttpStatusCode.OK, anonymous.status)
		assertFalse(isContinuous())
	}
}
