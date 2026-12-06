package com.darkrockstudios.apps.hammer.frontend

import com.darkrockstudios.apps.hammer.account.AccountsRepository
import com.darkrockstudios.apps.hammer.base.ProjectId
import com.darkrockstudios.apps.hammer.base.http.ApiCopyPolicy
import com.darkrockstudios.apps.hammer.base.http.MAX_COLLABORATION_REASON_LENGTH
import com.darkrockstudios.apps.hammer.base.http.ServerEdit
import com.darkrockstudios.apps.hammer.base.http.normalizeCollaborationReason
import com.darkrockstudios.apps.hammer.project.ProjectMemberSummary
import com.darkrockstudios.apps.hammer.collaboration.EntityEditRepository
import com.darkrockstudios.apps.hammer.project.OwnerId
import com.darkrockstudios.apps.hammer.project.UncheckedOwner
import org.koin.ktor.ext.get
import com.darkrockstudios.apps.hammer.frontend.utils.StoryProject
import com.darkrockstudios.apps.hammer.frontend.utils.Toast
import com.darkrockstudios.apps.hammer.frontend.utils.authenticatedOnly
import com.darkrockstudios.apps.hammer.frontend.utils.findStoryProject
import com.darkrockstudios.apps.hammer.frontend.utils.formatSyncDate
import com.darkrockstudios.apps.hammer.frontend.utils.getLocale
import com.darkrockstudios.apps.hammer.frontend.utils.localizedMsg
import com.darkrockstudios.apps.hammer.frontend.utils.msg
import com.darkrockstudios.apps.hammer.frontend.utils.renderTemplate
import com.darkrockstudios.apps.hammer.frontend.utils.requireUser
import com.darkrockstudios.apps.hammer.frontend.utils.respondHtmlWithToast
import com.darkrockstudios.apps.hammer.frontend.utils.respondInlineError
import com.darkrockstudios.apps.hammer.frontend.utils.respondTemplateWithToast
import com.darkrockstudios.apps.hammer.frontend.utils.respondToast
import com.darkrockstudios.apps.hammer.plugins.LOGIN_RATE_LIMIT
import com.darkrockstudios.apps.hammer.project.InviteRefusal
import com.darkrockstudios.apps.hammer.project.InviteRefusedException
import com.darkrockstudios.apps.hammer.project.NotOwnerException
import com.darkrockstudios.apps.hammer.project.ProjectAccessResolver
import com.darkrockstudios.apps.hammer.project.ProjectMemberRepository
import com.darkrockstudios.apps.hammer.project.ProjectNotFound
import com.darkrockstudios.apps.hammer.projects.ProjectsRepository
import com.darkrockstudios.apps.hammer.utilities.ServerResult
import io.ktor.htmx.HxResponseHeaders
import io.ktor.htmx.HxSwap
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.htmx.hx
import io.ktor.server.mustache.MustacheContent
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.sessions.sessions

private const val PANEL = "partials/coauthor-panel.mustache"
private const val REMOVE_DIALOG = "partials/coauthor-remove-dialog.mustache"
private const val LEAVE_DIALOG = "partials/coauthor-leave-dialog.mustache"
private const val INVITE_FORM = "partials/coauthor-invite-form.mustache"
private const val CLOSE_INVITE_DIALOG = """<div id="coauthor-dialog-container" hx-swap-oob="innerHTML"></div>"""

