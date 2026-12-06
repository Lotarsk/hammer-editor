package com.darkrockstudios.apps.hammer.kudos

import com.darkrockstudios.apps.hammer.base.ProjectId
import com.darkrockstudios.apps.hammer.database.KudosSender
import com.darkrockstudios.apps.hammer.database.ProjectDao
import com.darkrockstudios.apps.hammer.database.ProjectMemberDao
import com.darkrockstudios.apps.hammer.database.StoryKudosDao
import com.darkrockstudios.apps.hammer.project.OwnerId
import com.darkrockstudios.apps.hammer.project.UncheckedOwner
import kotlin.time.Clock
import kotlin.time.Instant

sealed interface SendResult {
	data object Sent : SendResult
	data object OwnStory : SendResult
	data object Disabled : SendResult
	data object SignInRequired : SendResult
	data object AlreadySent : SendResult
	data object OverCap : SendResult
	data object Empty : SendResult
	data object RateLimited : SendResult
	data object LinksNotAllowed : SendResult
	data object CommentTooLong : SendResult
	data object NameTooLong : SendResult
}

/**
 * What a reader is sending: picks, and an optional comment with an optional name. The text is
 * kept as typed so a refused draft re-renders unchanged; [send] normalizes it.
 */
data class KudosDraft(
	val picks: Set<KudosKind>,
	val comment: String = "",
	val name: String = "",
) {
	/** The comment as stored: trimmed, with Windows line ends made plain; null when blank. */
	val normalizedComment: String?
		get() = comment.replace("\r\n", "\n").replace('\r', '\n').trim().takeIf { it.isNotEmpty() }

	/** The name as stored: on one line, trimmed; null (anonymous) when blank. */
	val normalizedName: String?
		get() = name.replace(Regex("\\s+"), " ").trim().takeIf { it.isNotEmpty() }
}

/** A comment for the author's list. [isNew] means it arrived since the author's last visit. */
data class KudosComment(
	val id: Long,
	val body: String,
	val name: String?,
	val createdAt: Instant,
	val isNew: Boolean,
)

data class KudosTally(
	val counts: Map<KudosKind, Long>,
	/** How many times kudos were sent: the author's "N kudos given". */
	val sends: Long,
) {
	/** Kinds with at least one pick, most-picked first, ties in display order. */
	fun ranked(group: KudosGroup): List<Pair<KudosKind, Long>> =
		counts.filterKeys { it.group == group }
			.filterValues { it > 0 }
			.toList()
			.sortedWith(compareByDescending<Pair<KudosKind, Long>> { it.second }.thenBy { it.first.ordinal })

	/** What the public page may show: names only, and only once enough readers agree. */
	fun publicHighlights(group: KudosGroup): List<KudosKind> =
		ranked(group).filter { it.second >= PUBLIC_THRESHOLD }.map { it.first }

	companion object {
		const val PUBLIC_THRESHOLD = 3L
	}
}

/**
 * Little Dragon build: kudos are a tally on the story. A reader picks chips and sends them once; the
 * picks are added to the story's tally with no link to the reader, and can't be changed after.
 * A comment can go with them (or alone); only the author sees it. A link anywhere refuses the
 * whole send.
 * A signed-in reader sends once per story, ever; an anonymous visitor (when the author allows
 * it) once per story per day. Every sender is held to [KudosSendLimiter]'s per-address limit.
 */
