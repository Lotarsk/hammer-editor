package com.darkrockstudios.apps.hammer.kudos

/**
 * Finds web addresses in kudos comments and names, which the Little Dragon build treats as spam: a send
 * containing one is refused whole. It catches anything with a scheme (`https://`), `www.`, an
 * HTML link, and bare domains under the TLDs spam uses most. The ending must be in lower case,
 * so prose that drops a space after a full stop ("It ended.It was...") isn't caught.
 */
object LinkDetector {
	private val scheme = Regex("""[a-z][a-z0-9+.\-]*://""", RegexOption.IGNORE_CASE)
	private val www = Regex("""\bwww\d{0,3}\.""", RegexOption.IGNORE_CASE)
	private val htmlLink = Regex("""<\s*a\s|href\s*=""", RegexOption.IGNORE_CASE)

	// Common words ("in", "me", "to", "it", "one", ...) are left out so prose isn't mistaken for a link.
	private const val TLDS = "com|net|org|info|biz|io|co|ly|gl|gg|tv|xyz|top|site|online|club|shop|" +
		"store|app|dev|link|click|ru|cn|uk|de|fr|ca|au|tk|ml|ga|cf|gq|ws|cc|su|pw|icu|vip|bid|loan|tech|" +
		"space|website|mobi|pro|blog|nl|eu|br|jp|pl|ch|nz|za|kr|ua|vn|ph|sg|hk|tw|mx|ar|cl"
	private val bareDomain =
		Regex("""\b[A-Za-z0-9](?:[A-Za-z0-9\-]*[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9\-]*[A-Za-z0-9])?)*\.(?:$TLDS)\b""")

	fun containsLink(text: String): Boolean =
		scheme.containsMatchIn(text) || www.containsMatchIn(text) || htmlLink.containsMatchIn(text) ||
			bareDomain.containsMatchIn(text)
}
