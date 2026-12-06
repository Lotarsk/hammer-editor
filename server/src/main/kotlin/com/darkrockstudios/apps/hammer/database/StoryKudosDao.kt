package com.darkrockstudios.apps.hammer.database

import com.darkrockstudios.apps.hammer.utilities.injectIoDispatcher
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import kotlin.time.Instant

/** Who is sending kudos, as far as the once-only rules need to know. */
sealed interface KudosSender {
	/** A signed-in reader: once per story, ever. */
	data class Account(val userId: Long) : KudosSender

	/** An anonymous visitor, by the read counter's visitor hash: once per story per UTC day. */
	data class Visitor(val dayBucket: Instant, val visitorHash: String) : KudosSender
}

/** A comment as stored: plain text, with the name the reader typed, or null for anonymous. */
data class StoredKudosComment(
	val id: Long,
	val body: String,
	val authorName: String?,
	val createdAt: Instant,
)

open class StoryKudosDao(
	database: Database,
) : KoinComponent {

	private val ioDispatcher by injectIoDispatcher()
	private val queries = database.serverDatabase.storyKudosQueries

	open suspend fun hasSent(projectId: Long, sender: KudosSender): Boolean = withContext(ioDispatcher) {
		when (sender) {
			is KudosSender.Account -> queries.hasGiven(projectId, sender.userId).executeAsOne()
			is KudosSender.Visitor ->
				queries.hasVisitorSent(projectId, sender.dayBucket, sender.visitorHash).executeAsOne()
		}
	}

	/**
	 * Records one send: marks [sender] as having sent, adds [kinds] to the tally and keeps
	 * [comment] (with [authorName]) if there is one. Returns false, writing nothing, when the
	 * sender had already sent (a race with their other tab).
	 */
	open suspend fun recordSend(
		projectId: Long,
		sender: KudosSender,
		kinds: Set<String>,
		comment: String? = null,
		authorName: String? = null,
		sentAt: Instant? = null,
	): Boolean =
		withContext(ioDispatcher) {
			queries.transactionWithResult {
				val claimed = when (sender) {
					is KudosSender.Account -> queries.claimGiver(projectId, sender.userId).value > 0
					is KudosSender.Visitor -> {
						queries.deleteVisitorsBefore(sender.dayBucket)
						queries.claimVisitor(projectId, sender.dayBucket, sender.visitorHash).value > 0
					}
				}
				if (!claimed) return@transactionWithResult false
				kinds.forEach { queries.addPick(projectId, it) }
				if (kinds.isNotEmpty()) queries.addSend(projectId)
				if (comment != null) {
					queries.insertComment(projectId, comment, authorName, requireNotNull(sentAt) { "a comment needs its time" })
				}
				true
			}
		}

	open suspend fun tallyForProject(projectId: Long, kinds: Collection<String>): Map<String, Long> =
		withContext(ioDispatcher) {
			queries.tallyForProject(projectId, kinds).executeAsList().associate { it.kind to it.picks }
		}

	open suspend fun sendsForProject(projectId: Long): Long = withContext(ioDispatcher) {
		queries.sendsForProject(projectId).executeAsOne() ?: 0L
	}

	open suspend fun commentsForProject(projectId: Long): List<StoredKudosComment> = withContext(ioDispatcher) {
		queries.commentsForProject(projectId).executeAsList().map {
			StoredKudosComment(id = it.id, body = it.body, authorName = it.author_name, createdAt = it.created_at)
		}
	}

	/** Returns whether a comment of the story was deleted. */
	open suspend fun deleteComment(projectId: Long, commentId: Long): Boolean = withContext(ioDispatcher) {
		queries.deleteComment(commentId, projectId).value > 0
	}

	open suspend fun commentsSeenAt(projectId: Long): Instant? = withContext(ioDispatcher) {
		queries.commentsSeenAt(projectId).executeAsOneOrNull()
	}

	open suspend fun markCommentsSeen(projectId: Long, seenAt: Instant): Unit = withContext(ioDispatcher) {
		queries.markCommentsSeen(projectId, seenAt)
	}

	open suspend fun isOptedOut(projectId: Long): Boolean = withContext(ioDispatcher) {
		queries.isOptedOut(projectId).executeAsOne()
	}

	open suspend fun setOptedOut(projectId: Long, optedOut: Boolean): Unit = withContext(ioDispatcher) {
		if (optedOut) queries.optOut(projectId) else queries.optIn(projectId)
	}

	open suspend fun allowsAnonymous(projectId: Long): Boolean = withContext(ioDispatcher) {
		queries.allowsAnonymous(projectId).executeAsOne()
	}

	open suspend fun setAllowsAnonymous(projectId: Long, allowed: Boolean): Unit = withContext(ioDispatcher) {
		if (allowed) queries.allowAnonymous(projectId) else queries.requireSignIn(projectId)
	}
}
