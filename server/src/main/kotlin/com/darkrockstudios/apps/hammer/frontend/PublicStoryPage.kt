package com.darkrockstudios.apps.hammer.frontend

import com.darkrockstudios.apps.hammer.ServerConfig
import com.darkrockstudios.apps.hammer.account.AccountsRepository
import com.darkrockstudios.apps.hammer.frontend.data.UserSession
import com.darkrockstudios.apps.hammer.frontend.utils.ProjectName
import com.darkrockstudios.apps.hammer.frontend.utils.StoryLookup
import com.darkrockstudios.apps.hammer.frontend.utils.applyRevalidationHeaders
import com.darkrockstudios.apps.hammer.frontend.utils.canonicalUrl
import com.darkrockstudios.apps.hammer.frontend.utils.getLocale
import com.darkrockstudios.apps.hammer.frontend.utils.isSameOriginPost
import com.darkrockstudios.apps.hammer.frontend.utils.lookUpStory
import com.darkrockstudios.apps.hammer.frontend.utils.matchesETag
import com.darkrockstudios.apps.hammer.frontend.utils.metaDescription
import com.darkrockstudios.apps.hammer.frontend.utils.msg
import com.darkrockstudios.apps.hammer.frontend.utils.pageETag
import com.darkrockstudios.apps.hammer.frontend.utils.rememberUnlockedShare
import com.darkrockstudios.apps.hammer.frontend.utils.storyArticleJsonLd
import com.darkrockstudios.apps.hammer.frontend.utils.unlockedShares
import com.darkrockstudios.apps.hammer.monitoring.StoryReaderCollector
import com.darkrockstudios.apps.hammer.project.ProjectDefinition
import com.darkrockstudios.apps.hammer.project.ServerProjectDataRepository
import com.darkrockstudios.apps.hammer.project.access.ProjectAccessRepository
import com.darkrockstudios.apps.hammer.project.access.PublicProjectResult
import com.darkrockstudios.apps.hammer.projects.ProjectsRepository
import com.darkrockstudios.apps.hammer.story.StoryPlainPageRepository
import com.darkrockstudios.apps.hammer.database.StoryContinuousPagesDao
import com.darkrockstudios.apps.hammer.story.PaginatedStoryExportResult
import com.darkrockstudios.apps.hammer.story.SharedChapterRender
import com.darkrockstudios.apps.hammer.story.StoryImageLinks
import com.darkrockstudios.apps.hammer.story.StoryImageService
import com.darkrockstudios.apps.hammer.story.StoryImageSigner
import com.darkrockstudios.apps.hammer.story.StoryRendererService
import com.darkrockstudios.apps.hammer.story.StoryResult
import io.ktor.htmx.HxResponseHeaders
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.encodeURLPathPart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.htmx.hx
import io.ktor.server.mustache.MustacheContent
import io.ktor.server.plugins.origin
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.userAgent
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.sessions.get
import io.ktor.server.sessions.sessions
import kotlin.time.Clock

