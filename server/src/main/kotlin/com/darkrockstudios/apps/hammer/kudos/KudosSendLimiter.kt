package com.darkrockstudios.apps.hammer.kudos

import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * At most [limit] kudos sends per IP address per [window], across all stories. A reader spends
 * longer than twenty minutes on a story, so more than that is a script; a household of readers
 * sending from one address stays well inside it.
 *
 * Held only in memory: no address is written anywhere, and an address is forgotten once its
 * sends are older than the window (or on restart).
 */
class KudosSendLimiter(
	private val clock: Clock,
	private val limit: Int = DEFAULT_LIMIT,
	private val window: Duration = 1.hours,
) {
	private val sends = ConcurrentHashMap<String, List<Instant>>()

	@Volatile
	private var lastSweep: Instant = clock.now()

	/** Takes one of [address]'s sends for this window, or returns false if none are left. */
	fun tryAcquire(address: String): Boolean {
		val now = clock.now()
		sweep(now)
		var allowed = false
		sends.compute(address) { _, times ->
			val recent = times.orEmpty().filter { now - it < window }
			if (recent.size < limit) {
				allowed = true
				recent + now
			} else {
				recent
			}
		}
		return allowed
	}

	/** Gives back the send just taken, when it didn't go through after all. */
	fun release(address: String) {
		sends.computeIfPresent(address) { _, times -> times.dropLast(1).ifEmpty { null } }
	}

	private fun sweep(now: Instant) {
		if (now - lastSweep < window) return
		lastSweep = now
		sends.entries.removeIf { (_, times) -> times.all { now - it >= window } }
	}

	companion object {
		const val DEFAULT_LIMIT = 3
	}
}
