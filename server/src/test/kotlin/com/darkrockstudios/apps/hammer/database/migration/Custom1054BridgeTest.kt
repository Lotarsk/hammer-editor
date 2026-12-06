package com.darkrockstudios.apps.hammer.database.migration

import com.darkrockstudios.apps.hammer.database.ServerDatabase
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Little Dragon build: the live server's database moves to this build with no bridge.
 *
 * That server ran the custom-1054 line, whose migrations 14-24 hold the same SQL as this build's
 * 14-24 in another order (upstream took three of them and numbered them 14-16; ours followed).
 * It records `_schema_version` 25, which is also this build's latest, so on its first boot here
 * nothing is migrated. This test replays custom-1054's order with this build's own files and
 * requires the result to match a fresh install exactly. If a migration changes, or a 25th is
 * added before the move, it fails, and the move needs a real bridge.
 *
 * Mapping (custom-1054 file -> this build's file): 14 portrait -> 14, 15 continuous pages -> 19,
 * 16 last edited by -> 22, 17 pen-name invites -> 23, 18 collaboration record -> 24,
 * 19 reader salt -> 17, 20 signed-in readers -> 16, 21 kudos tally -> 20, 22 kudos comments -> 21,
 * 23 plain page -> 18, 24 mature warning -> 15. Files 1-13 are the same on both lines.
 */
class Custom1054BridgeTest {

	private val migrationsDir = File("src/main/sqldelight/migrations")

	/** This build's migration files, in the order custom-1054 ran them as its 14-24. */
	private val custom1054Order = listOf(14, 19, 22, 23, 24, 17, 16, 20, 21, 18, 15)

	@Test
	fun `the live custom-1054 database is already this build's latest schema`() {
		assertEquals(25L, ServerDatabase.Schema.version, "the live database records _schema_version 25")
		assertEquals((14..24).toSet(), custom1054Order.toSet())

		val fresh = PostgresUpgradeTestSupport.freshDatabase().let { db ->
			com.darkrockstudios.apps.hammer.database.PostgresSchemaInitializer.initialize(db.driver)
			db.withConnection(PostgresSchemaInspector::inspect)
		}

		val db = PostgresUpgradeTestSupport.freshDatabase()
		PostgresUpgradeTestSupport.applyScript(db.driver, PostgresUpgradeTestSupport.loadBaseline(1))
		ServerDatabase.Schema.migrate(db.driver, 1L, 14L)
		custom1054Order.forEach { n ->
			PostgresUpgradeTestSupport.applyScript(db.driver, File(migrationsDir, "$n.sqm").readText())
		}
		val live = db.withConnection(PostgresSchemaInspector::inspect)

		val diffs = live.diffFrom(fresh)
		assertTrue(
			diffs.isEmpty(),
			buildString {
				appendLine("custom-1054's migration order does not reach this build's schema:")
				diffs.forEach { appendLine("  - $it") }
			},
		)
	}
}
