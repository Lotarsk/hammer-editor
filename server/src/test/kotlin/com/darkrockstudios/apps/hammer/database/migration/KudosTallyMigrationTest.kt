package com.darkrockstudios.apps.hammer.database.migration

import com.darkrockstudios.apps.hammer.database.ServerDatabase
import com.darkrockstudios.apps.hammer.database.buildServerDatabase
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Little Dragon build: migration 20 -> 21 converts the per-account story_kudos rows into the story's
 * tally, marks their givers as having had their one send, and drops the old table.
 */
class KudosTallyMigrationTest {

	@Test
	fun `existing kudos are converted into the tally`() {
		val db = PostgresUpgradeTestSupport.freshDatabase()
		PostgresUpgradeTestSupport.applyScript(db.driver, PostgresUpgradeTestSupport.loadBaseline(1))
		PostgresUpgradeTestSupport.applyScript(db.driver, SEED_V1)
		ServerDatabase.Schema.migrate(db.driver, 1L, BEFORE_TALLY)
		PostgresUpgradeTestSupport.applyScript(db.driver, SEED_OLD_KUDOS)

		ServerDatabase.Schema.migrate(db.driver, BEFORE_TALLY, ServerDatabase.Schema.version)

		val kudos = buildServerDatabase(db.driver).storyKudosQueries
		val kinds = listOf("prose", "plot", "moved_me", "twist")
		assertEquals(
			mapOf("prose" to 2L, "plot" to 1L, "moved_me" to 1L, "twist" to 1L),
			kudos.tallyForProject(1, kinds).executeAsList().associate { it.kind to it.picks },
		)
		// Readers 3 and 4 gave kudos; reader 5's account awaits deletion and is left out.
		assertEquals(2L, kudos.sendsForProject(1).executeAsOne())
		assertTrue(kudos.hasGiven(1, 3).executeAsOne())
		assertTrue(kudos.hasGiven(1, 4).executeAsOne())
		assertFalse(kudos.hasGiven(1, 5).executeAsOne())
		// The opt-out survives, and nothing else is on the other story.
		assertTrue(kudos.isOptedOut(1).executeAsOne())
		assertEquals(0L, kudos.sendsForProject(2).executeAsOne())

		db.withConnection { conn ->
			conn.metaData.getTables(null, "public", "story_kudos", null).use { rs ->
				assertFalse(rs.next(), "the per-account story_kudos table is dropped")
			}
		}
	}

	private companion object {
		/** The schema version 20.sqm upgrades from. */
		const val BEFORE_TALLY = 20L

		val SEED_V1 = """
			INSERT INTO account (id, email, password_hash, cipher_secret, is_admin, created, last_sync)
			VALUES (2, 'author@example.com', 'h', 's', FALSE, '2024-01-01 00:00:00Z', '2024-01-01 00:00:00Z');
			INSERT INTO account (id, email, password_hash, cipher_secret, is_admin, created, last_sync)
			VALUES (3, 'r3@example.com', 'h', 's', FALSE, '2024-01-01 00:00:00Z', '2024-01-01 00:00:00Z');
			INSERT INTO account (id, email, password_hash, cipher_secret, is_admin, created, last_sync)
			VALUES (4, 'r4@example.com', 'h', 's', FALSE, '2024-01-01 00:00:00Z', '2024-01-01 00:00:00Z');
			INSERT INTO account (id, email, password_hash, cipher_secret, is_admin, created, last_sync)
			VALUES (5, 'r5@example.com', 'h', 's', FALSE, '2024-01-01 00:00:00Z', '2024-01-01 00:00:00Z');

			INSERT INTO project (id, uuid, user_id, name, last_id, last_sync)
			VALUES (1, '11111111-1111-1111-1111-111111111111', 2, 'Insurgency', 0, '2024-01-01 00:00:00Z');
			INSERT INTO project (id, uuid, user_id, name, last_id, last_sync)
			VALUES (2, '22222222-2222-2222-2222-222222222222', 2, 'Other', 0, '2024-01-01 00:00:00Z');
		""".trimIndent()

		val SEED_OLD_KUDOS = """
			UPDATE account SET deleted_at = '2026-11-01 00:00:00Z' WHERE id = 5;

			INSERT INTO story_kudos (project_id, user_id, kind) VALUES (1, 3, 'prose');
			INSERT INTO story_kudos (project_id, user_id, kind) VALUES (1, 3, 'moved_me');
			INSERT INTO story_kudos (project_id, user_id, kind) VALUES (1, 4, 'prose');
			INSERT INTO story_kudos (project_id, user_id, kind) VALUES (1, 4, 'plot');
			INSERT INTO story_kudos (project_id, user_id, kind) VALUES (1, 4, 'twist');
			INSERT INTO story_kudos (project_id, user_id, kind) VALUES (1, 5, 'prose');

			INSERT INTO story_kudos_opt_out (project_id) VALUES (1);
		""".trimIndent()
	}
}
