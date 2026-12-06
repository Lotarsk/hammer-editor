package com.darkrockstudios.build

/**
 * The version a Little Dragon build reports: the upstream major version, then `LD` and our own build
 * number, e.g. `4.LD.1` for [appVersion] `4.0.0` and [ldNumber] `1`.
 *
 * It is what the apps and the server call themselves (BuildMetadata.APP_VERSION, so also the key that
 * versions the server's CSS and JS), Android's version name and the .deb's version. Packaging that only
 * takes numbers (the Android version code, MSI) keeps using [appVersion].
 *
 * Bump `ld` in gradle/libs.versions.toml for every build that goes out, and always when CSS or JS
 * changed: browsers keep an asset with the same version forever.
 */
fun ldVersion(appVersion: String, ldNumber: String): String {
	require(ldNumber.toIntOrNull()?.let { it > 0 } == true) { "The ld version must be a positive number, not \"$ldNumber\"" }
	return "${appVersion.substringBefore('.')}.LD.$ldNumber"
}