/** Who co-authors a story: the owner manages it, and a co-author can leave. */
fun Route.coAuthorRoutes(
	projectsRepository: ProjectsRepository,
	projectAccessResolver: ProjectAccessResolver,
	projectMemberRepository: ProjectMemberRepository,
	accountsRepository: AccountsRepository,
) {
	/**
	 * The story at the route's segment when the caller is its owner ([asOwner]) or a co-author (not
	 * [asOwner]). Answers 404 for a project the caller cannot see and 403 for the other role.
	 */
	suspend fun RoutingContext.storyProject(asOwner: Boolean): StoryProject? {
		val session = call.sessions.requireUser()
		val project = call.parameters["projectName"]
			?.let { findStoryProject(projectsRepository, projectAccessResolver, session.userId, it) }
		when {
			project == null -> call.respond(HttpStatusCode.NotFound)
			project.isOwner != asOwner -> call.respond(HttpStatusCode.Forbidden)
			else -> return project
		}
		return null
	}

	suspend fun RoutingContext.panelModel(project: StoryProject): Map<String, Any> {
		val userId = call.sessions.requireUser().userId
		val hasPenName = !accountsRepository.getAccount(userId).pen_name.isNullOrBlank()
		return call.withDefaults(
			call.coAuthorPanelModel(projectMemberRepository, userId, project.projectId, project.segment, hasPenName)
		)
	}

	suspend fun RoutingContext.memberOf(project: StoryProject, memberId: Long): ProjectMemberSummary? {
		val userId = call.sessions.requireUser().userId
		return (projectMemberRepository.listMembers(userId, project.projectId) as? ServerResult.Success)
			?.data?.find { it.userId == memberId }
	}

	suspend fun RoutingContext.removeDialogModel(
		project: StoryProject,
		member: ProjectMemberSummary,
		reasonDraft: String = "",
		reasonError: String? = null,
	): Map<String, Any> {
		val locale = call.getLocale()
		val name = member.penName ?: localizedMsg(locale, "coauthor_member_no_pen_name")
		return call.withDefaults(
			mapOf(
				"projectNameForUrl" to project.segment,
				"memberId" to member.userId,
				"removeTitle" to localizedMsg(locale, "coauthor_remove_dialog_title", name),
				"policyLine" to localizedMsg(locale, policyKey(member.copyPolicy)),
				"reasonDraft" to reasonDraft,
				"hasReasonError" to (reasonError != null),
				"reasonError" to reasonError.orEmpty(),
				"maxReason" to MAX_COLLABORATION_REASON_LENGTH,
			)
		)
	}

	suspend fun RoutingContext.leaveDialogModel(
		project: StoryProject,
		reasonDraft: String = "",
		reasonError: String? = null,
	): Map<String, Any> {
		val locale = call.getLocale()
		val ownerName = project.ownerName ?: localizedMsg(locale, "dashboard_shared_by_unknown")
		val policy = projectMemberRepository.memberCopyPolicy(call.sessions.requireUser().userId, project.projectId)
		return call.withDefaults(
			mapOf(
				"projectNameForUrl" to project.segment,
				"leaveTitle" to localizedMsg(locale, "story_leave_dialog_title", project.name),
				"leaveOwnerCopy" to localizedMsg(locale, "story_leave_dialog_owner_copy", ownerName),
				"leavePolicy" to localizedMsg(locale, leavePolicyKey(policy)),
				"reasonDraft" to reasonDraft,
				"hasReasonError" to (reasonError != null),
				"reasonError" to reasonError.orEmpty(),
				"maxReason" to MAX_COLLABORATION_REASON_LENGTH,
			)
		)
	}

	authenticatedOnly {
		route("/story/{projectName}") {
			hx.get("/leave-dialog") {
				val project = storyProject(asOwner = false) ?: return@get
				call.respond(MustacheContent(LEAVE_DIALOG, leaveDialogModel(project)))
			}

			hx.post("/leave") {
				val project = storyProject(asOwner = false) ?: return@post
				// Little Dragon build: a reason is required, and kept in the collaboration record.
				val reasonText = call.receiveParameters()["reason"].orEmpty()
				val reason = normalizeCollaborationReason(reasonText)
				if (reason == null) {
					val model = leaveDialogModel(project, reasonText, call.msg("coauthor_reason_required", MAX_COLLABORATION_REASON_LENGTH))
					call.response.header(HxResponseHeaders.Retarget, "#coauthor-dialog-container")
					call.response.header(HxResponseHeaders.Reswap, HxSwap.innerHtml)
					respondInlineError(renderTemplate(LEAVE_DIALOG, model))
					return@post
				}
				projectMemberRepository.leaveProject(call.sessions.requireUser().userId, project.projectId, reason)
				call.response.header(HxResponseHeaders.Redirect, "/dashboard")
				call.respond(HttpStatusCode.NoContent)
			}
		}

		route("/story/{projectName}/coauthors") {
			hx.get("/invite-dialog") {
				val project = storyProject(asOwner = true) ?: return@get
				val model = call.withDefaults(mapOf("projectNameForUrl" to project.segment))
				call.respond(MustacheContent("partials/coauthor-invite-dialog.mustache", model))
			}

			// The design caps invites with the login limiter rather than one of their own.
			rateLimit(RateLimitName(LOGIN_RATE_LIMIT)) {
				hx.post("/invites") {
					val project = storyProject(asOwner = true) ?: return@post
					val userId = call.sessions.requireUser().userId
					// Little Dragon build: the field takes a pen name as well as an email address, and the owner
					// sets the copy policy the invitation offers.
					val params = call.receiveParameters()
					val email = params["email"]?.trim().orEmpty()
					val byPenName = email.isNotEmpty() && '@' !in email
					val policy = ApiCopyPolicy.fromWire(params["copyPolicy"]) ?: ApiCopyPolicy.DELETE

					val result = if (byPenName) {
						projectMemberRepository.invitePenName(userId, project.projectId, email, policy)
					} else {
						projectMemberRepository.createInvite(userId, project.projectId, email, policy)
					}
					if (result is ServerResult.Success) {
						respondHtmlWithToast(
							content = renderTemplate(PANEL, panelModel(project)) + CLOSE_INVITE_DIALOG,
							message = call.msg("coauthor_toast_invited", if (byPenName) email else email.lowercase()),
						)
						return@post
					}

					when (val cause = (result as? ServerResult.Failure)?.exception) {
						is InviteRefusedException -> respondInviteRefused(project, email, cause.reason, policy)
						is NotOwnerException -> respondToast(call.msg("api_projects_error_not_owner"), Toast.Error, HttpStatusCode.Forbidden)
						is ProjectNotFound -> respondToast(call.msg("coauthor_error_gone"), Toast.Error, HttpStatusCode.NotFound)
						else -> respondToast(call.msg("api_error_unknown"), Toast.Error, HttpStatusCode.InternalServerError)
					}
				}
			}

			hx.delete("/invites/{inviteId}") {
				val project = storyProject(asOwner = true) ?: return@delete
				val inviteId = call.parameters["inviteId"]?.toLongOrNull()
				if (inviteId == null) {
					call.respond(HttpStatusCode.BadRequest)
					return@delete
				}
				projectMemberRepository.revokeInvite(call.sessions.requireUser().userId, project.projectId, inviteId)
				respondTemplateWithToast(PANEL, panelModel(project), call.msg("coauthor_toast_revoked"), Toast.Info)
			}

			// Little Dragon build: removal goes through a dialog that warns, shows the copy policy and takes a reason.
			hx.get("/members/{memberId}/remove-dialog") {
				val project = storyProject(asOwner = true) ?: return@get
				val member = call.parameters["memberId"]?.toLongOrNull()?.let { memberOf(project, it) }
				if (member == null) {
					call.respond(HttpStatusCode.NotFound)
					return@get
				}
				call.respond(MustacheContent(REMOVE_DIALOG, removeDialogModel(project, member)))
			}

			hx.delete("/members/{memberId}") {
				val project = storyProject(asOwner = true) ?: return@delete
				val memberId = call.parameters["memberId"]?.toLongOrNull()
				if (memberId == null) {
					call.respond(HttpStatusCode.BadRequest)
					return@delete
				}
				// htmx sends a DELETE's fields in the query string; a form body is read too.
				val params = call.request.queryParameters.takeIf { it.names().isNotEmpty() }
					?: runCatching { call.receiveParameters() }.getOrNull()
				val choice = params?.get("reasonChoice")?.trim().orEmpty()
				val text = params?.get("reason")?.trim().orEmpty()
				val reason = normalizeCollaborationReason(listOf(choice, text).filter { it.isNotEmpty() }.joinToString(": "))
				if (reason == null) {
					val member = memberOf(project, memberId)
					if (member == null) {
						respondTemplateWithToast(PANEL, panelModel(project), call.msg("coauthor_toast_removed"), Toast.Info)
						return@delete
					}
					val model = removeDialogModel(
						project, member, text, call.msg("coauthor_reason_required", MAX_COLLABORATION_REASON_LENGTH),
					)
					call.response.header(HxResponseHeaders.Retarget, "#coauthor-dialog-container")
					call.response.header(HxResponseHeaders.Reswap, HxSwap.innerHtml)
					respondInlineError(renderTemplate(REMOVE_DIALOG, model))
					return@delete
				}
				projectMemberRepository.removeMember(call.sessions.requireUser().userId, project.projectId, memberId, reason)
				respondHtmlWithToast(
					content = renderTemplate(PANEL, panelModel(project)) + CLOSE_INVITE_DIALOG,
					message = call.msg("coauthor_toast_removed"),
					toast = Toast.Info,
				)
			}

			// Little Dragon build: the owner changes what happens to a co-author's copy; recorded with the reason.
			hx.post("/members/{memberId}/policy") {
				val project = storyProject(asOwner = true) ?: return@post
				val memberId = call.parameters["memberId"]?.toLongOrNull()
				val params = call.receiveParameters()
				val policy = ApiCopyPolicy.fromWire(params["copyPolicy"])
				if (memberId == null || policy == null) {
					call.respond(HttpStatusCode.BadRequest)
					return@post
				}
				val reason = normalizeCollaborationReason(params["reason"])
				projectMemberRepository.setCopyPolicy(call.sessions.requireUser().userId, project.projectId, memberId, policy, reason)
				respondTemplateWithToast(PANEL, panelModel(project), call.msg("coauthor_toast_policy_changed"), Toast.Info)
			}
		}
	}
}

