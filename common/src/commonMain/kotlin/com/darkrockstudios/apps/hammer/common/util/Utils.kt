package com.darkrockstudios.apps.hammer.common.util

import com.darkrockstudios.apps.hammer.base.BuildMetadata
import com.darkrockstudios.apps.hammer.common.getInDevelopmentMode

fun getAppVersionString(): String {
	return if (getInDevelopmentMode()) {
		"v${BuildMetadata.APP_VERSION}-dev"
	} else {
		"v${BuildMetadata.APP_VERSION}"
	}
}

/**
 * Whether [latestVersion], the tag of upstream's latest GitHub release, is a new version for this
 * build. Never for a Little Dragon build (`4.LD.1`): an upstream release isn't its update, and would
 * replace it.
 */
fun isNewVersionAvailable(latestVersion: String, curVersion: String = getAppVersionString()): Boolean {
	if (isLittleDragonVersion(curVersion)) return false
	return stripReleaseSuffix(latestVersion) != stripReleaseSuffix(curVersion)
		&& curVersion.endsWith("-dev").not()
}

/** Whether [version] (`v4.LD.1`, or `v4.LD.1-dev`) names a Little Dragon build. */
fun isLittleDragonVersion(version: String): Boolean = version.contains(".LD.")

/**
 * Strips a `+platform+platform` partial-release suffix from a tag string,
 * leaving the bare `vX.Y.Z` (or `vX.Y.Z-dev`). No-op if no `+` is present.
 */
fun stripReleaseSuffix(version: String): String = version.substringBefore('+')