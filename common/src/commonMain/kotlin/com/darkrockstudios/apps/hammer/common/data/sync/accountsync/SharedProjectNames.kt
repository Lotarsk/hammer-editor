package com.darkrockstudios.apps.hammer.common.data.sync.accountsync

private const val SHARED_SUFFIX = "shared"
private const val MAX_SHARED_NAME_ATTEMPTS = 10

/**
 * Little Dragon build: the local names a shared book may take, in order: its own name, then
 * "Name (shared)", "Name (shared 2)" and so on, for when the name is already taken on this device.
 * [localName] is already safe to store.
 */
fun sharedNameCandidates(localName: String): Sequence<String> =
	(1..MAX_SHARED_NAME_ATTEMPTS).asSequence().map { n ->
		when (n) {
			1 -> localName
			2 -> "$localName ($SHARED_SUFFIX)"
			else -> "$localName ($SHARED_SUFFIX ${n - 1})"
		}
	}
