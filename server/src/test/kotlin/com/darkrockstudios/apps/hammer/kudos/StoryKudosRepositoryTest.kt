package com.darkrockstudios.apps.hammer.kudos

import com.darkrockstudios.apps.hammer.database.AccountDao
import com.darkrockstudios.apps.hammer.database.KudosSender
import com.darkrockstudios.apps.hammer.database.ProjectDao
import com.darkrockstudios.apps.hammer.database.ProjectMemberDao
import com.darkrockstudios.apps.hammer.database.StoryKudosDao
import com.darkrockstudios.apps.hammer.database.UserDataPurgeDao
import com.darkrockstudios.apps.hammer.e2e.util.SharedPostgresTestDatabase
import com.darkrockstudios.apps.hammer.kudos.KudosKind.CHARACTERS
import com.darkrockstudios.apps.hammer.kudos.KudosKind.DIALOGUE
import com.darkrockstudios.apps.hammer.kudos.KudosKind.ENDING
import com.darkrockstudios.apps.hammer.kudos.KudosKind.MADE_ME_LAUGH
import com.darkrockstudios.apps.hammer.kudos.KudosKind.MADE_ME_THINK
import com.darkrockstudios.apps.hammer.kudos.KudosKind.MOVED_ME
import com.darkrockstudios.apps.hammer.kudos.KudosKind.PLOT
import com.darkrockstudios.apps.hammer.kudos.KudosKind.PROSE
import com.darkrockstudios.apps.hammer.utils.BaseTest
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Little Dragon build: kudos are a tally on the story, sent once (signed in) or once a day (anonymous). */
class StoryKudosRepositoryTest : BaseTest() {

	private lateinit var db: SharedPostgresTestDatabase
	private lateinit var accountDao: AccountDao
	private lateinit var repo: StoryKudosRepository

	private val baseNow = Instant.parse("2026-11-19T12:00:00Z")
	private var clockNow = baseNow
	private val clock = object : Clock {
		override fun now() = clockNow
	}

	private var authorId = 0L
	private var projectId = 0L
	private val readers = mutableListOf<Long>()

	@BeforeEach
	override fun setup() {
		super.setup()
		db = SharedPostgresTestDatabase()
		db.initialize()
		setupKoin()
		clockNow = baseNow

		accountDao = AccountDao(db)
		repo = StoryKudosRepository(StoryKudosDao(db), ProjectDao(db), ProjectMemberDao(db), KudosSendLimiter(clock), clock)

		readers.clear()
		authorId = createAccount("author@example.com")
		repeat(4) { i -> readers += createAccount("reader$i@example.com") }
		projectId = createProject(authorId, "Insurgency")
	}

	private fun createAccount(email: String): Long {
		val queries = db.serverDatabase.accountQueries
		queries.createAccount(email, "hash", "secret", false)
		return queries.findAccount(email).executeAsOne().id
	}

	private fun createProject(userId: Long, name: String): Long {
		val queries = db.serverDatabase.projectQueries
		queries.createProject(userId = userId, name = name, uuid = Uuid.random().toString())
		return queries.findProjectByName(userId, name).executeAsOne().id
	}

	private fun today(): Instant = Instant.fromEpochSeconds(clockNow.epochSeconds / 86_400 * 86_400)

	private fun visitor(hash: String) = KudosSender.Visitor(today(), hash)

	private suspend fun send(
		sender: KudosSender,
		vararg kinds: KudosKind,
		address: String = "203.0.113.7",
		project: Long = projectId,
	): SendResult = repo.send(project, authorId, sender, KudosDraft(kinds.toSet()), address)

	private suspend fun signedIn(reader: Int, vararg kinds: KudosKind, address: String = "203.0.113.$reader") =
		send(KudosSender.Account(readers[reader]), *kinds, address = address)

	@Test
	fun `a signed-in reader sends once, ever, and the picks go into the tally`() = runTest {
		assertEquals(SendResult.Sent, signedIn(0, PROSE, MOVED_ME))
		clockNow = baseNow + 30.days
		assertEquals(SendResult.AlreadySent, signedIn(0, PLOT))

		val tally = repo.tally(projectId)
		assertEquals(1L, tally.sends)
		assertEquals(mapOf(PROSE to 1L, MOVED_ME to 1L), tally.counts)
		assertTrue(repo.hasSent(projectId, KudosSender.Account(readers[0])))
	}

	@Test
	fun `an anonymous reader needs the switch on`() = runTest {
		assertEquals(SendResult.SignInRequired, send(visitor("jane"), PROSE))

		repo.setAllowsAnonymous(projectId, allowed = true)
		assertEquals(SendResult.Sent, send(visitor("jane"), PROSE))

		repo.setAllowsAnonymous(projectId, allowed = false)
		assertEquals(SendResult.SignInRequired, send(visitor("tommy"), PROSE))
		assertEquals(1L, repo.tally(projectId).sends)
	}

