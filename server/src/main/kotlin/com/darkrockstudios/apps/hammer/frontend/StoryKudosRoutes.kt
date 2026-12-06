package com.darkrockstudios.apps.hammer.frontend

import com.darkrockstudios.apps.hammer.account.AccountsRepository
import com.darkrockstudios.apps.hammer.database.KudosSender
import com.darkrockstudios.apps.hammer.frontend.data.UserSession
import com.darkrockstudios.apps.hammer.frontend.utils.Toast
import com.darkrockstudios.apps.hammer.frontend.utils.formatSyncDate
import com.darkrockstudios.apps.hammer.frontend.utils.lookUpStory
import com.darkrockstudios.apps.hammer.frontend.utils.msg
import com.darkrockstudios.apps.hammer.frontend.utils.respondTemplateWithToast
import com.darkrockstudios.apps.hammer.kudos.KudosDraft
import com.darkrockstudios.apps.hammer.kudos.KudosGroup
import com.darkrockstudios.apps.hammer.kudos.KudosKind
import com.darkrockstudios.apps.hammer.kudos.KudosTally
import com.darkrockstudios.apps.hammer.kudos.SendResult
import com.darkrockstudios.apps.hammer.kudos.StoryKudosRepository
import com.darkrockstudios.apps.hammer.monitoring.StoryReaderCollector
import com.darkrockstudios.apps.hammer.project.access.ProjectAccessRepository
import com.darkrockstudios.apps.hammer.project.access.PublicProjectResult
import com.darkrockstudios.apps.hammer.projects.ProjectsRepository
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.ApplicationCall
import io.ktor.server.htmx.hx
import io.ktor.server.mustache.MustacheContent
import io.ktor.server.plugins.origin
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.userAgent
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.sessions.get
import io.ktor.server.sessions.sessions
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

private const val KUDOS_FRAGMENT = "partials/story-kudos.mustache"

/** Set on a browser that sent kudos anonymously, so the block stays hidden for the rest of the day. */
private const val KUDOS_SENT_COOKIE_PREFIX = "hammer_kudos_"
private const val SECONDS_PER_DAY = 86_400L

private data class KudosStory(
	val projectId: Long,
	val authorId: Long,
	val authorPenName: String,
)

private val reactionIcons = mapOf(
	KudosKind.MOVED_ME to "fa-heart",
	KudosKind.MADE_ME_THINK to "fa-lightbulb",
	KudosKind.MADE_ME_LAUGH to "fa-face-laugh-beam",
	KudosKind.SURPRISED_ME to "fa-face-surprise",
	KudosKind.PAGE_TURNER to "fa-book-open",
)

/**
 * Reader kudos on a publicly published story. The section loads as its own fragment so the
 * story page's ETag never depends on kudos, and so per-reader state stays out of the page shell.
 *
 * Little Dragon build: picking chips saves nothing. Each change re-renders the draft
 * (`/kudos/draft`, which applies the caps), and the Send button sends it once, into the story's tally.
 */