fun Route.publicStoryPage(
	storyRendererService: StoryRendererService,
	projectAccessRepository: ProjectAccessRepository,
	storyReaderCollector: StoryReaderCollector,
	accountsRepository: AccountsRepository,
	projectsRepository: ProjectsRepository,
	serverProjectDataRepository: ServerProjectDataRepository,
	storyImageService: StoryImageService,
	storyImageSigner: StoryImageSigner,
	serverConfig: ServerConfig,
	matureWarningGate: MatureWarningGate,
	clock: Clock,
	storyPlainPageRepository: StoryPlainPageRepository,
	storyContinuousPagesDao: StoryContinuousPagesDao,
) {
	route("/a/{penName}/{projectName}") {
		get {
			// A private share opens with the shares this browser has unlocked. An old link may still
			// carry the share password (?p=): it unlocks once, then the reader goes to the clean URL.
			val password = call.request.queryParameters["p"]?.takeIf { it.isNotBlank() }
			val pageParam = call.request.queryParameters["page"]
			val chapterParam = call.request.queryParameters["chapter"]
			// Where the reader asked to be, carried through the age warning and the password form.
			val requested = requestedPosition(call.request.queryParameters)

			val lookup = call.lookUpStory(
				accountsRepository,
				projectsRepository,
				projectAccessRepository,
				password = password,
				unlockedShares = call.unlockedShares(clock.now()),
			)
			if (lookup == null) {
				call.respond(HttpStatusCode.NotFound)
				return@get
			}
			val account = lookup.account
			val projectName = lookup.projectName
			val result = lookup.result

			val penNameForUrl = lookup.penNameSegment
			val projectNameForUrl = lookup.projectSegment
			// Little Dragon build: the author may show this story without the site header and footer.
			val plainPage = result !is PublicProjectResult.NotFound &&
				storyPlainPageRepository.isPlain(lookup.gatedOwnerId, lookup.gatedProjectUuid)

			// A story marked as mature is answered with the age warning, before the password form and
			// instead of the story, until this reader has accepted it. An old link carrying a share
			// password unlocks the share first (below), so the password isn't lost on the way.
			val unlockingWithLink = password != null && result is PublicProjectResult.Success
			if (result !is PublicProjectResult.NotFound && !unlockingWithLink &&
				matureWarningGate.mustWarn(call, lookup.gatedOwnerId, lookup.gatedProjectUuid)
			) {
				call.respondAgeWarning(
					lookup = lookup,
					page = requested,
					indexable = result is PublicProjectResult.Success && result.isPublic && account.community_member,
					plainPage = plainPage,
				)
				return@get
			}

			when (val resolved = result) {
				is PublicProjectResult.NotFound -> {
					call.respond(HttpStatusCode.NotFound)
				}

				is PublicProjectResult.PasswordRequired -> {
					// Show an error if a password was provided but invalid
					call.respondPasswordForm(
						penNameForUrl,
						projectNameForUrl,
						error = password != null,
						page = requested,
						plainPage = plainPage,
					)
				}

				is PublicProjectResult.Success -> {
					// A link carrying the password has done its job: remember the share in this
					// browser and move the reader to the clean URL, so the password leaves the
					// address bar, history and anything copied from it.
					if (password != null) {
						resolved.accessId?.let { accessId ->
							call.rememberUnlockedShare(accessId, password, resolved.accessExpiresAt, clock.now())
						}
						call.respondRedirect(storyLocation(penNameForUrl, projectNameForUrl, requested))
						return@get
					}

					// Shares of one story have the same URL, so a reader with one open asks for the
					// form to enter another's password.
					if (!resolved.isPublic && call.request.queryParameters[UNLOCK_PARAM] != null) {
						call.respondPasswordForm(penNameForUrl, projectNameForUrl, error = false, page = null, plainPage = plainPage)
						return@get
					}

					// Only publicly-published stories by authors who participate in the community
					// feature are indexable. `isPublic` comes from the access layer, which knows
					// whether it granted access with no password or unlocked a private share.
					val indexable = resolved.isPublic && account.community_member
					call.applyRobotsTag(indexable = indexable)

					val projectDef = ProjectDefinition(name = projectName, uuid = resolved.projectUuid)
					val storyUrl = "/a/$penNameForUrl/$projectNameForUrl"

					// Little Dragon build: the published page reads one chapter per page (?chapter=N), like
					// the author's reader, unless the author chose continuous pages (?page=N).
					val projectRowId = projectsRepository.findProjectRowId(resolved.userId, resolved.projectUuid)
					val continuous = projectRowId?.let { storyContinuousPagesDao.isContinuous(it) } == true

					// A chapter link into a story laid out as pages starts it from the top: the chapter
					// can't be mapped without rendering it, and the pages are the author's choice.
					if (continuous && chapterParam != null && pageParam == null) {
						call.respondRedirect("$storyUrl?page=1")
						return@get
					}

					// Resolved once and reused by the render below.
					// A scene-limited share prepares only its scene subset; if every selected scene
					// is gone this returns null and the link 404s like a nonexistent share.
					val prepared = storyRendererService.prepareExport(
						resolved.owner,
						resolved.projectUuid,
						resolved.sceneIds,
					)

					// An old `?page=N` link into a story read by chapter lands on the chapter where that
					// page began.
					if (!continuous && pageParam != null && chapterParam == null && prepared != null) {
						val chapter = when (
							val mapped = storyRendererService.chapterForPage(prepared, pageParam.toIntOrNull() ?: 1)
						) {
							is StoryResult.Success -> mapped.value
							else -> 1
						}
						call.respondRedirect("$storyUrl?chapter=$chapter")
						return@get
					}

					val positionParam = if (continuous) pageParam else chapterParam
					val position = positionParam?.toIntOrNull() ?: 1
					val positionKey = if (continuous) "page" else "chapter"

					suspend fun signedImageUrl(imageId: Int): String {
						val signature = storyImageSigner.sign(resolved.projectUuid, imageId)
						return "$storyUrl/image/$imageId?s=$signature"
					}

					// A story with a cover opens on it, as its own first page; the prose starts at
					// ?chapter=1 (or ?page=1).
					val coverImageUrl = storyCoverImageId(
						serverProjectDataRepository,
						storyImageService,
						resolved.owner,
						projectDef,
					)?.let { signedImageUrl(it) }
					val isCoverPage = positionParam == null && coverImageUrl != null
					val isChapterPage = !continuous && !isCoverPage
					val coverPageUrl = storyUrl

					// The page shell — everything not derived from the story render. Built first so
					// it can be hashed into the validator, then filled in with the render below.
					val model = call.withDefaults(
						mapOf(
							"page_stylesheet" to "/assets/css/story.css",
							"title" to "$projectName · ${resolved.penName} — Hammer",
							// Self-referential canonical: each page is its own indexable URL. The
							// password (?p) is never included — it's a secret and those pages are noindex.
							"canonicalUrl" to (call.canonicalUrl() + when {
								isCoverPage -> ""
								position > 1 || coverImageUrl != null -> "?$positionKey=$position"
								else -> ""
							}),
							"ogType" to "article",
							// Dynamic card only for public (password-free) access, matching the OG
							// route; a private share falls back to the static card, never a 404.
							"ogImage" to if (serverConfig.richLinkPreviews && resolved.isPublic) {
								call.canonicalUrl("/og/s/${resolved.projectUuid.id}.png")
							} else {
								call.canonicalUrl("/assets/images/og-story.png")
							},
							"page_script" to "/assets/js/story-reader.js",
							"projectName" to projectName,
							"authorPenName" to resolved.penName,
							"authorPenNameUrl" to ProjectName.penNameForUrl(resolved.penName),
						)
					)
					// In the page shell, so it is part of the page's validator.
					if (plainPage) model["plainPage"] = true
					if (resolved.isPublic) {
						model["kudosFragmentUrl"] = "$storyUrl/kudos"
					} else {
						model["passwordFormUrl"] = "$storyUrl?$UNLOCK_PARAM=1"
					}

					// Prose pages set up their reading controls from the head, before the prose paints.
					// The cover has none, so it loads only the beacon's helpers, at the end of the body.
					if (isCoverPage) {
						model["page_pre_scripts"] = listOf("/assets/js/story-reader-logic.js", "/assets/js/story-read-logic.js")
					} else {
						model["page_head_scripts"] = READER_HEAD_SCRIPTS
						model["page_pre_script"] = "/assets/js/story-reader-logic.js"
						// A chapter also loads the author's reader wiring (story-read.js) for its contents
						// dialog and arrow-key chapter turns; the beacon (story-reader.js) stays the page script.
						if (isChapterPage) {
							model["page_pre_scripts"] = listOf("/assets/js/story-read.js")
							model["isChapterPage"] = true
						}
					}

					// In the shell, so the validator changes when the cover is set or cleared, and when
					// its image reaches the server or leaves it: every page links back to the cover.
					if (coverImageUrl != null) {
						model["hasCover"] = true
						if (isCoverPage) {
							model["isCoverPage"] = true
							model["coverImageUrl"] = coverImageUrl
							model["startReadingUrl"] = "$storyUrl?$positionKey=1"
						}
					}

					// Stands in for the rest of project data (notably the declared story language
					// rendered below), so it need not be read before deciding on a 304.
					val projectDataHash = serverProjectDataRepository.loadDataHash(resolved.owner, projectDef)

					// A reader who already holds this exact page is answered without rendering it.
					// `indexable` is an explicit input: it gates the JSON-LD block but never reaches
					// the shell model. The signing key generation is too, so rotating the key
					// reissues the page's signed image links before the old generation is retired.
					// So is the share, as two shares of one story can show different scenes. The layout
					// and position are too: page 2 and chapter 2 are different pages.
					val etag = prepared?.let {
						pageETag(
							model,
							it.version,
							positionKey,
							position,
							resolved.accessId,
							indexable,
							projectDataHash,
							storyImageSigner.keyGeneration(),
						)
					}
					if (etag != null && call.matchesETag(etag)) {
						call.applyRevalidationHeaders(etag)
						call.respond(HttpStatusCode.NotModified)
						return@get
					}

					// The unique-reader count is no longer recorded here on page load — that
					// counts everyone who clicks, including bounces. Instead the page loads a
					// tiny script that fires a beacon to POST .../read once the visitor has
					// actually dwelt on the page for a few seconds (see story-reader.js). That
					// beacon is what best-effort filters out drive-by clicks.

					val exportResult: StoryResult<PublicStoryRender> = when {
						prepared == null -> StoryResult.ProjectNotFound
						continuous -> when (
							val paged = storyRendererService.renderStoryAsHtmlPaginated(
								prepared = prepared,
								page = position,
								// Only a publicly-reachable story may be written to disk; a private
								// share's prose is encrypted at rest and must stay that way.
								cacheable = resolved.isPublic,
							)
						) {
							is StoryResult.Success -> StoryResult.Success(PublicStoryRender.Pages(paged.value))
							is StoryResult.ProjectNotFound -> paged
							is StoryResult.Error -> paged
						}

						// The cover is rendered as chapter one, only for its totals.
						else -> when (val chapter = storyRendererService.renderChapter(prepared, position)) {
							is StoryResult.Success -> StoryResult.Success(PublicStoryRender.Chapter(chapter.value))
							is StoryResult.ProjectNotFound -> chapter
							is StoryResult.Error -> chapter
						}
					}

					when (exportResult) {
						is StoryResult.Success -> {
							// The stats are the viewer's UI, so they take the viewer's locale, not the story's.
							val viewerLocale = call.getLocale()

							// The story's declared language, when set, becomes the page's content
							// language: <html lang> via the `locale` model key and the JSON-LD
							// `inLanguage` below. Overridden only now, after withDefaults, so the
							// header/footer extra links stay localized to the viewer's UI locale;
							// the ETag covers it through projectDataHash above.
							val storyLanguage = serverProjectDataRepository.loadProjectLanguage(
								owner = resolved.owner,
								projectDef = projectDef,
							)
							if (storyLanguage != null) {
								model["locale"] = storyLanguage
								model["storyLanguage"] = storyLanguage
							}

							val totalWordCount: Int
							val readingMinutes: Int
							var complete = true
							when (val value = exportResult.value) {
								is PublicStoryRender.Pages -> {
									val data = value.data
									totalWordCount = data.totalWordCount
									readingMinutes = data.estimatedReadingTimeMinutes
									model.putAll(
										mapOf(
											"storyHtml" to StoryImageLinks.resolve(data.pageHtml, ::signedImageUrl),
											"hasContent" to data.hasContent,
											"sceneCount" to data.sceneCount,
											"currentPage" to data.currentPage,
											"totalPages" to data.totalPages,
											// The page nav also carries the way back to a cover; the count needs real pages.
											"hasPagination" to (data.totalPages > 1 || coverImageUrl != null),
											"hasPageCount" to (data.totalPages > 1),
											"hasNextPage" to data.hasNextPage,
											"hasPrevPage" to (data.hasPrevPage || coverImageUrl != null),
											"prevIsCover" to (!data.hasPrevPage && coverImageUrl != null),
											"nextPageUrl" to "$storyUrl?page=${data.nextPage}",
											"prevPageUrl" to if (data.hasPrevPage) {
												"$storyUrl?page=${data.prevPage}"
											} else {
												coverPageUrl
											},
										)
									)
								}

								is PublicStoryRender.Chapter -> {
									val shared = value.data
									totalWordCount = shared.totalWordCount
									readingMinutes = shared.readingTimeMinutes
									model["hasContent"] = shared.sceneCount > 0
									model["sceneCount"] = shared.sceneCount
									if (isChapterPage) {
										call.addReaderModel(
											model = model,
											render = shared.render,
											links = ReaderLinks(
												chapterUrl = { "$storyUrl?chapter=$it" },
												coverUrl = coverPageUrl,
												resolveImages = { html -> StoryImageLinks.resolve(html, ::signedImageUrl) },
											),
											coverImageUrl = coverImageUrl,
											showCover = false,
											titleSuffix = "$projectName · ${resolved.penName} — Hammer",
										)
										// The reader's chapter, coerced into range, is the page's own address.
										shared.render.chapter?.let { chapter ->
											if (chapter.number > 1 || coverImageUrl != null) {
												model["canonicalUrl"] = call.canonicalUrl() + "?chapter=${chapter.number}"
											}
										}
										complete = shared.render.complete
									}
								}
							}
							model["totalWordCount"] = totalWordCount
							model["formattedWordCount"] = formatCount(viewerLocale, totalWordCount)
							model["readingTime"] = readingTime(viewerLocale, readingMinutes)

							metaDescription(
								call.msg("public_story_meta_description", projectName, resolved.penName),
								markdown = false,
							)?.let { model["metaDescription"] = it }
							if (indexable) {
								model["jsonLd"] = storyArticleJsonLd(
									title = projectName,
									url = call.canonicalUrl(storyUrl),
									authorName = resolved.penName,
									authorUrl = call.canonicalUrl("/a/${ProjectName.penNameForUrl(resolved.penName)}"),
									wordCount = totalWordCount.toLong(),
									inLanguage = storyLanguage,
								)
							}
							// A chapter missing a scene that failed to load must not be pinned in the browser.
							if (complete) etag?.let { call.applyRevalidationHeaders(it) }
							call.respond(MustacheContent("publicstory.mustache", model))
						}

						is StoryResult.ProjectNotFound -> {
							call.respond(HttpStatusCode.NotFound)
						}

						is StoryResult.Error -> {
							call.respond(
								HttpStatusCode.InternalServerError,
								call.storyErrorContent(exportResult.message, model),
							)
						}
					}
				}
			}
		}

		// Only an image the server itself linked from a page this reader could open is served: the
		// signature stands in for checking the prose for a reference, which would mean decrypting it.
		get("/image/{imageId}") {
			val imageId = call.parameters["imageId"]?.toIntOrNull()
			val signature = call.request.queryParameters["s"]
			if (imageId == null || signature.isNullOrBlank()) {
				call.respond(HttpStatusCode.NotFound)
				return@get
			}

			val resolved = call.lookUpStory(
				accountsRepository,
				projectsRepository,
				projectAccessRepository,
				password = null,
				unlockedShares = call.unlockedShares(clock.now()),
			)?.result as? PublicProjectResult.Success
			if (resolved == null || !storyImageSigner.verify(resolved.projectUuid, imageId, signature) ||
				matureWarningGate.mustWarn(call, resolved.userId, resolved.projectUuid)
			) {
				call.respond(HttpStatusCode.NotFound)
				return@get
			}

			call.respondStoryImage(
				storyImageService = storyImageService,
				owner = resolved.owner,
				projectDef = ProjectDefinition(name = resolved.projectName, uuid = resolved.projectUuid),
				imageId = imageId,
			)
		}

		// The age warning's "I'm 18 or over": remembered for this story in this browser, then back to the
		// story at the page the reader asked for. The target is built from the story's own path and a
		// whole page number, so this can't redirect anywhere else. A fragment on the address survives:
		// the warning page's script puts it on the form's action, and a Location without one keeps it.
		// Only the warning page itself may post here, so another site can't accept it for a visitor.
		post("/age-ok") {
			if (!call.isSameOriginPost()) {
				call.respond(HttpStatusCode.Forbidden)
				return@post
			}
			val page = requestedPosition(call.receiveParameters())
			val lookup = call.lookUpStory(
				accountsRepository,
				projectsRepository,
				projectAccessRepository,
				password = null,
				unlockedShares = call.unlockedShares(clock.now()),
			)
			if (lookup == null || lookup.result is PublicProjectResult.NotFound) {
				call.respond(HttpStatusCode.NotFound)
				return@post
			}
			if (matureWarningGate.isOn(lookup.gatedOwnerId, lookup.gatedProjectUuid)) {
				matureWarningGate.accept(call, lookup.gatedProjectUuid)
			}
			call.response.header(HttpHeaders.Location, storyLocation(lookup.penNameSegment, lookup.projectSegment, page))
			call.respond(HttpStatusCode.SeeOther)
		}

		// The password form. A right password unlocks the share in this browser and sends the reader
		// to the clean story URL as a full page load (HX-Redirect), at the page they asked for; the
		// password goes in no URL. A wrong one shows the form again with the error.
		hx.post {
			val formParams = call.receiveParameters()
			val password = formParams["password"]?.takeIf { it.isNotBlank() }
			val page = requestedPosition(formParams)

			val lookup = call.lookUpStory(accountsRepository, projectsRepository, projectAccessRepository, password)
			when (val resolved = lookup?.result) {
				null, PublicProjectResult.NotFound -> call.respond(HttpStatusCode.NotFound)

				PublicProjectResult.PasswordRequired -> call.respondPasswordForm(
					lookup.penNameSegment,
					lookup.projectSegment,
					error = password != null,
					page = page,
					plainPage = storyPlainPageRepository.isPlain(lookup.gatedOwnerId, lookup.gatedProjectUuid),
				)

				is PublicProjectResult.Success -> {
					if (password != null) {
						resolved.accessId?.let { accessId ->
							call.rememberUnlockedShare(accessId, password, resolved.accessExpiresAt, clock.now())
						}
					}
					call.response.header(
						HxResponseHeaders.Redirect,
						storyLocation(lookup.penNameSegment, lookup.projectSegment, page),
					)
					call.respond(HttpStatusCode.NoContent)
				}
			}
		}

		// Best-effort "reader" beacon. story-reader.js fires this only after the visitor
		// has actually dwelt on the page for a few seconds, so drive-by clicks (bounces)
		// never reach here. Resolution mirrors the GET exactly — including the author-skip
		// and access checks — so a beacon can only record a read the visitor could load.
		post("/read") {
			// A beacon is fire-and-forget: always answer 204 and never leak resolution
			// outcomes, so a bad beacon looks the same as a good one.
			val resolved = call.lookUpStory(
				accountsRepository,
				projectsRepository,
				projectAccessRepository,
				password = null,
				unlockedShares = call.unlockedShares(clock.now()),
			)?.result
			if (resolved is PublicProjectResult.Success) {
				// Skip the author reading their own story, and a reader who hasn't got past a mature
				// story's warning.
				val viewerId = call.sessions.get<UserSession>()?.userId
				if (viewerId != resolved.userId && !matureWarningGate.mustWarn(call, resolved.userId, resolved.projectUuid)) {
					projectsRepository.findProjectRowId(resolved.userId, resolved.projectUuid)?.let { projectId ->
						storyReaderCollector.record(
							projectId = projectId,
							clientIp = call.request.origin.remoteAddress,
							userAgent = call.request.userAgent(),
							readerAccountId = viewerId,
						)
					}
				}
			}

			call.respond(HttpStatusCode.NoContent)
		}
	}
}

