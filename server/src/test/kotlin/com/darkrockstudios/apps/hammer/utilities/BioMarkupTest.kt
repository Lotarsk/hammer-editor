package com.darkrockstudios.apps.hammer.utilities

import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Little Dragon build: `<br>` and `&nbsp;` in a bio (see [BioMarkup]). */
class BioMarkupTest {
	private val renderer = MarkdownRenderer()

	private fun String.hasNbsp() = contains("&nbsp;") || contains("&#160;") || contains(' ')

	@Test
	fun `the visual editor's escaped forms, raw tags and self-closing tags all read as breaks`() {
		assertEquals("a<br>b<br>c<br>d<br>e", BioMarkup.normalize("""a\<br>b<br>c<br/>d\<BR />e"""))
		assertEquals("A&nbsp;B&nbsp;C", BioMarkup.normalize("""A\&nbsp;B&nbsp;C"""))
	}

	@Test
	fun `a break typed in the visual editor is a line break on the page`() {
		val html = renderer.bioToSafeHtml("""Line one\<br>Line two""")
		assertContains(html, "Line one<br />Line two")
	}

	@Test
	fun `a non-breaking space typed in the visual editor is one on the page`() {
		val html = renderer.bioToSafeHtml("""Mr.\&nbsp;Smith""")
		assertTrue(html.hasNbsp(), html)
		assertFalse(html.contains("&amp;nbsp;"), html)
	}

	@Test
	fun `a poem keeps its indents, each line indented by its own run of non-breaking spaces`() {
		// As the visual editor saves it: Shift+Enter is `\` at the end of a line, and each typed
		// `&nbsp;` is escaped.
		val poem = "The first line\\\n\\&nbsp;\\&nbsp;\\&nbsp;\\&nbsp;indented once\\\n" +
			"\\&nbsp;\\&nbsp;\\&nbsp;\\&nbsp;\\&nbsp;\\&nbsp;\\&nbsp;\\&nbsp;indented twice"
		val html = renderer.bioToSafeHtml(poem)
		val nbsp = "(?:&nbsp;|&#160;| )"
		assertFalse(html.contains("<pre") || html.contains("<code"), html)
		assertTrue(Regex("The first line<br />\\s*(?:$nbsp){4}indented once<br />\\s*(?:$nbsp){8}indented twice").containsMatchIn(html), html)
	}

	@Test
	fun `a break on a line of its own is still a break`() {
		val html = renderer.bioToSafeHtml("First paragraph\n\n<br>\n\nSecond")
		assertContains(html, "<br />")
		assertFalse(html.contains("&lt;br"), html)
	}

	@Test
	fun `every other tag still shows as text`() {
		val html = renderer.bioToSafeHtml("""I like <b>bold</b>\<br><br onclick="alert(1)">x""")
		assertContains(html, "&lt;b&gt;bold&lt;/b&gt;")
		assertFalse(html.contains("<b>"), html)
		assertFalse(html.contains("onclick=\"alert"), html)
		assertEquals(1, Regex("<br />").findAll(html).count(), html)
	}

	@Test
	fun `without allowBreaks the renderer still shows a break as text, as upstream does`() {
		val html = renderer.markdownToSafeHtml("a<br>b", escapeHtml = true)
		assertContains(html, "&lt;br&gt;")
	}

	@Test
	fun `a preview reads a break as a new line and keeps the non-breaking space`() {
		val first = bioPreview("""First line\<br>Second line""", firstLine = true)
		assertEquals("First line", first)
		val whole = bioPreview("""One\<br>Two Mr.\&nbsp;Smith""")
		assertEquals("One Two Mr. Smith", whole)
	}
}
