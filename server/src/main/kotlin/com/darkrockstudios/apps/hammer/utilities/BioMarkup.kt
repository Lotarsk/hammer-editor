package com.darkrockstudios.apps.hammer.utilities

import com.darkrockstudios.apps.hammer.frontend.utils.metaDescription

/**
 * Little Dragon build: an author bio may use `<br>` for a line break and `&nbsp;` for a non-breaking
 * space, as it could before upstream's visual bio editor (#1172).
 *
 * Upstream shows any HTML in a bio as text, and the visual editor saves what is typed into it as
 * markdown escapes (`\<br>`, `\&nbsp;`) so that it stays text. For these two, and only these two,
 * this build reads the escaped form as meant: a bio typed in the visual editor, written before it,
 * or with `<br/>` / `<br />` all come out the same. Every other tag still shows as text.
 */
internal object BioMarkup {
	private val BREAK = Regex("""\\?<br\s*/?>""", RegexOption.IGNORE_CASE)
	private val NBSP = Regex("""\\?&nbsp;""")

	/** [bio] with every break as `<br>` and every non-breaking space as `&nbsp;`, unescaped. */
	fun normalize(bio: String): String = bio.replace(BREAK, "<br>").replace(NBSP, "&nbsp;")

	/** [bio] for a plain-text preview: a break is a new line, as an Enter in the bio is. */
	fun forPlainText(bio: String): String = normalize(bio).replace("<br>", "\n")
}

/** A bio as sanitized HTML, with its line breaks and non-breaking spaces (see [BioMarkup]). */
internal fun MarkdownRenderer.bioToSafeHtml(bio: String): String =
	markdownToSafeHtml(BioMarkup.normalize(bio), escapeHtml = true, allowBreaks = true)

/** A bio's plain-text preview (see [metaDescription]), with a break read as a new line. */
internal fun bioPreview(bio: String?, maxLength: Int = 160, firstLine: Boolean = false): String? =
	metaDescription(bio?.let(BioMarkup::forPlainText), maxLength, firstLine)
