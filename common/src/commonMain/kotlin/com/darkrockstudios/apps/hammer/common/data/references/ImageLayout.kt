package com.darkrockstudios.apps.hammer.common.data.references

/**
 * How an image embedded in text is laid out on its line: drawn at [widthPercent] of the text width
 * (null: the default size), against the side [align] names (null: centred). With [wrap], an aligned
 * image floats on its side and the text that follows flows around it, where the format can do that
 * (the web reader and EPUB); elsewhere it keeps a line of its own. A centred image never wraps.
 * Stored on the image's source; see [ImageReferenceSyntax.reference].
 */
data class ImageLayout(
	val widthPercent: Int? = null,
	val align: ImageAlign? = null,
	val wrap: Boolean = false,
) {
	/** Whether the text flows around this image: [wrap] on an aligned one. */
	val wraps: Boolean get() = wrap && align != null

	companion object {
		val DEFAULT = ImageLayout()
	}
}

/** [key] is how a source spells the side. */
enum class ImageAlign(val key: String) {
	LEFT("left"),
	RIGHT("right"),
}