/** Asks for a private story's password form even when this browser has unlocked a share of it. */
private const val UNLOCK_PARAM = "unlock"

/**
 * A story's address for a Location or HX-Redirect header, at [position] if one was asked for. Path
 * parameters arrive decoded, so they are encoded again: a raw non-ASCII letter in a header goes out
 * as a Latin-1 byte ("ë" as 0xEB), and the browser follows /a/Zo%EB/... instead of
 * /a/Zo%C3%AB/..., which is a 404.
 */
private fun storyLocation(penName: String, projectName: String, position: StoryPosition?): String =
	"/a/${penName.encodeURLPathPart()}/${projectName.encodeURLPathPart()}" + (position?.query ?: "")

/** What the public page rendered: size-based pages or one chapter (Little Dragon build). */
private sealed interface PublicStoryRender {
	class Pages(val data: PaginatedStoryExportResult) : PublicStoryRender
	class Chapter(val data: SharedChapterRender) : PublicStoryRender
}

/** Where in a story the reader asked to be: `?chapter=N` or `?page=N`. */
private data class StoryPosition(val key: String, val value: Int) {
	val query: String get() = "?$key=$value"
}

/** The chapter or page [params] ask for, if either is a positive whole number; a chapter first. */
private fun requestedPosition(params: Parameters): StoryPosition? =
	listOf("chapter", "page").firstNotNullOfOrNull { key ->
		params[key]?.toIntOrNull()?.takeIf { it > 0 }?.let { StoryPosition(key, it) }
	}