	@Test
	fun `an anonymous reader sends once per story per day`() = runTest {
		repo.setAllowsAnonymous(projectId, allowed = true)

		assertEquals(SendResult.Sent, send(visitor("jane"), PROSE))
		assertEquals(SendResult.AlreadySent, send(visitor("jane"), PLOT))

		clockNow = baseNow + 1.days
		assertEquals(SendResult.Sent, send(visitor("jane"), PLOT))

		assertEquals(2L, repo.tally(projectId).sends)
		assertEquals(mapOf(PROSE to 1L, PLOT to 1L), repo.tally(projectId).counts)
	}

	@Test
	fun `Jane and Tommy on one home connection both send from their own browsers`() = runTest {
		repo.setAllowsAnonymous(projectId, allowed = true)
		val home = "198.51.100.20"

		assertEquals(SendResult.Sent, send(visitor("jane-phone"), PROSE, address = home))
		assertEquals(SendResult.Sent, send(visitor("tommy-laptop"), PROSE, MADE_ME_LAUGH, address = home))

		val tally = repo.tally(projectId)
		assertEquals(2L, tally.sends)
		assertEquals(2L, tally.counts[PROSE])
	}

	@Test
	fun `a fourth send from one address within the hour is refused`() = runTest {
		repo.setAllowsAnonymous(projectId, allowed = true)
		val household = "198.51.100.20"

		repeat(3) { i -> assertEquals(SendResult.Sent, send(visitor("browser-$i"), PROSE, address = household)) }
		assertEquals(SendResult.RateLimited, send(visitor("browser-3"), PROSE, address = household))
		// Another address is unaffected, across stories too.
		assertEquals(SendResult.Sent, send(visitor("elsewhere"), PROSE, address = "192.0.2.1"))

		assertEquals(4L, repo.tally(projectId).sends)

		clockNow = baseNow + 61.minutes
		assertEquals(SendResult.Sent, send(visitor("browser-3"), PROSE, address = household))
	}

	@Test
	fun `refused sends don't use up the rate limit`() = runTest {
		val address = "198.51.100.30"
		repeat(5) { assertEquals(SendResult.Empty, signedIn(0, address = address)) }
		assertEquals(SendResult.OverCap, signedIn(0, PROSE, PLOT, ENDING, DIALOGUE, CHARACTERS, address = address))

		assertEquals(SendResult.Sent, signedIn(0, PROSE, address = address))
		assertEquals(SendResult.Sent, signedIn(1, PROSE, address = address))
		assertEquals(SendResult.Sent, signedIn(2, PROSE, address = address))
		assertEquals(SendResult.RateLimited, signedIn(3, PROSE, address = address))
		// The refused reader hasn't used their one send.
		assertFalse(repo.hasSent(projectId, KudosSender.Account(readers[3])))
	}

	@Test
	fun `craft picks are capped at four and one reaction`() = runTest {
		assertEquals(SendResult.OverCap, signedIn(0, PROSE, PLOT, ENDING, DIALOGUE, CHARACTERS))
		assertEquals(SendResult.OverCap, signedIn(0, MOVED_ME, MADE_ME_LAUGH))
		assertEquals(0L, repo.tally(projectId).sends)

		assertEquals(SendResult.Sent, signedIn(0, PROSE, PLOT, ENDING, DIALOGUE, MOVED_ME))
	}

	@Test
	fun `a send needs at least one pick`() = runTest {
		assertEquals(SendResult.Empty, signedIn(0))
		assertFalse(repo.hasSent(projectId, KudosSender.Account(readers[0])))
	}

	@Test
	fun `picking a second reaction in a draft swaps it in for the first`() {
		assertEquals(
			setOf(PROSE, MADE_ME_LAUGH),
			StoryKudosRepository.draftPicks(setOf(PROSE, MOVED_ME, MADE_ME_LAUGH), shown = setOf(PROSE, MOVED_ME)),
		)
		// Two brand new reactions at once can't be told apart, so both stay and the send is refused.
		assertEquals(setOf(MOVED_ME, MADE_ME_LAUGH), StoryKudosRepository.draftPicks(setOf(MOVED_ME, MADE_ME_LAUGH), emptySet()))
	}

	@Test
	fun `an author cannot give kudos to their own story`() = runTest {
		assertEquals(SendResult.OwnStory, send(KudosSender.Account(authorId), PROSE))
		assertEquals(0L, repo.tally(projectId).sends)
	}

