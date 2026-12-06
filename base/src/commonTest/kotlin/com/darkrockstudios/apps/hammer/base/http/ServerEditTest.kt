package com.darkrockstudios.apps.hammer.base.http

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class ServerEditTest {
	private val at = Instant.parse("2026-11-07T20:15:00Z")

	@Test
	fun `a name survives the headers, accents and all`() {
		val edit = ServerEdit("Zoë Ångström-Ōta", at)
		val headers = edit.toHeaders()

		assertTrue(headers.getValue(HEADER_EDITED_BY).all { it.code < 0x80 }, "Headers carry only ASCII")
		assertEquals(edit, ServerEdit.fromHeaders(headers[HEADER_EDITED_BY], headers[HEADER_EDITED_AT]))
	}

	@Test
	fun `a percent sign in a name is encoded too`() {
		val edit = ServerEdit("100% Ink", at)
		val headers = edit.toHeaders()

		assertEquals(edit, ServerEdit.fromHeaders(headers[HEADER_EDITED_BY], headers[HEADER_EDITED_AT]))
	}

	@Test
	fun `missing or malformed headers give no edit`() {
		assertNull(ServerEdit.fromHeaders(null, at.toString()))
		assertNull(ServerEdit.fromHeaders("Ltlyaoi", null))
		assertNull(ServerEdit.fromHeaders("Ltlyaoi", "yesterday"))
		assertNull(ServerEdit.fromHeaders("bad%2", at.toString()))
	}
}
