package com.darkrockstudios.apps.hammer.collaboration

import com.darkrockstudios.apps.hammer.CollaborationEventQueries
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The collaboration record (Little Dragon build) is append-only: its queries insert and select, nothing else. */
class CollaborationEventAppendOnlyTest {
	@Test
	fun `the generated queries can only insert and select`() {
		val names = CollaborationEventQueries::class.java.declaredMethods.map { it.name }.toSet()
		val writers = names.filter { name ->
			listOf("update", "delete", "set", "remove", "clear").any { name.startsWith(it) }
		}
		assertEquals(emptyList(), writers)
		assertTrue("insertEvent" in names)
	}

	@Test
	fun `the DAO offers no way to change or remove a row`() {
		val names = CollaborationEventDao::class.java.declaredMethods.map { it.name }
		assertTrue(names.none { it.startsWith("update") || it.startsWith("delete") || it.startsWith("remove") })
	}
}