	@Test
	fun `a co-author cannot give kudos to the story they co-author`() = runTest {
		db.serverDatabase.projectMemberQueries.insertMember(projectId, readers[0])
		assertEquals(SendResult.OwnStory, signedIn(0, PROSE))
		assertEquals(0L, repo.tally(projectId).sends)
	}

	@Test
	fun `an opted-out story accepts no kudos until re-enabled`() = runTest {
		repo.setEnabled(projectId, enabled = false)
		assertEquals(SendResult.Disabled, signedIn(0, PROSE))

		repo.setEnabled(projectId, enabled = true)
		assertEquals(SendResult.Sent, signedIn(0, PROSE))
	}

	@Test
	fun `public highlights need three picks and are ranked by count`() = runTest {
		signedIn(0, PROSE, PLOT, MOVED_ME)
		signedIn(1, PROSE, PLOT, MOVED_ME)
		signedIn(2, PROSE, PLOT, MADE_ME_THINK)
		signedIn(3, PROSE, ENDING)

		val tally = repo.tally(projectId)

		assertEquals(4L, tally.sends)
		assertEquals(listOf(PROSE, PLOT), tally.publicHighlights(KudosGroup.CRAFT))
		assertEquals(emptyList(), tally.publicHighlights(KudosGroup.REACTION))
		assertEquals(listOf(MOVED_ME to 2L, MADE_ME_THINK to 1L), tally.ranked(KudosGroup.REACTION))
	}

	@Test
	fun `a giver's later deletion leaves the tally alone`() = runTest {
		// Kudos belong to the story now, not to the account that gave them.
		signedIn(0, PROSE)
		signedIn(1, PROSE)
		accountDao.markDeleted(readers[1], Clock.System.now())
		UserDataPurgeDao(db).purgeUserData(readers[1])

		val tally = repo.tally(projectId)
		assertEquals(2L, tally.sends)
		assertEquals(mapOf(PROSE to 2L), tally.counts)
	}

	@Test
	fun `stored keys that are no longer chips are ignored`() = runTest {
		db.serverDatabase.storyKudosQueries.addPick(projectId, "twist")
		signedIn(1, PROSE)

		assertEquals(mapOf(PROSE to 1L), repo.tally(projectId).counts)
	}

	@Test
	fun `purging an author removes the kudos on their stories, and a giver's marks`() = runTest {
		val otherProject = createProject(readers[0], "Reader's Story")
		repo.setAllowsAnonymous(otherProject, allowed = true)
		repo.setEnabled(otherProject, enabled = false)
		repo.setEnabled(otherProject, enabled = true)
		assertEquals(SendResult.Sent, repo.send(otherProject, readers[0], KudosSender.Account(readers[1]), KudosDraft(setOf(PLOT)), "a"))
		assertEquals(SendResult.Sent, repo.send(otherProject, readers[0], visitor("v"), KudosDraft(setOf(PLOT)), "b"))
		repo.setEnabled(otherProject, enabled = false)
		assertEquals(SendResult.Sent, signedIn(0, PROSE))

		accountDao.markDeleted(readers[0], Clock.System.now())
		UserDataPurgeDao(db).purgeUserData(readers[0])

		val q = db.serverDatabase.storyKudosQueries
		assertEquals(0L, q.sendsForProject(otherProject).executeAsOne())
		assertEquals(emptyList(), q.tallyForProject(otherProject, listOf("plot")).executeAsList())
		assertFalse(q.hasGiven(otherProject, readers[1]).executeAsOne())
		assertFalse(q.hasVisitorSent(otherProject, today(), "v").executeAsOne())
		assertFalse(q.isOptedOut(otherProject).executeAsOne())
		assertFalse(q.allowsAnonymous(otherProject).executeAsOne())
		// The purged reader's mark on someone else's story is gone; the story keeps their picks.
		assertFalse(q.hasGiven(projectId, readers[0]).executeAsOne())
		assertEquals(mapOf(PROSE to 1L), repo.tally(projectId).counts)
	}

	private suspend fun comment(sender: KudosSender, text: String, name: String = "", vararg kinds: KudosKind) =
		repo.send(projectId, authorId, sender, KudosDraft(kinds.toSet(), comment = text, name = name), "203.0.113.50")

	@Test
	fun `a comment may be sent without picks, and counts as the reader's one send`() = runTest {
		assertEquals(SendResult.Sent, comment(KudosSender.Account(readers[0]), "  Loved the ending.\r\nTruly.  "))

		val stored = repo.comments(projectId, since = null).single()
		assertEquals("Loved the ending.\nTruly.", stored.body)
		assertEquals(null, stored.name)
		// No picks, so no kudos were given; but the reader has had their send.
		assertEquals(0L, repo.tally(projectId).sends)
		assertEquals(SendResult.AlreadySent, signedIn(0, PROSE))
	}