fun Route.storyKudosRoutes(
	accountsRepository: AccountsRepository,
	projectsRepository: ProjectsRepository,
	projectAccessRepository: ProjectAccessRepository,
	storyKudosRepository: StoryKudosRepository,
	matureWarningGate: MatureWarningGate,
	storyReaderCollector: StoryReaderCollector,
	clock: Clock,
) {
	/**
	 * Only password-free public access qualifies; private shares never carry kudos. Nor does a mature
	 * story until the reader is past its warning.
	 */
	suspend fun ApplicationCall.resolveKudosStory(): KudosStory? {
		val resolved = lookUpStory(accountsRepository, projectsRepository, projectAccessRepository, password = null)
			?.result
		if (resolved !is PublicProjectResult.Success || !resolved.isPublic) return null
		if (matureWarningGate.mustWarn(this, resolved.userId, resolved.projectUuid)) return null
		val projectId = storyKudosRepository.findProjectId(resolved.userId, resolved.projectUuid) ?: return null
		return KudosStory(projectId = projectId, authorId = resolved.userId, authorPenName = resolved.penName)
	}

	/** The signed-in reader, or this browser as an anonymous visitor (by the read counter's hash). */
	suspend fun ApplicationCall.kudosSender(story: KudosStory): KudosSender {
		val userId = sessions.get<UserSession>()?.userId
		if (userId != null) return KudosSender.Account(userId)
		val key = storyReaderCollector.visitorKey(story.projectId, request.origin.remoteAddress, request.userAgent())
		return KudosSender.Visitor(key.dayBucket, key.visitorHash)
	}

	suspend fun ApplicationCall.alreadySent(story: KudosStory, sender: KudosSender): Boolean = when (sender) {
		is KudosSender.Account -> storyKudosRepository.hasSent(story.projectId, sender)
		is KudosSender.Visitor -> sentCookieDay(story) == today(clock) ||
			storyKudosRepository.hasSent(story.projectId, sender)
	}

	suspend fun ApplicationCall.render(story: KudosStory, draft: KudosDraft? = null, closed: Boolean = false) =
		kudosFragmentModel(
			story = story,
			storyKudosRepository = storyKudosRepository,
			draft = draft ?: KudosDraft(picks = emptySet()),
			sent = alreadySent(story, kudosSender(story)),
			closed = closed,
		)

	route("/a/{penName}/{projectName}/kudos") {
		hx.get {
			call.response.header(HttpHeaders.CacheControl, "no-store")
			val story = call.resolveKudosStory()
			if (story == null || !storyKudosRepository.isEnabled(story.projectId)) {
				call.respond(HttpStatusCode.NoContent)
				return@get
			}
			val model = call.render(story)
			model["animateIn"] = true
			call.respond(MustacheContent(KUDOS_FRAGMENT, model))
		}

		// A chip changed: re-render the draft with the caps applied. Nothing is saved.
		hx.post("/draft") {
			call.response.header(HttpHeaders.CacheControl, "no-store")
			val story = call.resolveKudosStory()
			if (story == null) {
				call.respond(HttpStatusCode.NotFound)
				return@post
			}
			val params = call.receiveParameters()
			val picks = StoryKudosRepository.draftPicks(params.kinds("kind"), params.kinds("shown"))
			// Over the craft cap the newest pick can't be told apart, so the draft keeps the last good state.
			val draft = params.draft(picks = if (storyKudosRepository.isOverCap(picks)) params.kinds("shown") else picks)
			call.respond(MustacheContent(KUDOS_FRAGMENT, call.render(story, draft)))
		}

		// Every refusal re-renders the reader's draft, so nothing they chose is lost.
		hx.post {
			call.response.header(HttpHeaders.CacheControl, "no-store")
			val story = call.resolveKudosStory()
			if (story == null) {
				call.respond(HttpStatusCode.NotFound)
				return@post
			}

			val draft = call.receiveParameters().let { it.draft(picks = it.kinds("kind")) }
			val sender = call.kudosSender(story)
			val result = storyKudosRepository.send(
				projectId = story.projectId,
				authorId = story.authorId,
				sender = sender,
				draft = draft,
				clientAddress = call.request.origin.remoteAddress,
			)

			if (result == SendResult.Sent) {
				if (sender is KudosSender.Visitor) call.rememberSent(story, clock)
				val model = call.kudosFragmentModel(story, storyKudosRepository, draft, sent = true, justSent = true)
				call.respond(MustacheContent(KUDOS_FRAGMENT, model))
				return@post
			}
			respondRefusal(story, result, draft, call.render(story, draft, closed = result == SendResult.Disabled))
		}
	}
}

private fun Parameters.kinds(name: String): Set<KudosKind> =
	getAll(name).orEmpty().mapNotNullTo(mutableSetOf(), KudosKind::fromKey)

// Bounded so a hostile post can't make the re-rendered draft huge; the limits are checked on send.
private fun Parameters.draft(picks: Set<KudosKind>) = KudosDraft(
	picks = picks,
	comment = this["comment"].orEmpty().take(StoryKudosRepository.MAX_COMMENT_LENGTH * 2),
	name = this["name"].orEmpty().take(StoryKudosRepository.MAX_NAME_LENGTH * 2),
)

