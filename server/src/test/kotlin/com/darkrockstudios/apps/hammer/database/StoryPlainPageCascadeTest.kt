package com.darkrockstudios.apps.hammer.database

import app.cash.sqldelight.db.SqlDriver
import com.darkrockstudios.apps.hammer.database.migration.PostgresUpgradeTestSupport
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Little Dragon build: a story's plain page setting goes with its project. Runs on an isolated database
 * with foreign keys enforced (the shared test database turns them off), on a fresh install and on
 * one migrated up from the version-1 baseline.
 */
class StoryPlainPageCascadeTest {

	@Test
	fun `deleting a project deletes its plain page setting on a fresh install`() {
		val db = PostgresUpgradeTestSupport.freshDatabase()
		PostgresSchemaInitializer.initialize(db.driver)
		assertCascades(db.driver)
	}

	@Test
	fun `deleting a project deletes its plain page setting on a migrated database`() {
		val db = PostgresUpgradeTestSupport.freshDatabase()
		PostgresUpgradeTestSupport.applyScript(db.driver, PostgresUpgradeTestSupport.loadBaseline(1))
		ServerDatabase.Schema.migrate(db.driver, 1L, ServerDatabase.Schema.version)
		assertCascades(db.driver)
	}

	private fun assertCascades(driver: SqlDriver) {
		val database = buildServerDatabase(driver)
		val owner = 1L
		val kept = "11111111-1111-1111-1111-111111111111"
		val deleted = "22222222-2222-2222-2222-222222222222"
		PostgresUpgradeTestSupport.applyScript(
			driver,
			"""
			INSERT INTO account (id, email, password_hash, cipher_secret, is_admin, created, last_sync)
			VALUES ($owner, 'plain@example.com', 'h', 's', FALSE, '2024-01-01 00:00:00Z', '2024-01-01 00:00:00Z');
			""".trimIndent(),
		)
		database.projectQueries.createProject(owner, "Kept", kept)
		database.projectQueries.createProject(owner, "Deleted", deleted)
		val keptRow = database.projectQueries.getProjectId(owner, kept).executeAsOne()
		val deletedRow = database.projectQueries.getProjectId(owner, deleted).executeAsOne()
		val plain = database.storyPlainPageQueries
		plain.setPlain(keptRow)
		plain.setPlain(deletedRow)

		database.projectQueries.deleteProject(owner, deleted)

		assertFalse(plain.isPlain(deletedRow).executeAsOne())
		assertTrue(plain.isPlain(keptRow).executeAsOne())
	}
}
