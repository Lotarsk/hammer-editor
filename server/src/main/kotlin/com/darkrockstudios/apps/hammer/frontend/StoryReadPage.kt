package com.darkrockstudios.apps.hammer.frontend

import com.darkrockstudios.apps.hammer.base.romanNumeral
import com.darkrockstudios.apps.hammer.frontend.utils.applyRevalidationHeaders
import com.darkrockstudios.apps.hammer.frontend.utils.authenticatedOnly
import com.darkrockstudios.apps.hammer.frontend.utils.findStoryProject
import com.darkrockstudios.apps.hammer.frontend.utils.getLocale
import com.darkrockstudios.apps.hammer.frontend.utils.localizedMsg
import com.darkrockstudios.apps.hammer.frontend.utils.matchesETag
import com.darkrockstudios.apps.hammer.frontend.utils.pageETag
import com.darkrockstudios.apps.hammer.frontend.utils.requireUser
import com.darkrockstudios.apps.hammer.project.ProjectAccessResolver
import com.darkrockstudios.apps.hammer.project.ServerProjectDataRepository
import com.darkrockstudios.apps.hammer.projects.ProjectsRepository
import com.darkrockstudios.apps.hammer.story.ChapterRender
import com.darkrockstudios.apps.hammer.story.StoryImageService
import com.darkrockstudios.apps.hammer.story.StoryRendererService
import com.darkrockstudios.apps.hammer.story.StoryResult
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.mustache.MustacheContent
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.sessions.sessions
import java.util.Locale

/**
 * The chapter-at-a-time reader for the story's owner and co-authors, modelled on the app's reader
 * mode. With no `chapter` asked for, a story with a cover opens on the cover as its first page.
 */
fun Route.storyReadPage(
	storyRendererService: StoryRendererService,
	projectsRepository: ProjectsRepository,
	projectAccessResolver: ProjectAccessResolver,
	serverProjectDataRepository: ServerProjectDataRepository,
	storyImageService: StoryImageService,
) {
	authenticatedOnly {
		get("/story/{projectName}/read") {
			val session = call.sessions.requireUser()
			val project = call.parameters["projectName"]
				?.let { findStoryProject(projectsRepository, projectAccessResolver, session.userId, it) }
			if (project == null) {
				call.respond(HttpStatusCode.NotFound)
				return@get
			}

			val owner = project.owner
			val projectId = project.projectId
			val projectSegment = project.segment
			val projectDef = project.projectDef
			val chapterParam = call.request.queryParameters["chapter"]
			val coverImageUrl = storyCoverImageId(serverProjectDataRepository, storyImageService, owner, projectDef)
				?.let { authorImageUrl(projectSegment, it) }
			val showCover = chapterParam == null && coverImageUrl != null
			val requestedChapter = chapterParam?.toIntOrNull() ?: 1
			val readUrl = "/story/$projectSegment/read"

			val model = call.withDefaults(
				mapOf(
					"page_stylesheet" to "/assets/css/story.css",
					"page_head_scripts" to READER_HEAD_SCRIPTS,
					"page_script" to "/assets/js/story-read.js",
					"projectKey" to project.uuid,
					"dashboardUrl" to "/story/$projectSegment",
					"readUrl" to readUrl,
				)
			)

			// The page follows from the story's version and these inputs, so an unchanged chapter is
			// answered without decrypting the manuscript. The data hash stands in for the language.
			val etag = storyRendererService.prepareExport(owner, projectId)?.let {
				pageETag(
					model,
					it.version,
					showCover,
					requestedChapter,
					coverImageUrl,
					serverProjectDataRepository.loadDataHash(owner, projectDef),
				)
			}
			if (etag != null && call.matchesETag(etag)) {
				call.applyRevalidationHeaders(etag)
				call.respond(HttpStatusCode.NotModified)
				return@get
			}

			val (status, content) = when (
				val result = storyRendererService.renderChapter(owner, projectId, requestedChapter)
			) {
				is StoryResult.Success -> {
					val render = result.value
					call.addReaderModel(
						model = model,
						render = render,
						links = ReaderLinks(
							chapterUrl = { "$readUrl?chapter=$it" },
							coverUrl = readUrl,
							resolveImages = { html -> resolveAuthorImages(html, projectSegment) },
						),
						coverImageUrl = coverImageUrl,
						showCover = showCover,
						titleSuffix = "${render.projectName} · Hammer",
					)
					serverProjectDataRepository.loadProjectLanguage(
						owner = owner,
						projectDef = projectDef,
					)?.let { model["storyLanguage"] = it }
					// A scene that failed to load would otherwise be pinned in the browser until an edit.
					if (render.complete) etag?.let { call.applyRevalidationHeaders(it) }
					HttpStatusCode.OK to MustacheContent("story-read.mustache", model)
				}

				is StoryResult.ProjectNotFound -> HttpStatusCode.NotFound to null

				is StoryResult.Error -> HttpStatusCode.InternalServerError to call.storyErrorContent(result.message)
			}

			if (content == null) {
				call.respond(status)
			} else {
				call.respond(status, content)
			}
		}
	}
}