// Not a 401 for sign-in: StatusPages replaces those bodies with the full unauthorized page.
private suspend fun RoutingContext.respondRefusal(
	story: KudosStory,
	result: SendResult,
	draft: KudosDraft,
	model: Map<String, Any>,
) {
	val (messageKey, status, toast) = when (result) {
		SendResult.SignInRequired -> Triple("kudos_error_sign_in", HttpStatusCode.OK, Toast.Info)
		SendResult.AlreadySent -> Triple("kudos_error_already_sent", HttpStatusCode.OK, Toast.Info)
		SendResult.OwnStory -> Triple("kudos_error_own_story", HttpStatusCode.Forbidden, Toast.Error)
		SendResult.Disabled -> Triple("kudos_error_disabled", HttpStatusCode.Conflict, Toast.Error)
		SendResult.RateLimited -> Triple("kudos_error_rate_limited", HttpStatusCode.TooManyRequests, Toast.Error)
		SendResult.Empty -> Triple("kudos_error_empty", HttpStatusCode.BadRequest, Toast.Error)
		SendResult.LinksNotAllowed -> Triple("kudos_error_links", HttpStatusCode.BadRequest, Toast.Error)
		SendResult.CommentTooLong -> Triple("kudos_error_comment_too_long", HttpStatusCode.BadRequest, Toast.Error)
		SendResult.NameTooLong -> Triple("kudos_error_name_too_long", HttpStatusCode.BadRequest, Toast.Error)
		else -> Triple("kudos_error_over_cap", HttpStatusCode.BadRequest, Toast.Error)
	}
	respondTemplateWithToast(
		templatePath = KUDOS_FRAGMENT,
		model = model,
		message = call.msg(messageKey),
		toast = toast,
		status = status,
	)
}

private fun today(clock: Clock): Long = clock.now().epochSeconds / SECONDS_PER_DAY

private fun ApplicationCall.sentCookieDay(story: KudosStory): Long? =
	request.cookies[KUDOS_SENT_COOKIE_PREFIX + story.projectId]?.toLongOrNull()

/** Hides the block in this browser until the next UTC day, when the visitor may send again. */
private fun ApplicationCall.rememberSent(story: KudosStory, clock: Clock) {
	val now = clock.now().epochSeconds
	val untilTomorrow = (today(clock) + 1) * SECONDS_PER_DAY - now
	response.cookies.append(
		Cookie(
			name = KUDOS_SENT_COOKIE_PREFIX + story.projectId,
			value = today(clock).toString(),
			maxAge = untilTomorrow.coerceIn(1, 1.days.inWholeSeconds).toInt(),
			path = "/a/",
			secure = request.origin.scheme == "https",
			httpOnly = true,
			extensions = mapOf("SameSite" to "Lax"),
		)
	)
}

/**
 * The author's Kudos sidebar panel: full counts, which only the author ever sees. Shown once
 * the story is published or has kudos; otherwise it renders as a hidden placeholder that the
 * publish toggle can swap in out of band.
 */
internal suspend fun ApplicationCall.kudosPanelModel(
	storyKudosRepository: StoryKudosRepository,
	projectId: Long,
	isPublished: Boolean,
	model: Map<String, Any>,
	commentsSince: Instant? = null,
): Map<String, Any> {
	@Suppress("UNCHECKED_CAST")
	val messages = model["msg"] as Map<String, String>
	val tally = storyKudosRepository.tally(projectId)
	fun rows(group: KudosGroup): List<Map<String, Any>> {
		val ranked = tally.ranked(group)
		val top = ranked.maxOfOrNull { it.second } ?: 1L
		return ranked.map { (kind, count) ->
			mapOf(
				"label" to (messages[kind.messageKey] ?: kind.key),
				"count" to "%,d".format(count),
				"percent" to (count * 100 / top),
				"icon" to reactionIcons[kind].orEmpty(),
				"isPublic" to (count >= KudosTally.PUBLIC_THRESHOLD),
			)
		}
	}
	val craft = rows(KudosGroup.CRAFT)
	val reactions = rows(KudosGroup.REACTION)
	val enabled = storyKudosRepository.isEnabled(projectId)

	// New since the author's last visit. A re-render within the visit passes the visit's cutoff
	// back (hx-vals on the panel), so the marks stay until the next page load.
	val since = commentsSince ?: storyKudosRepository.commentsSeenAt(projectId)
	val comments = storyKudosRepository.comments(projectId, since)
	val newComments = comments.count { it.isNew }
	val commentRows = comments.map {
		mapOf(
			"id" to it.id,
			"body" to it.body,
			"name" to (it.name ?: messages["story_kudos_comment_anonymous"].orEmpty()),
			"isAnonymous" to (it.name == null),
			"date" to formatSyncDate(it.createdAt),
			"isNew" to it.isNew,
		)
	}
	return mapOf(
		"showKudosPanel" to (isPublished || tally.sends > 0 || comments.isNotEmpty()),
		"kudosCommentsSince" to (since?.toEpochMilliseconds() ?: 0L).toString(),
		"kudosComments" to commentRows,
		"hasKudosComments" to commentRows.isNotEmpty(),
		"newKudosComments" to newComments,
		"hasNewKudosComments" to (newComments > 0),
		"newKudosCommentsLabel" to msg("story_kudos_comments_new", newComments),
		"hasNoKudosAtAll" to (tally.sends == 0L && comments.isEmpty()),
		"kudosEnabled" to enabled,
		"kudosAnonymous" to storyKudosRepository.allowsAnonymous(projectId),
		"hasKudos" to (tally.sends > 0),
		"kudosSends" to "%,d".format(tally.sends),
		"kudosSendsLabel" to msg("story_kudos_sends_label", tally.sends),
		"craftKudos" to craft,
		"reactionKudos" to reactions,
		"hasCraftKudos" to craft.isNotEmpty(),
		"hasReactionKudos" to reactions.isNotEmpty(),
		"hasPublicKudos" to (craft + reactions).any { it["isPublic"] == true },
	)
}

