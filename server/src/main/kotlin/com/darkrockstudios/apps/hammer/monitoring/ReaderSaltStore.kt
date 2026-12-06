package com.darkrockstudios.apps.hammer.monitoring

import com.darkrockstudios.apps.hammer.database.DailySalt
import com.darkrockstudios.apps.hammer.database.PublishedStoryReaderDao

/** Where [StoryReaderCollector] keeps the current day's visitor-hash salt. */
interface ReaderSaltStore {
	suspend fun load(): DailySalt?
	suspend fun store(salt: DailySalt)
}

/** Holds the salt only in memory, so a restart starts a new one. For tests and tools. */
class InMemoryReaderSaltStore : ReaderSaltStore {
	@Volatile
	private var salt: DailySalt? = null

	override suspend fun load(): DailySalt? = salt

	override suspend fun store(salt: DailySalt) {
		this.salt = salt
	}
}

/** Keeps the salt in the database, so a restart the same day hashes each visitor as before. */
class DatabaseReaderSaltStore(
	private val publishedStoryReaderDao: PublishedStoryReaderDao,
) : ReaderSaltStore {
	override suspend fun load(): DailySalt? = publishedStoryReaderDao.currentSalt()

	override suspend fun store(salt: DailySalt) = publishedStoryReaderDao.storeSalt(salt)
}