/** Re-renders the invite form with the refusal under the address, leaving the dialog open. */
private suspend fun RoutingContext.respondInviteRefused(
	project: StoryProject,
	email: String,
	refusal: InviteRefusal,
	policy: ApiCopyPolicy = ApiCopyPolicy.DELETE,
) {
	val message = when (refusal) {
		InviteRefusal.INVALID_EMAIL -> call.msg("coauthor_error_invalid_email")
		InviteRefusal.OWNER_PEN_NAME_REQUIRED -> call.msg("coauthor_error_pen_name")
		InviteRefusal.OWN_ADDRESS -> call.msg("coauthor_error_own_address")
		InviteRefusal.ALREADY_MEMBER -> call.msg("coauthor_error_already_member")
		InviteRefusal.LIMIT_REACHED -> call.msg("coauthor_error_limit", ProjectMemberRepository.MAX_CO_AUTHORS)
		InviteRefusal.UNKNOWN_PEN_NAME -> call.msg("coauthor_error_unknown_pen_name")
	}
	val model = call.withDefaults(
		mapOf(
			"projectNameForUrl" to project.segment,
			"inviteEmail" to email,
			"inviteError" to message,
			"policyKeep" to (policy == ApiCopyPolicy.KEEP),
		)
	)
	call.response.header(HxResponseHeaders.Retarget, "#coauthor-invite-form")
	call.response.header(HxResponseHeaders.Reswap, HxSwap.outerHtml)
	respondInlineError(renderTemplate(INVITE_FORM, model))
}