/**
 * [draft] is what the reader has chosen so far. [sent] replaces the form with the thanks note:
 * the signed-in reader has had their one send, or this anonymous visitor has sent today. [closed]
 * renders every chip locked, for a story whose author turned kudos off while the reader had it open.
 */
private suspend fun ApplicationCall.kudosFragmentModel(
	story: KudosStory,
	storyKudosRepository: StoryKudosRepository,
	draft: KudosDraft,
	sent: Boolean,
	justSent: Boolean = false,
	closed: Boolean = false,
): MutableMap<String, Any> {
	val viewerId = sessions.get<UserSession>()?.userId
	val isAuthor = viewerId != null && storyKudosRepository.isStoryAuthor(story.projectId, story.authorId, viewerId)
	val needsSignIn = viewerId == null && !storyKudosRepository.allowsAnonymous(story.projectId)
	val canGive = !isAuthor && !needsSignIn && !closed && !sent
	val picks = draft.picks
	val tally = storyKudosRepository.tally(story.projectId)

	val model = withDefaults()
	@Suppress("UNCHECKED_CAST")
	val messages = model["msg"] as Map<String, String>
	val label = { kind: KudosKind -> messages[kind.messageKey] ?: kind.key }

	suspend fun group(group: KudosGroup, promptKey: String, hintKey: String): Map<String, Any> {
		val picked = picks.count { it.group == group }
		// A full reaction group stays open: picking another reaction swaps it in.
		val isCraft = group == KudosGroup.CRAFT
		val chips = KudosKind.entries.filter { it.group == group }.map { kind ->
			val checked = kind in picks
			mapOf(
				"key" to kind.key,
				"label" to label(kind),
				"icon" to reactionIcons[kind].orEmpty(),
				"checked" to checked,
				"disabled" to (!canGive || (isCraft && picked >= group.maxPicks && !checked)),
			)
		}
		return mapOf(
			"prompt" to (messages[promptKey] ?: ""),
			"hint" to (messages[hintKey] ?: ""),
			"isReaction" to !isCraft,
			"showCount" to (isCraft && canGive),
			"count" to if (isCraft && canGive) msg("kudos_pick_count", picked, group.maxPicks) else "",
			"chips" to chips,
		)
	}

	val craftHighlights = tally.publicHighlights(KudosGroup.CRAFT).map(label)
	val reactionHighlights = tally.publicHighlights(KudosGroup.REACTION).map(label)
	val kudosUrl = request.local.uri.substringBefore('?').removeSuffix("/draft")

	model.putAll(
		mapOf(
			"kudosTitle" to if (isAuthor) {
				messages["kudos_title_author"].orEmpty()
			} else {
				msg("kudos_title_for", story.authorPenName)
			},
			"kudosUrl" to kudosUrl,
			"groups" to listOf(
				group(KudosGroup.CRAFT, "kudos_craft_prompt", "kudos_craft_hint"),
				group(KudosGroup.REACTION, "kudos_reaction_prompt", "kudos_reaction_hint"),
			),
			"shownPicks" to picks.map { it.key },
			"draftComment" to draft.comment,
			"draftName" to draft.name,
			"maxComment" to StoryKudosRepository.MAX_COMMENT_LENGTH,
			"maxName" to StoryKudosRepository.MAX_NAME_LENGTH,
			"craftHighlights" to craftHighlights,
			"reactionHighlights" to reactionHighlights,
			"hasCraftHighlights" to craftHighlights.isNotEmpty(),
			"hasReactionHighlights" to reactionHighlights.isNotEmpty(),
			"hasHighlights" to (craftHighlights.isNotEmpty() || reactionHighlights.isNotEmpty()),
			"canGive" to canGive,
			"isAuthor" to isAuthor,
			"isSent" to (sent && !isAuthor),
			"justSent" to justSent,
			"needsSignIn" to needsSignIn,
		)
	)
	return model
}
