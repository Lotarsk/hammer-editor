package com.darkrockstudios.apps.hammer.base.http

import kotlin.time.Instant

/**
 * Who last saved an entity's server copy, and when. On a project shared between authors it tells a
 * conflict's two sides apart; it travels in the [HEADER_EDITED_BY] and [HEADER_EDITED_AT] headers.
 */
data class ServerEdit(val editorName: String, val editedAt: Instant) {
	/** The header values for this edit: the name percent-encoded, as headers carry only ASCII. */
	fun toHeaders(): Map<String, String> = mapOf(
		HEADER_EDITED_BY to encodeName(editorName),
		HEADER_EDITED_AT to editedAt.toString(),
	)

	companion object {
		/** The edit the headers describe, or null when either is missing or malformed. */
		fun fromHeaders(editedBy: String?, editedAt: String?): ServerEdit? {
			if (editedBy.isNullOrBlank() || editedAt.isNullOrBlank()) return null
			val name = decodeName(editedBy) ?: return null
			val at = runCatching { Instant.parse(editedAt) }.getOrNull() ?: return null
			return ServerEdit(name, at)
		}

		private const val HEX = "0123456789ABCDEF"

		internal fun encodeName(name: String): String = buildString {
			for (byte in name.encodeToByteArray()) {
				val b = byte.toInt() and 0xFF
				val c = b.toChar()
				if (c.isLetterOrDigit() && b < 0x80 || c in "-._~ ") {
					append(c)
				} else {
					append('%').append(HEX[b shr 4]).append(HEX[b and 0xF])
				}
			}
		}

		internal fun decodeName(encoded: String): String? {
			val bytes = ArrayList<Byte>(encoded.length)
			var i = 0
			while (i < encoded.length) {
				val c = encoded[i]
				if (c == '%') {
					if (i + 2 >= encoded.length) return null
					val hi = HEX.indexOf(encoded[i + 1].uppercaseChar())
					val lo = HEX.indexOf(encoded[i + 2].uppercaseChar())
					if (hi < 0 || lo < 0) return null
					bytes += ((hi shl 4) or lo).toByte()
					i += 3
				} else {
					if (c.code >= 0x80) return null
					bytes += c.code.toByte()
					i++
				}
			}
			return bytes.toByteArray().decodeToString()
		}
	}
}
