package com.darkrockstudios.apps.hammer.kudos

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class KudosSendLimiterTest {

	private var clockNow = Instant.parse("2026-11-19T12:00:00Z")
	private val clock = object : Clock {
		override fun now() = clockNow
	}

	@Test
	fun `three sends per address per hour, then a wait`() {
		val limiter = KudosSendLimiter(clock)

		repeat(3) { assertTrue(limiter.tryAcquire("198.51.100.20")) }
		assertFalse(limiter.tryAcquire("198.51.100.20"))
		assertTrue(limiter.tryAcquire("192.0.2.1"), "another address has its own sends")

		// The window slides: the first send ages out an hour after it was made.
		clockNow += 59.minutes
		assertFalse(limiter.tryAcquire("198.51.100.20"))
		clockNow += 2.minutes
		assertTrue(limiter.tryAcquire("198.51.100.20"))
	}

	@Test
	fun `a released send is given back`() {
		val limiter = KudosSendLimiter(clock)

		repeat(3) { assertTrue(limiter.tryAcquire("a")) }
		limiter.release("a")
		assertTrue(limiter.tryAcquire("a"))
		assertFalse(limiter.tryAcquire("a"))
	}
}