class StoryKudosRepository(
	private val storyKudosDao: StoryKudosDao,
	private val projectDao: ProjectDao,
	private val projectMemberDao: ProjectMemberDao,
	private val sendLimiter: KudosSendLimiter,
	private val clock: Clock,
) {

	/** The row ID kudos are keyed by, or null if the author has no such project. */
	@OptIn(UncheckedOwner::class)
	suspend fun findProjectId(authorId: Long, projectUuid: ProjectId): Long? =
		projectDao.getProjectIdOrNull(OwnerId.unchecked(authorId), projectUuid)

	/** The owner and co-authors write the story, so neither may give it kudos. */
	suspend fun isStoryAuthor(projectId: Long, authorId: Long, userId: Long): Boolean =
		userId == authorId || projectMemberDao.isMember(projectId, userId)

	suspend fun hasSent(projectId: Long, sender: KudosSender): Boolean = storyKudosDao.hasSent(projectId, sender)

	/**
	 * Sends [draft] for the story. [clientAddress] is the sender's IP address, used only for the
	 * in-memory rate limit and never stored.
	 */
	suspend fun send(
		projectId: Long,
		authorId: Long,
		sender: KudosSender,
		draft: KudosDraft,
		clientAddress: String,
	): SendResult {
		if (!isEnabled(projectId)) return SendResult.Disabled
		when (sender) {
			is KudosSender.Account ->
				if (isStoryAuthor(projectId, authorId, sender.userId)) return SendResult.OwnStory

			is KudosSender.Visitor ->
				if (!allowsAnonymous(projectId)) return SendResult.SignInRequired
		}
		if (storyKudosDao.hasSent(projectId, sender)) return SendResult.AlreadySent
		validate(draft)?.let { return it }

		if (!sendLimiter.tryAcquire(clientAddress)) return SendResult.RateLimited
		val recorded = storyKudosDao.recordSend(
			projectId = projectId,
			sender = sender,
			kinds = draft.picks.mapTo(mutableSetOf()) { it.key },
			comment = draft.normalizedComment,
			authorName = draft.normalizedComment?.let { draft.normalizedName },
			sentAt = clock.now(),
		)
		if (!recorded) {
			sendLimiter.release(clientAddress)
			return SendResult.AlreadySent
		}
		return SendResult.Sent
	}

	/** A comment may be sent without picks; a name alone is not a send. */
	private fun validate(draft: KudosDraft): SendResult? {
		val comment = draft.normalizedComment
		val name = draft.normalizedName
		return when {
			isOverCap(draft.picks) -> SendResult.OverCap
			comment != null && comment.codePointCount(0, comment.length) > MAX_COMMENT_LENGTH ->
				SendResult.CommentTooLong
			name != null && name.codePointCount(0, name.length) > MAX_NAME_LENGTH -> SendResult.NameTooLong
			LinkDetector.containsLink(draft.comment) || LinkDetector.containsLink(draft.name) ->
				SendResult.LinksNotAllowed
			draft.picks.isEmpty() && comment == null -> SendResult.Empty
			else -> null
		}
	}

	fun isOverCap(picks: Set<KudosKind>): Boolean =
		KudosGroup.entries.any { group -> picks.count { it.group == group } > group.maxPicks }

	suspend fun tally(projectId: Long): KudosTally {
		val keys = KudosKind.entries.map { it.key }
		val counts = storyKudosDao.tallyForProject(projectId, keys)
			.mapNotNull { (key, count) -> KudosKind.fromKey(key)?.let { it to count } }
			.toMap()
		return KudosTally(counts = counts, sends = storyKudosDao.sendsForProject(projectId))
	}

	/** The story's comments, newest first; those after [since] (the author's last visit) are new. */
	suspend fun comments(projectId: Long, since: Instant?): List<KudosComment> =
		storyKudosDao.commentsForProject(projectId).map {
			KudosComment(
				id = it.id,
				body = it.body,
				name = it.authorName,
				createdAt = it.createdAt,
				isNew = since == null || it.createdAt > since,
			)
		}

	suspend fun deleteComment(projectId: Long, commentId: Long): Boolean =
		storyKudosDao.deleteComment(projectId, commentId)

	/** When the author last saw the story's comments, or null if never. */
	suspend fun commentsSeenAt(projectId: Long): Instant? = storyKudosDao.commentsSeenAt(projectId)

	suspend fun markCommentsSeen(projectId: Long) = storyKudosDao.markCommentsSeen(projectId, clock.now())

	suspend fun isEnabled(projectId: Long): Boolean = !storyKudosDao.isOptedOut(projectId)

	suspend fun setEnabled(projectId: Long, enabled: Boolean) =
		storyKudosDao.setOptedOut(projectId, optedOut = !enabled)

	/** Whether readers may send kudos without signing in (off unless the author turns it on). */
	suspend fun allowsAnonymous(projectId: Long): Boolean = storyKudosDao.allowsAnonymous(projectId)

	suspend fun setAllowsAnonymous(projectId: Long, allowed: Boolean) =
		storyKudosDao.setAllowsAnonymous(projectId, allowed)

	companion object {
		const val MAX_COMMENT_LENGTH = 1000
		const val MAX_NAME_LENGTH = 100

		/**
		 * The picks a draft shows after a chip changed. Picking a second reaction swaps it in for
		 * the one [shown] before, so a whole-form post with both checked keeps only the new one.
		 */
		fun draftPicks(requested: Set<KudosKind>, shown: Set<KudosKind>): Set<KudosKind> {
			val reactions = requested.filter { it.group == KudosGroup.REACTION }.toSet()
			if (reactions.size <= 1) return requested
			val newlyPicked = reactions - shown
			return if (newlyPicked.size == 1) requested - (reactions - newlyPicked) else requested
		}
	}
}
