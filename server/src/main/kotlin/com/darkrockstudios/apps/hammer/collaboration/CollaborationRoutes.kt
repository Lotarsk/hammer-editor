package com.darkrockstudios.apps.hammer.collaboration

import com.darkrockstudios.apps.hammer.account.AccountsRepository
import com.darkrockstudios.apps.hammer.base.ProjectId
import com.darkrockstudios.apps.hammer.base.http.ApiCopyReport
import com.darkrockstudios.apps.hammer.base.http.ApiLeaveRequest
import com.darkrockstudios.apps.hammer.base.http.ApiLeaveResponse
import com.darkrockstudios.apps.hammer.base.http.CollaborationErrorCode
import com.darkrockstudios.apps.hammer.base.http.HttpResponseError
import com.darkrockstudios.apps.hammer.base.http.ApiErrorCode
import com.darkrockstudios.apps.hammer.base.http.normalizeCollaborationReason
import com.darkrockstudios.apps.hammer.plugins.ServerUserIdPrincipal
import com.darkrockstudios.apps.hammer.plugins.USER_AUTH
import com.darkrockstudios.apps.hammer.utilities.ServerResult
import com.darkrockstudios.apps.hammer.utilities.parseUuidOrNull
import com.darkrockstudios.apps.hammer.plugins.R
import com.darkrockstudios.apps.hammer.plugins.t
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import org.koin.ktor.ext.get

/**
 * Little Dragon build: the apps' side of collaboration, beside upstream's `/projects/{userId}` routes.
 * None needs an account sync session: an invitation is answered, and a leave sent, from inside or
 * outside one.
 *
 * - `POST invitation/{inviteId}/accept`: joins; answers the project as the account sync lists it.
 *   An invitation that is gone (answered, revoked, or not this account's) is 410 `invite_not_found`.
 * - `POST invitation/{inviteId}/decline`
 * - `POST shared/{projectId}/leave` with [ApiLeaveRequest]: answers [ApiLeaveResponse].
 * - `POST shared/{projectId}/copy` with [ApiCopyReport]: this device applied the copy policy.
 * - `GET collaboration/{projectId}/events`: the record, all of it for the owner.
 */
fun Route.collaborationRoutes() {
	val service: CollaborationService = get()
	val accountsRepository: AccountsRepository = get()

	suspend fun ApplicationCall.installId(): String? = request.headers[HttpHeaders.Authorization]
		?.substringAfter("Bearer ", "")
		?.takeIf { it.isNotBlank() }
		?.let { accountsRepository.getInstallId(it) }

	suspend fun ApplicationCall.refuse(status: HttpStatusCode, code: String, messageKey: String) = respond(
		status,
		HttpResponseError(error = code, displayMessage = t(R(messageKey)), errorCode = code),
	)

	suspend fun ApplicationCall.projectIdParam(): ProjectId? {
		val id = parameters["projectId"]?.let(::parseUuidOrNull)?.let { ProjectId.fromUUID(it) }
		if (id == null) refuse(HttpStatusCode.BadRequest, "Missing Parameter", "api_collab_error_project_id")
		return id
	}

	authenticate(USER_AUTH) {
		route("/projects/{userId}") {
			post("/invitation/{inviteId}/accept") {
				val principal = call.principal<ServerUserIdPrincipal>()!!
				val inviteId = call.parameters["inviteId"]?.toLongOrNull()
				if (inviteId == null) {
					call.refuse(HttpStatusCode.Gone, CollaborationErrorCode.INVITE_NOT_FOUND, "api_collab_error_invite_gone")
					return@post
				}
				when (val result = service.accept(principal.id, inviteId)) {
					is ServerResult.Success -> call.respond(result.data)
					is ServerResult.Failure -> when (result.exception) {
						is CollaborationFailure.PenNameRequired -> call.refuse(
							HttpStatusCode.Conflict, CollaborationErrorCode.PEN_NAME_REQUIRED, "api_collab_error_pen_name",
						)

						else -> call.refuse(
							HttpStatusCode.Gone, CollaborationErrorCode.INVITE_NOT_FOUND, "api_collab_error_invite_gone",
						)
					}
				}
			}

			post("/invitation/{inviteId}/decline") {
				val principal = call.principal<ServerUserIdPrincipal>()!!
				val inviteId = call.parameters["inviteId"]?.toLongOrNull()
				if (inviteId == null || !service.decline(principal.id, inviteId)) {
					call.refuse(HttpStatusCode.Gone, CollaborationErrorCode.INVITE_NOT_FOUND, "api_collab_error_invite_gone")
				} else {
					call.respond(HttpStatusCode.OK, "Declined")
				}
			}

			post("/shared/{projectId}/leave") {
				val principal = call.principal<ServerUserIdPrincipal>()!!
				val projectId = call.projectIdParam() ?: return@post
				val request = try {
					call.receive<ApiLeaveRequest>()
				} catch (_: BadRequestException) {
					null
				}
				val reason = normalizeCollaborationReason(request?.reason)
				if (reason == null) {
					call.refuse(HttpStatusCode.BadRequest, CollaborationErrorCode.REASON_REQUIRED, "api_collab_error_reason")
					return@post
				}
				when (val result = service.leave(principal.id, projectId, reason)) {
					is ServerResult.Success -> call.respond(ApiLeaveResponse(result.data))
					is ServerResult.Failure -> call.refuse(
						HttpStatusCode.Forbidden, ApiErrorCode.NOT_MEMBER, "api_project_error_notmember",
					)
				}
			}

			post("/shared/{projectId}/copy") {
				val principal = call.principal<ServerUserIdPrincipal>()!!
				val projectId = call.projectIdParam() ?: return@post
				val report = try {
					call.receive<ApiCopyReport>()
				} catch (_: BadRequestException) {
					call.refuse(HttpStatusCode.BadRequest, "Bad Request", "api_collab_error_report")
					return@post
				}
				when (service.reportCopy(principal.id, projectId, call.installId(), report.kept)) {
					is ServerResult.Success -> call.respond(HttpStatusCode.OK, "Recorded")
					is ServerResult.Failure -> call.refuse(
						HttpStatusCode.Conflict, CollaborationErrorCode.ACCESS_NOT_ENDED, "api_collab_error_not_ended",
					)
				}
			}

			get("/collaboration/{projectId}/events") {
				val principal = call.principal<ServerUserIdPrincipal>()!!
				val projectId = call.projectIdParam() ?: return@get
				when (val result = service.eventsFor(principal.id, projectId)) {
					is ServerResult.Success -> call.respond(result.data)
					is ServerResult.Failure -> call.refuse(
						HttpStatusCode.Forbidden, ApiErrorCode.NOT_OWNER, "api_projects_error_not_owner",
					)
				}
			}
		}
	}
}