/** The password form for a private share, keeping the page the reader asked for. */
private suspend fun ApplicationCall.respondPasswordForm(
	penName: String,
	projectName: String,
	error: Boolean,
	page: StoryPosition?,
	plainPage: Boolean = false,
) {
	// Password-protected stories are private shares — never index them.
	applyRobotsTag(indexable = false)

	val model = withDefaults(
		mapOf(
			"page_stylesheet" to "/assets/css/story.css",
			"penName" to penName,
			"projectName" to projectName,
			"error" to error,
		)
	)
	page?.let {
		model["requestedPositionKey"] = it.key
		model["requestedPosition"] = it.value
	}
	if (plainPage) model["plainPage"] = true
	respond(MustacheContent("password-form.mustache", model))
}

/**
 * The mature content warning, answered instead of the story. It carries the story's title and pen
 * name and nothing else of it: no text, cover, image link or description, and only the site's generic
 * link-preview image. Never stored, so it can't stand in for the story, nor the story for it.
 */
private suspend fun ApplicationCall.respondAgeWarning(
	lookup: StoryLookup,
	page: StoryPosition?,
	indexable: Boolean,
	plainPage: Boolean = false,
) {
	applyRobotsTag(indexable = indexable)
	response.header(HttpHeaders.CacheControl, "no-store")

	val penName = lookup.account.pen_name.orEmpty()
	val model = withDefaults(
		mapOf(
			"page_stylesheet" to "/assets/css/story.css",
			"page_script" to "/assets/js/story-age-warning.js",
			"title" to "${lookup.projectName} · $penName — Hammer",
			"ogType" to "article",
			"ogImage" to canonicalUrl("/assets/images/og-story.png"),
			"metaDescription" to msg("age_warning_text"),
			"projectName" to lookup.projectName,
			"authorPenName" to penName,
			"acceptAction" to "/a/${lookup.penNameSegment.encodeURLPathPart()}/${lookup.projectSegment.encodeURLPathPart()}/age-ok",
		)
	)
	page?.let {
		model["requestedPositionKey"] = it.key
		model["requestedPosition"] = it.value
	}
	if (plainPage) model["plainPage"] = true
	respond(MustacheContent("story-age-warning.mustache", model))
}
