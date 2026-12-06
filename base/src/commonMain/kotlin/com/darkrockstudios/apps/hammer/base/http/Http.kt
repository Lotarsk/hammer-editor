package com.darkrockstudios.apps.hammer.base.http

const val AUTH_REALM = "User Resources"

const val HAMMER_PROTOCOL_HEADER = "X-Hammer-Protocol-Version"
const val HAMMER_PROTOCOL_VERSION = 4
const val HEADER_SERVER_VERSION = "X-Server-Version"
const val HEADER_CLIENT_VERSION = "X-Client-Version"
const val HEADER_SYNC_ID = "X-Sync-Id"
const val HEADER_ENTITY_HASH = "X-Entity-Hash"
const val HEADER_ORIGINAL_HASH = "X-Original-Hash"
const val HEADER_ENTITY_TYPE = "X-Entity-Type"

/**
 * Who last saved an entity's server copy (percent-encoded UTF-8; see [ServerEdit]). Sent on an
 * upload conflict, and on a download or accepted upload of a project shared between authors.
 */
const val HEADER_EDITED_BY = "X-Edited-By"

/** When the entity's server copy was last saved, as an ISO-8601 instant; pairs with [HEADER_EDITED_BY]. */
const val HEADER_EDITED_AT = "X-Edited-At"

const val API_ROUTE_PREFIX = "api"

/** HTTP 451: account creation is gated on accepting the server's Terms of Service. */
const val HTTP_STATUS_TERMS_OF_SERVICE = 451