/**
 * Loaded in the head by both story readers, so the inline initReaderPrefs() call that follows
 * their controls can apply the stored prefs before the prose paints.
 */
internal val READER_HEAD_SCRIPTS = listOf("/assets/js/story-read-logic.js", "/assets/js/reader-prefs.js")

/**
 * Where a chapter reader's links go, and how its prose reaches its images: the author's reader
 * uses its own read URL and the owner-only image route; the public page its clean story URL (a
 * private share is carried by its cookie, never the link) and signed image links.
 */
internal class ReaderLinks(
	/** The page of chapter n (1-based). */
	val chapterUrl: (Int) -> String,
	/** The cover page; only linked when the story has a cover. */
	val coverUrl: String,
	val resolveImages: suspend (String) -> String,
)

/**
 * Fills [model] with the chapter, or the cover, that [render] holds, for the chapter reader's
 * markup (partials/reader-chapter, reader-chapter-tools and reader-toc). Shared by the author's
 * reader and the published story page. [titleSuffix] follows the chapter's name in the page title.
 */
internal suspend fun ApplicationCall.addReaderModel(
	model: MutableMap<String, Any>,
	render: ChapterRender,
	links: ReaderLinks,
	coverImageUrl: String?,
	showCover: Boolean,
	titleSuffix: String,
) {
	val chapter = render.chapter
	model.putAll(
		mapOf(
			"projectName" to render.projectName,
			"complete" to render.complete,
			"hasChapter" to (chapter != null),
			"coverUrl" to links.coverUrl,
		)
	)
	if (chapter == null) {
		model["title"] = titleSuffix
		return
	}

	// Resolved once: a long table of contents would otherwise look the locale up per chapter.
	val locale = getLocale()
	val untitled = localizedMsg(locale, "story_read_untitled")
	fun named(name: String) = name.ifBlank { untitled }

	val total = render.chapters.size
	val coverLabel = localizedMsg(locale, "story_read_cover")
	if (showCover && coverImageUrl != null) {
		model.putAll(
			mapOf(
				"title" to titleSuffix,
				"isCover" to true,
				"coverImageUrl" to coverImageUrl,
				"position" to coverLabel,
				"toc" to tableOfContents(render, links, current = null, currentScenes = emptyList(), ::named, locale),
				"hasCoverEntry" to true,
				"coverIsCurrent" to true,
				"coverLabel" to coverLabel,
				"hasPrev" to false,
				"hasNext" to true,
				"nextUrl" to links.chapterUrl(1),
			)
		)
		return
	}

	val roman = romanNumeral(chapter.number)
	val scenes = render.scenes.mapIndexed { index, scene ->
		mapOf<String, Any>(
			"id" to scene.id,
			"name" to named(scene.name),
			"marker" to "§ $roman.${index + 1}",
			"html" to links.resolveImages(scene.html),
			"hasProse" to scene.html.isNotEmpty(),
		)
	}
	val currentScenes = scenes.map { mapOf("id" to it.getValue("id"), "name" to it.getValue("name")) }
	val toc = tableOfContents(render, links, chapter.number, currentScenes, ::named, locale)
	val prevIsCover = chapter.number == 1 && coverImageUrl != null

	model.putAll(
		mapOf(
			"title" to "${named(chapter.title)} · $titleSuffix",
			"chapterNumber" to chapter.number,
			"chapterRoman" to roman,
			"chapterTitle" to named(chapter.title),
			"chapterSceneCount" to localizedMsg(locale, "story_read_scene_count", chapter.sceneCount),
			"position" to localizedMsg(locale, "story_read_chapter_position", chapter.number, total),
			"scenes" to scenes,
			"hasScenes" to scenes.isNotEmpty(),
			"toc" to toc,
			"hasCoverEntry" to (coverImageUrl != null),
			"coverLabel" to coverLabel,
			"hasPrev" to (chapter.number > 1 || prevIsCover),
			"prevUrl" to if (prevIsCover) links.coverUrl else links.chapterUrl(chapter.number - 1),
			"prevLabel" to if (prevIsCover) coverLabel else localizedMsg(locale, "story_read_prev"),
			"hasNext" to (chapter.number < total),
			"nextUrl" to links.chapterUrl(chapter.number + 1),
		)
	)
}

private fun tableOfContents(
	render: ChapterRender,
	links: ReaderLinks,
	current: Int?,
	currentScenes: List<Map<String, Any>>,
	named: (String) -> String,
	locale: Locale,
): List<Map<String, Any>> = render.chapters.map { entry ->
	val isCurrent = entry.number == current
	mapOf(
		"number" to entry.number,
		"roman" to romanNumeral(entry.number),
		"title" to named(entry.title),
		"sceneCount" to localizedMsg(locale, "story_read_scene_count", entry.sceneCount),
		"url" to links.chapterUrl(entry.number),
		"isCurrent" to isCurrent,
		"scenes" to if (isCurrent) currentScenes else emptyList(),
	)
}
