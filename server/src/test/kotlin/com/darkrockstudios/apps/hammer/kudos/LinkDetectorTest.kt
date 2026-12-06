package com.darkrockstudios.apps.hammer.kudos

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LinkDetectorTest {

	@Test
	fun `web addresses are found`() {
		listOf(
			"https://example.org",
			"read more at http://x.y/z",
			"HTTPS://LOUD.EXAMPLE",
			"ftp://files.example",
			"www.example.org",
			"WWW.Example.Org",
			"go to cheap-pills.com now",
			"Example.COM".lowercase(),
			"Example.com",
			"spam.co.uk/offer",
			"bit.ly/abc",
			"seo.ru",
			"<a href=\"x\">click</a>",
		).forEach { assertTrue(LinkDetector.containsLink(it), it) }
	}

	@Test
	fun `ordinary prose is not a link`() {
		listOf(
			"I loved it. It was great.",
			"It ended.It was perfect.",
			"e.g. the ending, i.e. chapter 3.5",
			"Five stars... no, six!",
			"The company of wolves",
			"Mr. Smith and Dr. Jones",
			"See you at 3.30 tomorrow",
			"A comment with a :// in the middle? no scheme",
		).forEach { assertFalse(LinkDetector.containsLink(it), it) }
	}
}