/** The owner's Co-authors panel on the story page: members first, then pending invites. */
internal suspend fun ApplicationCall.coAuthorPanelModel(
	projectMemberRepository: ProjectMemberRepository,
	ownerId: Long,
	projectId: ProjectId,
	projectNameForUrl: String,
	hasPenName: Boolean,
): Map<String, Any> {
	val members = (projectMemberRepository.listMembers(ownerId, projectId) as? ServerResult.Success)
		?.data.orEmpty()
	val invites = (projectMemberRepository.listInvites(ownerId, projectId) as? ServerResult.Success)
		?.data.orEmpty()
	val people = members.size + invites.size
	val max = ProjectMemberRepository.MAX_CO_AUTHORS
	val locale = getLocale()
	val lastEdit = if (members.isEmpty()) null else {
		@OptIn(UncheckedOwner::class)
		application.get<EntityEditRepository>().lastEdit(OwnerId.unchecked(ownerId), projectId)
	}

	return mapOf(
		"projectNameForUrl" to projectNameForUrl,
		"coauthorMembers" to members.map {
			mapOf(
				"userId" to it.userId,
				"penName" to (it.penName ?: localizedMsg(locale, "coauthor_member_no_pen_name")),
				"meta" to localizedMsg(locale, "coauthor_member_joined", formatSyncDate(it.joinedAt)),
				// Little Dragon build: the member's copy policy, and the control to change it.
				"policyText" to localizedMsg(locale, policyKey(it.copyPolicy)),
				"policyDelete" to (it.copyPolicy == ApiCopyPolicy.DELETE),
				"policyKeep" to (it.copyPolicy == ApiCopyPolicy.KEEP),
			)
		},
		"coauthorInvites" to invites.map {
			mapOf(
				"id" to it.id,
				// Invited by pen name (Little Dragon build): shown by it, never by the address.
				"email" to (it.penName ?: it.email),
				"meta" to localizedMsg(locale, "coauthor_invite_sent", formatSyncDate(it.createdAt)),
			)
		},
		"hasCoauthorPeople" to (people > 0),
		"coauthorCount" to localizedMsg(locale, "coauthor_panel_count", people, max),
		"coauthorNeedsPenName" to !hasPenName,
		"coauthorCanInvite" to (hasPenName && people < max),
		"coauthorAtCap" to (hasPenName && people >= max),
		"coauthorCapNote" to localizedMsg(locale, "coauthor_panel_at_cap", max),
	) + lastEditModel(lastEdit)
}

/** "Last edited by <name> on <date>" (Little Dragon build), for a story worked on by more than one author. */
internal suspend fun ApplicationCall.lastEditModel(edit: ServerEdit?): Map<String, Any> = mapOf(
	"hasLastEdit" to (edit != null),
	"lastEdit" to (edit?.let { msg("coauthor_last_edit", it.editorName, formatSyncDate(it.editedAt)) } ?: ""),
)

/** Little Dragon build: the message key describing a co-author's copy policy, as the owner reads it. */
internal fun policyKey(policy: ApiCopyPolicy): String = when (policy) {
	ApiCopyPolicy.DELETE -> "coauthor_policy_delete_text"
	ApiCopyPolicy.KEEP -> "coauthor_policy_keep_text"
}

/** Little Dragon build: the policy as the co-author reads it, leaving. */
private fun leavePolicyKey(policy: ApiCopyPolicy): String = when (policy) {
	ApiCopyPolicy.DELETE -> "story_leave_dialog_policy_delete"
	ApiCopyPolicy.KEEP -> "story_leave_dialog_policy_keep"
}