	@Test
	fun `a named comment keeps the name, a blank name stays anonymous`() = runTest {
		repo.setAllowsAnonymous(projectId, allowed = true)
		assertEquals(SendResult.Sent, comment(visitor("jane"), "From Jane", name = "  Jane \n Doe ", PROSE))
		assertEquals(SendResult.Sent, comment(visitor("tommy"), "From someone", name = "   "))

		val byBody = repo.comments(projectId, since = null).associateBy { it.body }
		assertEquals("Jane Doe", byBody.getValue("From Jane").name)
		assertEquals(null, byBody.getValue("From someone").name)
		assertEquals(1L, repo.tally(projectId).sends)
	}

	@Test
	fun `a name alone is not a send`() = runTest {
		assertEquals(SendResult.Empty, comment(KudosSender.Account(readers[0]), "   ", name = "Jane"))
		assertFalse(repo.hasSent(projectId, KudosSender.Account(readers[0])))
	}

	@Test
	fun `a link in the comment or the name refuses the whole send`() = runTest {
		val reader = KudosSender.Account(readers[0])
		for (text in listOf("Great! https://example.org/x", "see www.example.org", "cheap-pills.com is great", "<a href=x>hi</a>")) {
			assertEquals(SendResult.LinksNotAllowed, comment(reader, text, "", PROSE), text)
		}
		assertEquals(SendResult.LinksNotAllowed, comment(reader, "Lovely story", "Visit Spam.biz", PROSE))

		assertEquals(0L, repo.tally(projectId).sends)
		assertEquals(emptyMap(), repo.tally(projectId).counts)
		assertEquals(emptyList(), repo.comments(projectId, since = null))
		assertFalse(repo.hasSent(projectId, reader))
	}

	@Test
	fun `comments are limited to 1000 characters`() = runTest {
		assertEquals(SendResult.CommentTooLong, comment(KudosSender.Account(readers[0]), "a".repeat(1001)))
		assertEquals(SendResult.NameTooLong, comment(KudosSender.Account(readers[0]), "hi", name = "n".repeat(101)))
		assertEquals(emptyList(), repo.comments(projectId, since = null))

		// Characters, not UTF-16 units: an emoji is one.
		val longest = "\uD83D\uDE00".repeat(1000)
		assertEquals(SendResult.Sent, comment(KudosSender.Account(readers[0]), longest))
		assertEquals(longest, repo.comments(projectId, since = null).single().body)
	}

	@Test
	fun `comments list newest first and are new after the last visit`() = runTest {
		repo.setAllowsAnonymous(projectId, allowed = true)
		comment(visitor("a"), "first")
		clockNow += 10.minutes
		repo.markCommentsSeen(projectId)
		val seen = repo.commentsSeenAt(projectId)
		clockNow += 10.minutes
		comment(visitor("b"), "second")
		clockNow += 10.minutes
		comment(visitor("c"), "third")

		val listed = repo.comments(projectId, seen)
		assertEquals(listOf("third", "second", "first"), listed.map { it.body })
		assertEquals(listOf(true, true, false), listed.map { it.isNew })
		assertTrue(repo.comments(projectId, since = null).all { it.isNew }, "never visited: all are new")
	}

	@Test
	fun `the author deletes a comment of their own story only`() = runTest {
		comment(KudosSender.Account(readers[0]), "keep me?")
		val id = repo.comments(projectId, since = null).single().id
		val otherProject = createProject(readers[1], "Other")

		assertFalse(repo.deleteComment(otherProject, id))
		assertTrue(repo.deleteComment(projectId, id))
		assertEquals(emptyList(), repo.comments(projectId, since = null))
	}

	@Test
	fun `purging the author deletes the story's comments`() = runTest {
		comment(KudosSender.Account(readers[0]), "a comment")
		repo.markCommentsSeen(projectId)

		accountDao.markDeleted(authorId, Clock.System.now())
		UserDataPurgeDao(db).purgeUserData(authorId)

		assertEquals(emptyList(), db.serverDatabase.storyKudosQueries.commentsForProject(projectId).executeAsList())
		assertEquals(null, db.serverDatabase.storyKudosQueries.commentsSeenAt(projectId).executeAsOneOrNull())
	}

	@Test
	fun `every chip has a stable short key and an English label`() {
		val english = Properties().apply {
			File("src/main/resources/i18n/Messages_en.properties").reader(Charsets.UTF_8).use { load(it) }
		}
		val keys = KudosKind.entries.map { it.key }

		assertEquals(keys.size, keys.toSet().size)
		assertTrue(keys.all { it.length in 1..32 })
		assertEquals(emptyList(), KudosKind.entries.filter { english.getProperty(it.messageKey) == null })
	}
}
