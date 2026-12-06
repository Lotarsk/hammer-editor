package com.darkrockstudios.apps.hammer.common.data.sync.accountsync

import com.darkrockstudios.apps.hammer.*
import com.darkrockstudios.apps.hammer.base.GroupId
import com.darkrockstudios.apps.hammer.base.ProjectId
import com.darkrockstudios.apps.hammer.base.http.ApiAccessEnd
import com.darkrockstudios.apps.hammer.base.http.ApiCopyPolicy
import com.darkrockstudios.apps.hammer.base.http.ApiEndedAccess
import com.darkrockstudios.apps.hammer.base.http.ApiErrorCode
import com.darkrockstudios.apps.hammer.base.http.ApiInvitation
import com.darkrockstudios.apps.hammer.base.http.CollaborationErrorCode
import com.darkrockstudios.apps.hammer.base.http.ApiGroupDefinition
import com.darkrockstudios.apps.hammer.base.http.ApiProjectDefinition
import com.darkrockstudios.apps.hammer.base.http.BeginProjectsSyncResponse
import com.darkrockstudios.apps.hammer.base.http.ProjectHashItem
import com.darkrockstudios.apps.hammer.base.http.projectdata.ProjectData
import com.darkrockstudios.apps.hammer.base.http.synchronizer.ProjectContentHasher
import com.darkrockstudios.apps.hammer.base.http.synchronizer.ProjectDataHasher
import com.darkrockstudios.apps.hammer.common.data.ProjectDef
import com.darkrockstudios.apps.hammer.common.data.globalsettings.GlobalSettingsStore
import com.darkrockstudios.apps.hammer.common.data.isSuccess
import com.darkrockstudios.apps.hammer.common.data.migrator.DataMigrator
import com.darkrockstudios.apps.hammer.common.data.projectdata.loadStoredProjectData
import com.darkrockstudios.apps.hammer.common.data.projectsrepository.ProjectInUseException
import com.darkrockstudios.apps.hammer.common.data.projectsrepository.ProjectOwner
import com.darkrockstudios.apps.hammer.common.data.projectsrepository.ProjectTree
import com.darkrockstudios.apps.hammer.common.data.projectsrepository.ProjectsRepository
import com.darkrockstudios.apps.hammer.common.data.sync.accountsync.groups.GroupSyncPhase
import com.darkrockstudios.apps.hammer.common.data.sync.ideassync.ClientIdeasSynchronizer
import com.darkrockstudios.apps.hammer.common.data.sync.ideassync.IdeaConflictResolver
import com.darkrockstudios.apps.hammer.common.data.sync.projectsync.*
import com.darkrockstudios.apps.hammer.common.fileio.okio.toOkioPath
import com.darkrockstudios.apps.hammer.common.server.HttpFailureException
import com.darkrockstudios.apps.hammer.common.server.ServerProjectsApi
import com.darkrockstudios.apps.hammer.common.util.NetworkConnectivity
import com.darkrockstudios.apps.hammer.common.util.StrRes
import io.github.aakira.napier.Napier
import io.ktor.http.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import net.peanuuutz.tomlkt.Toml
import okio.FileSystem
import okio.IOException
import kotlin.coroutines.cancellation.CancellationException

class ClientAccountSynchronizer(
	private val fileSystem: FileSystem,
	private val globalSettingsStore: GlobalSettingsStore,
	private val projectsRepository: ProjectsRepository,
	private val serverProjectsApi: ServerProjectsApi,
	private val accountSyncDatasource: AccountSyncDatasource,
	private val groupSyncPhase: GroupSyncPhase,
	private val projectAttributeSyncPhase: ProjectAttributeSyncPhase,
	private val projectCreateResolver: ProjectCreateResolver,
	private val sessionLock: AccountSessionLock,
	private val ideasSynchronizer: ClientIdeasSynchronizer,
	private val dataMigrator: DataMigrator,
	private val networkConnectivity: NetworkConnectivity,
	private val json: Json,
	private val toml: Toml,
	private val strRes: StrRes,
	/** Little Dragon build: removes a shared copy whose access ended under a "delete" policy. */
	private val sharedCopyRemover: SharedCopyRemover? = null,
) {
	var initialSync = false

	private val placer = LocalProjectPlacer(projectsRepository, strRes)
	private val parker = SharedProjectParker(projectsRepository, accountSyncDatasource)

	fun isServerSynchronized(): Boolean {
		return (globalSettingsStore.serverSettings?.userId ?: -1) > -1
	}

	suspend fun shouldAutoSync(): Boolean =
		globalSettingsStore.globalSettings.automaticSyncing &&
			networkConnectivity.hasActiveConnection()

	// Must-not-crash sync boundary; any failure logged and reported as false.
	suspend fun syncProjects(
		onLog: OnSyncLog,
		onUnauthorized: suspend () -> Unit,
		onIdeaConflict: IdeaConflictResolver = { null },
		// The ideas phase's success is reported separately rather than folded into the return
		// value: a transient idea failure must not gate the (much more important) project sync,
		// but the caller still needs it so a failed idea sync doesn't show a success toast.
		onIdeasSyncResult: (Boolean) -> Unit = {},
		// Little Dragon build: asks whether to join each book another author invited this account to.
		onInvitation: InvitationResolver = { null },
	): Boolean = sessionLock.withSession {
		syncProjectsInSession(onLog, onUnauthorized, onIdeaConflict, onIdeasSyncResult, onInvitation)
	}

	@Suppress("TooGenericExceptionCaught")
	private suspend fun syncProjectsInSession(
		onLog: OnSyncLog,
		onUnauthorized: suspend () -> Unit,
		onIdeaConflict: IdeaConflictResolver,
		onIdeasSyncResult: (Boolean) -> Unit,
		onInvitation: InvitationResolver,
	): Boolean {
		onLog(syncAccLogI(strRes.get(Res.string.sync_log_account_begin)))

		var syncId: String? = null
		val ledger = BaselineLedger()
		var legacyRenamesSeeded = false
		return try {
			val result = serverProjectsApi.beginProjectsSync()
			if (result.isSuccess) {
				onLog(syncAccLogI(strRes.get(Res.string.sync_log_account_server_data_loaded)))

				val began = result.getOrThrow()
				syncId = began.syncId
				// Little Dragon build: invitations are answered first, so an accepted book joins this sync.
				val serverSyncData = answerInvitations(began, onInvitation, onLog)

				val clientSyncData = accountSyncDatasource.load()
				val serverKnownIds = serverSyncData.knownProjectIds()
				// Little Dragon build: a shared copy whose access ended is deleted or kept, as its policy says.
				applyEndedAccess(serverSyncData, clientSyncData, ledger, onLog)
				val localProjects = projectsRepository.getProjectTree().projects
				val excluded = localProjects
					.filterNot(projectsRepository::isSyncEnabled)
					.mapTo(mutableSetOf()) { it.id }

				refreshOwners(localProjects, serverSyncData.projects, onLog)
				parkOrResumeSharedProjects(localProjects, serverSyncData, clientSyncData, excluded, ledger, onLog)

				yield()

				// Deletions go first: a project name is unique per account on the server, so a
				// rename into a name still held by a project queued for deletion is rejected.
				syncDeletedProjects(clientSyncData, serverSyncData, serverKnownIds, excluded, ledger, onLog, onUnauthorized)

				yield()

				// Groups before projects, so a project can be placed in a group created this session.
				val pendingGroupDeletes = groupSyncPhase.reconcile(
					syncId = serverSyncData.syncId,
					serverGroups = serverSyncData.groups,
					baselines = clientSyncData.groupBaselines,
					ledger = ledger,
					onLog = onLog,
					onUnauthorized = onUnauthorized,
				)

				yield()

				val liveServerProjects = serverSyncData.projects
					.filterNot { it.uuid in clientSyncData.projectsToDelete }
				val legacySeeds = seedFromLegacyRenames(
					clientSyncData.projectsToRename,
					liveServerProjects,
					clientSyncData.projectBaselines,
				)
				ledger.seedProjects(legacySeeds)
				legacyRenamesSeeded = true
				val unsettledProjects = projectAttributeSyncPhase.reconcile(
					syncId = serverSyncData.syncId,
					serverProjects = liveServerProjects,
					serverGroups = serverSyncData.groups,
					baselines = clientSyncData.projectBaselines + legacySeeds,
					excluded = clientSyncData.projectsToDelete + excluded,
					ledger = ledger,
					onLog = onLog,
					onUnauthorized = onUnauthorized,
				)

				yield()

				syncCreatedProjects(
					serverSyncData,
					liveServerProjects,
					serverKnownIds,
					excluded,
					ledger,
					onLog,
					onUnauthorized,
				)

				yield()

				// After the project phases, so the groups are already empty on both sides. A server group
				// still holding a project that did not move out is deleted by a later session.
				val stillHolding = liveServerProjects.filter { it.uuid in unsettledProjects }.mapNotNullTo(mutableSetOf()) { it.groupId }
				val groupDeletes = pendingGroupDeletes.copy(onServer = pendingGroupDeletes.onServer.filter { it.uuid !in stillHolding })
				groupSyncPhase.applyDeletions(serverSyncData.syncId, groupDeletes, ledger, onLog, onUnauthorized)

				yield()

				// Ideas phase rides the same session. Its outcome is reported to the caller but
				// does not gate project sync — the manuscript is more important than the ideas.
				val ideasSuccess = try {
					ideasSynchronizer.syncIdeas(
						syncId = syncId,
						onLog = onLog,
						resolveConflict = onIdeaConflict,
						serverIdeasStateHash = serverSyncData.ideasStateHash,
					)
				} catch (e: HttpFailureException) {
					if (e.isSyncSessionInvalid()) onIdeasSyncResult(false)
					throw e
				}
				onIdeasSyncResult(ideasSuccess)

				yield()

				// The legacy rename queue is cleared only in the write that stores its seeds. Ids
				// turned on during this run stay resumed until the next one, and so do projects not
				// yet upgraded, which a server delete re-mints only once they are.
				val settledResumes = clientSyncData.resumedProjects.filter { id ->
					projectsRepository.findProject(id)?.let(projectsRepository::isUpgraded) ?: true
				}.toSet()
				accountSyncDatasource.update {
					ledger.applyTo(it).copy(
						projectsToRename = emptySet(),
						resumedProjects = it.resumedProjects - settledResumes,
					)
				}

				serverProjectsApi.endProjectsSync(syncId)
				onLog(syncAccLogI(strRes.get(Res.string.sync_log_account_complete)))
				true
			} else {
				onLog(
					syncAccLogE(
						strRes.get(
							Res.string.sync_log_account_failed,
							result.exceptionOrNull() ?: "---"
						)
					)
				)

				if (result.exceptionOrNull().isAuthenticationFailure()) {
					onUnauthorized()
				}

				false
			}
		} catch (e: CancellationException) {
			Napier.i("Projects sync canceled: ${e.message}")

			// End the session even while cancelling, or it leaks server-side and blocks the
			// next begin until it expires.
			syncId?.let {
				storeSettledBaselines(ledger, legacyRenamesSeeded)
				withContext(NonCancellable) { serverProjectsApi.endProjectsSync(it) }
			}
			throw e
		} catch (e: Exception) {
			Napier.e("Projects sync failed", e)

			// Ahead of the callbacks: a cancelled caller's log callback throws.
			syncId?.let {
				storeSettledBaselines(ledger, legacyRenamesSeeded)
				withContext(NonCancellable) { serverProjectsApi.endProjectsSync(it) }
			}

			if (e.isSyncSessionInvalid()) onLog(syncAccLogE(strRes.get(Res.string.sync_log_session_invalid)))

			if (e.isAuthenticationFailure()) {
				onUnauthorized()
			}

			false
		}
	}

	/**
	 * Stores what a session that did not complete settled, since its changes are already applied on
	 * both sides. Never throws. The resumed projects stay: the delete phase may not have run.
	 */
	@Suppress("TooGenericExceptionCaught")
	private suspend fun storeSettledBaselines(ledger: BaselineLedger, legacyRenamesSeeded: Boolean) {
		try {
			withContext(NonCancellable) {
				accountSyncDatasource.update { data ->
					ledger.applyTo(data).let { if (legacyRenamesSeeded) it.copy(projectsToRename = emptySet()) else it }
				}
			}
		} catch (e: Exception) {
			Napier.e("Failed to store the baselines of an incomplete sync", e)
		}
	}

	/**
	 * Pre-sync change probe. Reads each project's cached project-wide hash from its journal and asks
	 * the server, in a single request, which of them still match. Returns the [ProjectId]s the caller
	 * can skip syncing this session.
	 *
	 * A project is only probed when it is provably clean: it has a cached hash at the current algorithm
	 * version and no pending local work — neither pending entity work (`dirty`/`newIds`) nor an
	 * unsynced project-data edit. (`deletedIds` is deliberately excluded: it is a persistent tombstone
	 * set, not pending work — matching [SyncJournal.needsSync] — and deletions are already caught by
	 * the project-wide hash itself.) A cached hash coexisting with pending work is an invariant
	 * violation (a mutation that failed to clear the cache) — we log it and fall back to a full sync.
	 *
	 * The whole probe is best-effort: any failure (an unreadable journal, an I/O error, a probe call
	 * that fails) degrades to an empty set so everything syncs the normal way. It must never turn a
	 * recoverable per-project issue into a failure of the surrounding account sync.
	 */
	@Suppress("TooGenericExceptionCaught")
	suspend fun probeUnchangedProjects(projects: List<ProjectDef>): Set<ProjectId> {
		return try {
			val items = mutableListOf<ProjectHashItem>()
			for (projectDef in projects) {
				val syncData = loadProjectSyncData(projectDef) ?: continue
				if (syncData.hashAlgoVersion != ProjectContentHasher.ALGO_VERSION) continue
				val cachedHash = syncData.cachedProjectHash ?: continue
				// A lite sync can cache a hash without running the restore check; it must still run.
				if (syncData.verifyAllEntities) continue

				val entityWorkPending = syncData.dirty.isNotEmpty() || syncData.newIds.isNotEmpty()
				val projectDataDirty = isProjectDataDirty(projectDef)
				if (entityWorkPending || projectDataDirty) {
					val kind = if (projectDataDirty) "project-data" else "journal"
					Napier.e(
						"Cache/journal inconsistency for project '${projectDef.name}': cached hash " +
							"present despite pending $kind work. A write path likely bypassed the " +
							"invalidation hook. Forcing full sync."
					)
					continue
				}

				items += ProjectHashItem(projectDef.id, cachedHash)
			}

			if (items.isEmpty()) return emptySet()

			val result = serverProjectsApi.probeProjectChanges(items)
			if (result.isSuccess) {
				result.getOrThrow().unchangedProjects
			} else {
				Napier.w("Sync probe failed; syncing all projects", result.exceptionOrNull())
				emptySet()
			}
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			Napier.w("Sync probe failed; syncing all projects", e)
			emptySet()
		}
	}

	/**
	 * True when the project's local project-data blob differs from the hash the server last confirmed.
	 * Project-data edits don't touch the entity journal, so this is their backstop: it catches a stale
	 * cached hash even if [ProjectDataRepository.updateData]'s invalidation was missed. A never-synced
	 * project (null `lastSyncedHash`) baselines against the default-data hash, which is what the server
	 * holds for it too.
	 */
	private suspend fun isProjectDataDirty(projectDef: ProjectDef): Boolean {
		val stored = loadStoredProjectData(projectDef, fileSystem, toml)
		val currentHash = ProjectDataHasher.hash(stored.data)
		val baseline = stored.lastSyncedHash ?: ProjectDataHasher.hash(ProjectData())
		return currentHash != baseline
	}

	// Reads a project's sync journal off the IO dispatcher without opening a project scope. Any read
	// or parse failure just makes the project ineligible for the probe (it full-syncs) — never throws.
	@Suppress("TooGenericExceptionCaught", "SwallowedException")
	private suspend fun loadProjectSyncData(projectDef: ProjectDef): ProjectSynchronizationData? =
		withContext(Dispatchers.IO) {
			try {
				readProjectSyncData(projectDef, fileSystem, json)
			} catch (e: Exception) {
				Napier.d("Unreadable sync journal for '${projectDef.name}', will full-sync: ${e.message}")
				null
			}
		}

	/**
	 * Records the owner, and the owner's current pen name, of every listed project held here, and
	 * clears a stale owner from one the server lists as this account's own.
	 */
	private suspend fun refreshOwners(
		localProjects: List<ProjectDef>,
		serverProjects: Collection<ApiProjectDefinition>,
		onLog: OnSyncLog,
	) {
		val localById = localProjects.associateBy { it.id }
		serverProjects.forEach { serverProject ->
			val local = localById[serverProject.uuid] ?: return@forEach
			val owner = serverProject.owner()
			if (owner == null && projectsRepository.getOwner(local) == null) return@forEach
			if (!projectsRepository.setOwner(local, owner)) {
				Napier.w("Could not record the owner of '${local.name}'")
			}
			refreshCopyPolicy(local, serverProject, onLog)
		}
	}

	/**
	 * Little Dragon build: records a shared copy's policy, and says so when the owner changed it since the
	 * last sync: the co-author is told at their next sync.
	 */
	private suspend fun refreshCopyPolicy(local: ProjectDef, serverProject: ApiProjectDefinition, onLog: OnSyncLog) {
		val policy = serverProject.copyPolicy ?: return
		val known = projectsRepository.getCopyPolicy(local)
		if (known == policy) return
		projectsRepository.setCopyPolicy(local, policy)
		if (known != null) {
			val owner = serverProject.ownerName ?: strRes.get(Res.string.sync_shared_owner_unnamed)
			onLog(
				syncAccLogW(
					strRes.get(Res.string.sync_log_account_shared_terms_changed, owner, local.name, termsText(policy))
				)
			)
		}
	}

	private suspend fun termsText(policy: ApiCopyPolicy): String = when (policy) {
		ApiCopyPolicy.DELETE -> strRes.get(Res.string.sync_terms_delete)
		ApiCopyPolicy.KEEP -> strRes.get(Res.string.sync_terms_keep)
	}

	/**
	 * Little Dragon build: answers each invitation the server offered. An accepted book joins this
	 * session's listing, so it is created and synced now; one left unanswered is offered again.
	 */
	private suspend fun answerInvitations(
		serverSyncData: BeginProjectsSyncResponse,
		onInvitation: InvitationResolver,
		onLog: OnSyncLog,
	): BeginProjectsSyncResponse {
		if (serverSyncData.invitations.isEmpty()) return serverSyncData
		val joined = mutableListOf<ApiProjectDefinition>()
		serverSyncData.invitations.forEach { invitation ->
			when (onInvitation(invitation)) {
				InvitationAnswer.Accept -> {
					val accepted = serverProjectsApi.acceptInvitation(invitation.inviteId)
					val project = accepted.getOrNull()
					if (project != null) {
						joined += project
						onLog(
							syncAccLogI(
								strRes.get(
									Res.string.sync_log_account_invitation_accepted,
									invitation.projectName,
									invitation.ownerName,
								)
							)
						)
					} else if (accepted.exceptionOrNull()?.apiErrorCode() == CollaborationErrorCode.PEN_NAME_REQUIRED) {
						onLog(syncAccLogW(strRes.get(Res.string.sync_log_account_invitation_pen_name, invitation.projectName)))
					} else {
						onLog(syncAccLogW(strRes.get(Res.string.sync_log_account_invitation_failed, invitation.projectName)))
					}
				}

				InvitationAnswer.Decline -> {
					if (serverProjectsApi.declineInvitation(invitation.inviteId).isSuccess) {
						onLog(syncAccLogI(strRes.get(Res.string.sync_log_account_invitation_declined, invitation.projectName)))
					} else {
						onLog(syncAccLogW(strRes.get(Res.string.sync_log_account_invitation_failed, invitation.projectName)))
					}
				}

				null -> Unit
			}
		}
		val joinedIds = joined.mapTo(mutableSetOf()) { it.uuid }
		return serverSyncData.copy(
			projects = serverSyncData.projects.filterNot { it.uuid in joinedIds }.toSet() + joined,
			deletedProjects = serverSyncData.deletedProjects - joinedIds,
			endedAccess = serverSyncData.endedAccess.filterNot { it.projectId in joinedIds },
		)
	}

	/**
	 * Little Dragon build: a shared copy on this device whose access ended (left, removed, or the book
	 * deleted) gets its copy policy: "delete" removes the folder, its caches and Hammer's backups of
	 * it; "keep" parks it as #1054 does. Either way the server is told, for its record. A copy open
	 * elsewhere waits for the next sync; an ended book this device never held is left alone.
	 */
	private suspend fun applyEndedAccess(
		serverSyncData: BeginProjectsSyncResponse,
		clientSyncData: ProjectsSynchronizationData,
		ledger: BaselineLedger,
		onLog: OnSyncLog,
	) {
		if (serverSyncData.endedAccess.isEmpty()) return
		val listed = serverSyncData.projects.mapTo(mutableSetOf()) { it.uuid }
		val local = projectsRepository.getProjectTree().projects.associateBy { it.id }
		serverSyncData.endedAccess
			.filter { it.projectId !in listed && it.projectId !in clientSyncData.projectsToLeave }
			.forEach { ended ->
				val projectDef = local[ended.projectId] ?: return@forEach
				if (projectsRepository.getOwner(projectDef) == null) return@forEach
				applyCopyPolicy(projectDef, ended.copyPolicy, ledger, onLog) {
					endedMessage(ended, projectDef.name, it)
				}
			}
	}

	/** Applies [policy] to [projectDef] and reports it; false when it has to wait for the next sync. */
	private suspend fun applyCopyPolicy(
		projectDef: ProjectDef,
		policy: ApiCopyPolicy,
		ledger: BaselineLedger,
		onLog: OnSyncLog,
		message: suspend (kept: Boolean) -> String,
	): Boolean {
		if (projectsRepository.isProjectInUse(projectDef)) {
			placer.logInUse(projectDef, onLog)
			return false
		}
		ledger.retireProject(projectDef.id)
		val kept = when (policy) {
			ApiCopyPolicy.KEEP -> {
				parker.park(projectDef)
				true
			}

			ApiCopyPolicy.DELETE -> {
				val remover = sharedCopyRemover
				val removed = remover?.removeCopy(projectDef) ?: projectsRepository.deleteProject(projectDef)
				if (!removed) {
					onLog(syncAccLogE(strRes.get(Res.string.sync_log_account_shared_copy_delete_failed, projectDef.name)))
					return false
				}
				accountSyncDatasource.update { it.copy(projectBaselines = it.projectBaselines - projectDef.id) }
				false
			}
		}
		onLog(syncAccLogW(message(kept)))
		val reported = serverProjectsApi.reportSharedCopy(projectDef.id, kept)
		if (reported.isFailure) Napier.w("Could not report the shared copy of '${projectDef.name}'", reported.exceptionOrNull())
		return true
	}

	private suspend fun endedMessage(ended: ApiEndedAccess, localName: String, kept: Boolean): String {
		val outcome = strRes.get(
			if (kept) Res.string.sync_shared_copy_kept else Res.string.sync_shared_copy_deleted
		)
		val reason = ended.reason
		val text = when (ended.ended) {
			ApiAccessEnd.REMOVED -> if (reason != null) {
				strRes.get(Res.string.sync_log_account_shared_removed, localName, ended.ownerName, reason)
			} else {
				strRes.get(Res.string.sync_log_account_shared_removed_no_reason, localName, ended.ownerName)
			}

			ApiAccessEnd.LEFT -> if (reason != null) {
				strRes.get(Res.string.sync_log_account_shared_left, localName, reason)
			} else {
				strRes.get(Res.string.sync_log_account_shared_left_no_reason, localName)
			}

			ApiAccessEnd.PROJECT_DELETED ->
				strRes.get(Res.string.sync_log_account_shared_project_deleted, localName, ended.ownerName)
		}
		return "$text $outcome"
	}

	/**
	 * Little Dragon build: leaves each shared project queued in [ProjectsSynchronizationData.projectsToLeave]
	 * whose sync just completed ([synced]), so nothing written here is lost; then applies the copy
	 * policy the server answers. One that did not sync waits for the next sync. Returns the ids left.
	 */
	suspend fun completeLeaves(synced: Set<ProjectId>, onLog: OnSyncLog): Set<ProjectId> {
		val queued = accountSyncDatasource.load().projectsToLeave
		if (queued.isEmpty()) return emptySet()
		val left = mutableSetOf<ProjectId>()
		queued.forEach { (projectId, reason) ->
			val projectDef = projectsRepository.findProject(projectId)
			if (projectDef != null && projectId !in synced) {
				onLog(syncAccLogW(strRes.get(Res.string.sync_log_account_leave_waiting, projectDef.name)))
				return@forEach
			}
			val result = serverProjectsApi.leaveSharedProject(projectId, reason)
			val response = result.getOrNull()
			when {
				response != null -> {
					left += projectId
					accountSyncDatasource.update { it.copy(projectsToLeave = it.projectsToLeave - projectId) }
					if (projectDef != null) {
						val ledger = BaselineLedger()
						applyCopyPolicy(projectDef, response.copyPolicy, ledger, onLog) { kept ->
							strRes.get(Res.string.sync_log_account_leave_done, projectDef.name) + " " +
								strRes.get(if (kept) Res.string.sync_shared_copy_kept else Res.string.sync_shared_copy_deleted)
						}
						accountSyncDatasource.update { ledger.applyTo(it) }
					}
				}

				// No longer a member (removed meanwhile, or left elsewhere): the ended access says what to do.
				result.exceptionOrNull()?.apiErrorCode() == ApiErrorCode.NOT_MEMBER -> {
					accountSyncDatasource.update { it.copy(projectsToLeave = it.projectsToLeave - projectId) }
				}

				else -> {
					Napier.w("Could not leave $projectId", result.exceptionOrNull())
					onLog(syncAccLogE(strRes.get(Res.string.sync_log_account_leave_failed, projectDef?.name ?: projectId.id)))
				}
			}
		}
		return left
	}

	/** Little Dragon build: queues leaving [project] with [reason]; the next account sync syncs it, then leaves. */
	suspend fun queueLeave(project: ProjectDef, reason: String) {
		accountSyncDatasource.update { it.copy(projectsToLeave = it.projectsToLeave + (project.id to reason)) }
	}

	/** Little Dragon build: whether a leave of [project] is queued. */
	suspend fun isLeaving(project: ProjectDef): Boolean = project.id in accountSyncDatasource.load().projectsToLeave

	/**
	 * Parks every shared project the server no longer lists, whatever the reason: the owner removed
	 * this account or deleted the project, this account left from another device, or the owner's
	 * account went inactive. A parked project (shared, sync off) the server lists again is shared
	 * again and resumes. A project with a leave still queued is left for the delete phase.
	 */
	private suspend fun parkOrResumeSharedProjects(
		localProjects: List<ProjectDef>,
		serverSyncData: BeginProjectsSyncResponse,
		clientSyncData: ProjectsSynchronizationData,
		excluded: MutableSet<ProjectId>,
		ledger: BaselineLedger,
		onLog: OnSyncLog,
	) {
		val listed = serverSyncData.projects.mapTo(mutableSetOf()) { it.uuid }
		localProjects
			.filter { it.id !in clientSyncData.projectsToDelete && projectsRepository.getOwner(it) != null }
			.forEach { projectDef ->
				if (projectDef.id !in listed) {
					excluded += projectDef.id
					ledger.retireProject(projectDef.id)
					if (parker.park(projectDef)) {
						onLog(syncAccLogW(strRes.get(Res.string.sync_log_account_project_parked, projectDef.name)))
					}
				} else if (!projectsRepository.isSyncEnabled(projectDef)) {
					resumeShared(projectDef, excluded, onLog)
				}
			}
	}

	private suspend fun resumeShared(projectDef: ProjectDef, excluded: MutableSet<ProjectId>, onLog: OnSyncLog) {
		val resumed = try {
			projectsRepository.resumeSync(projectDef)
		} catch (_: ProjectInUseException) {
			placer.logInUse(projectDef, onLog)
			return
		}
		if (resumed) {
			excluded -= projectDef.id
			onLog(syncAccLogI(strRes.get(Res.string.sync_log_account_project_resumed, projectDef.name)))
		}
	}

	private suspend fun syncDeletedProjects(
		clientSyncData: ProjectsSynchronizationData,
		serverSyncData: BeginProjectsSyncResponse,
		serverKnownIds: Set<ProjectId>,
		excluded: MutableSet<ProjectId>,
		ledger: BaselineLedger,
		onLog: OnSyncLog,
		onUnauthorized: suspend () -> Unit = {},
	) {
		deleteServerProjects(clientSyncData, serverSyncData, serverKnownIds, ledger, onLog, onUnauthorized)
		deleteLocalProjects(clientSyncData, serverSyncData, excluded, ledger, onLog)
	}

	/**
	 * Delete local projects which the server has deleted. An excluded project keeps its folder and
	 * its id is recorded deleted, so turning sync on re-mints it, see [ProjectSyncToggle.turnOn].
	 * A resumed project is re-minted here instead, and the create phase uploads it as new.
	 */
	private suspend fun deleteLocalProjects(
		clientSyncData: ProjectsSynchronizationData,
		serverSyncData: BeginProjectsSyncResponse,
		excluded: MutableSet<ProjectId>,
		ledger: BaselineLedger,
		onLog: OnSyncLog
	) {
		serverSyncData.deletedProjects.forEach(ledger::retireProject)
		// A recorded tombstone still counts for a project turned on while the sync recording it ran.
		val newlyDeletedProjects = serverSyncData.deletedProjects
			.filter { id ->
				id !in clientSyncData.deletedProjects || (id in clientSyncData.resumedProjects && id !in excluded)
			}
			.map { it to projectsRepository.findProject(it) }
			// The server never removes a co-author's copy, and a shared project keeps its id.
			.filterNot { (_, projectDef) -> projectDef != null && projectsRepository.getOwner(projectDef) != null }

		val (keptProjects, removedProjects) = newlyDeletedProjects.partition { (id, _) -> id in excluded }
		val (resumedProjects, deletedProjects) = removedProjects.partition { (id, projectDef) ->
			projectDef != null && id in clientSyncData.resumedProjects && projectsRepository.isUpgraded(projectDef)
		}
		keepExcluded(keptProjects, onLog)

		resumedProjects.mapNotNull { (_, projectDef) -> projectDef }.forEach { projectDef ->
			try {
				projectsRepository.setProjectId(projectDef, ProjectId.randomUUID())
				onLog(syncAccLogW(strRes.get(Res.string.sync_log_account_project_delete_reminted, projectDef.name)))
			} catch (_: ProjectInUseException) {
				projectsRepository.setSyncEnabled(projectDef, false)
				excluded += projectDef.id
				keepExcluded(listOf(projectDef.id to projectDef), onLog)
			}
		}

		deletedProjects.forEach { (_, projectDef) ->
			// Its content may not be upgraded yet; the folder stays rather than lose it, and no
			// server project may claim it by name this sync.
			if (projectDef != null && !projectsRepository.isUpgraded(projectDef)) {
				excluded += projectDef.id
				Napier.w("Kept '${projectDef.name}', deleted on the server: it is not yet upgraded")
			} else if (projectDef != null) {
				onLog(
					syncAccLogI(
						strRes.get(
							Res.string.sync_log_account_project_delete_client,
							projectDef.name
						)
					)
				)

				projectsRepository.deleteProject(projectDef)
			}
		}
	}

	private suspend fun keepExcluded(kept: List<Pair<ProjectId, ProjectDef?>>, onLog: OnSyncLog) {
		if (kept.isEmpty()) return
		accountSyncDatasource.update { it.copy(deletedProjects = it.deletedProjects + kept.map { (id, _) -> id }) }
		kept.forEach { (_, projectDef) ->
			projectDef?.let {
				onLog(syncAccLogW(strRes.get(Res.string.sync_log_account_project_delete_kept_excluded, it.name)))
			}
		}
	}

	/**
	 * Delete projects on the server which this client deleted locally. An id the server never knew
	 * belongs to a project deleted before it ever synced: there is nothing to delete, and a
	 * tombstone for it would only refuse a later create of the same id. A leave this account is no
	 * longer a member for has nothing left to do either.
	 */
	private suspend fun deleteServerProjects(
		clientSyncData: ProjectsSynchronizationData,
		serverSyncData: BeginProjectsSyncResponse,
		serverKnownIds: Set<ProjectId>,
		ledger: BaselineLedger,
		onLog: OnSyncLog,
		onUnauthorized: suspend () -> Unit = {},
	) {
		clientSyncData.projectsToDelete.forEach { projectId ->
			ledger.retireProject(projectId)
			if (projectId !in serverKnownIds) {
				accountSyncDatasource.update { syncData ->
					syncData.copy(projectsToDelete = syncData.projectsToDelete - projectId)
				}
				return@forEach
			}

			val result = serverProjectsApi.deleteProject(projectId, serverSyncData.syncId)
			if (result.isSuccess) {
				onLog(
					syncAccLogI(
						strRes.get(
							Res.string.sync_log_account_project_delete_server_success,
							projectId.id
						)
					)
				)
				accountSyncDatasource.update { syncData ->
					syncData.copy(
						projectsToDelete = syncData.projectsToDelete - projectId,
						deletedProjects = syncData.deletedProjects + projectId,
					)
				}
			} else if (result.exceptionOrNull()?.apiErrorCode() == ApiErrorCode.NOT_MEMBER) {
				Napier.i("Not a member of $projectId, dropping its queued delete")
				accountSyncDatasource.update { syncData ->
					syncData.copy(projectsToDelete = syncData.projectsToDelete - projectId)
				}
			} else {
				val exception = result.exceptionOrNull()
				exception.throwIfSyncSessionInvalid()
				Napier.e("Failed to delete project: $projectId", exception)

				onLog(
					syncAccLogE(
						strRes.get(
							Res.string.sync_log_account_project_delete_server_failure,
							projectId
						)
					)
				)

				if (exception.isAuthenticationFailure()) {
					onUnauthorized()
				}
			}
		}
	}

	private suspend fun syncCreatedProjects(
		serverSyncData: BeginProjectsSyncResponse,
		liveServerProjects: List<ApiProjectDefinition>,
		serverKnownIds: Set<ProjectId>,
		excluded: Set<ProjectId>,
		ledger: BaselineLedger,
		onLog: OnSyncLog,
		onUnauthorized: suspend () -> Unit = {},
	) {
		val tree = projectsRepository.getProjectTree()
		val newServerProjects = liveServerProjects.filter { serverProject ->
			tree.projects.none { it.id == serverProject.uuid }
		}

		// Claim server projects by name before uploading anything. The other order uploads a
		// same-named local project as a second server project and only then overwrites its id
		// with the name match, stranding an orphan duplicate on the server.
		val liveServerIds = liveServerProjects.mapTo(mutableSetOf()) { it.uuid }
		val claimedNames = createLocalProjectsFromServer(
			newServerProjects,
			liveServerIds,
			excluded,
			tree,
			serverSyncData.groups.associateBy { it.uuid },
			ledger,
			onLog,
		)

		createProjectsOnServer(
			tree,
			claimedNames,
			serverSyncData,
			serverKnownIds,
			excluded,
			ledger,
			onLog,
			onUnauthorized,
		)
	}

	/**
	 * Create local projects from server. Returns the local names now backed by a server project,
	 * whether adopted or freshly created, so [createProjectsOnServer] does not re-upload them.
	 *
	 * A name match only claims a local project that is not already bound to one of
	 * [liveServerIds]: re-pointing it would abandon the server project holding its content, and
	 * two server names can sanitize to a single local name. Tombstoned ids are absent from
	 * [liveServerIds], so a project whose server copy was deleted elsewhere can still be claimed.
	 * An [excluded] project is never claimed.
	 *
	 * Each project goes in its server group, or the nearest ancestor of it this device has. Its
	 * baseline is recorded only when it lands in the server's group itself.
	 */
	private suspend fun createLocalProjectsFromServer(
		newServerProjects: List<ApiProjectDefinition>,
		liveServerIds: Set<ProjectId>,
		excluded: Set<ProjectId>,
		tree: ProjectTree,
		serverGroups: Map<GroupId, ApiGroupDefinition>,
		ledger: BaselineLedger,
		onLog: OnSyncLog
	): Set<String> {
		val claimedNames = mutableSetOf<String>()
		// First holder wins, as a scan of the directory would find it.
		val localByName = tree.projects.asReversed().associateByTo(mutableMapOf()) { it.name }
		newServerProjects.forEach { serverProject ->
			val localName = ProjectsRepository.toLocalSafeName(serverProject.name)
			val target = tree.nearestLocalGroup(serverProject.groupId, serverGroups)
			val placed = target?.id == serverProject.groupId
			val baseline = ProjectBaseline(serverProject.name, serverProject.groupId)
			val existingProject = localByName[localName]
			// A shared project is never adopted by name and never adopts an unmarked folder: either
			// would merge an unrelated local story into it. Little Dragon build: it arrives under the first
			// free name of "Name (shared)", "Name (shared 2)" and so on instead.
			if (serverProject.ownerId != null && (existingProject != null || isTopLevelNameTaken(localName))) {
				val freeName = sharedNameCandidates(localName).drop(1)
					.firstOrNull { it !in localByName && !isTopLevelNameTaken(it) }
				if (freeName == null) {
					onLog(
						syncAccLogW(
							strRes.get(Res.string.sync_log_account_project_create_shared_name_taken, serverProject.name)
						)
					)
					return@forEach
				}
				val createResult = projectsRepository.createProject(
					freeName,
					seedDefaultLanguage = false,
					projectId = serverProject.uuid,
					group = target,
					owner = serverProject.owner(),
				)
				if (isSuccess(createResult)) {
					val projectDef = createResult.data
					serverProject.copyPolicy?.let { projectsRepository.setCopyPolicy(projectDef, it) }
					claimedNames += projectDef.name
					localByName[projectDef.name] = projectDef
					if (placed) ledger.recordProject(serverProject.uuid, baseline)
					onLog(
						syncAccLogI(
							strRes.get(Res.string.sync_log_account_shared_project_renamed_on_arrival, serverProject.name, freeName)
						)
					)
				} else {
					onLog(
						syncAccLogE(
							strRes.get(Res.string.sync_log_account_project_create_local_failure, serverProject.name)
						)
					)
				}
				return@forEach
			}
			if (existingProject != null) {
				if (existingProject.id in excluded) {
					onLog(
						syncAccLogW(
							strRes.get(
								Res.string.sync_log_account_project_create_client_name_excluded,
								serverProject.name
							)
						)
					)
					return@forEach
				}
				if (existingProject.id in liveServerIds) {
					onLog(
						syncAccLogW(
							strRes.get(
								Res.string.sync_log_account_project_create_client_name_taken,
								serverProject.name
							)
						)
					)
					return@forEach
				}

				// Claimed even when skipped, so createProjectsOnServer does not upload a duplicate.
				claimedNames += existingProject.name
				val adopted = try {
					projectsRepository.setProjectId(existingProject, serverProject.uuid)
				} catch (_: ProjectInUseException) {
					placer.logInUse(existingProject, onLog)
					return@forEach
				}
				localByName[adopted.name] = adopted
				onLog(
					syncAccLogI(
						strRes.get(
							Res.string.sync_log_account_project_create_client,
							localName
						)
					)
				)
				val currentGroup = tree.placement[existingProject.id]
				if (placer.place(adopted, currentGroup, target, serverProject.groupId, onLog)) {
					ledger.recordProject(serverProject.uuid, baseline)
				}
			} else {
				when (val folder = adoptUnmarkedFolder(localName, serverProject.uuid, onLog)) {
					UnmarkedFolder.Failed -> claimedNames += localName
					is UnmarkedFolder.Adopted -> {
						claimedNames += localName
						localByName[localName] = folder.projectDef
						if (placer.place(folder.projectDef, null, target, serverProject.groupId, onLog)) {
							ledger.recordProject(serverProject.uuid, baseline)
						}
					}

					UnmarkedFolder.None -> {
						val createResult = projectsRepository.createProject(
							localName,
							seedDefaultLanguage = false,
							projectId = serverProject.uuid,
							group = target,
							owner = serverProject.owner(),
							limitEncodedBytes = false,
						)
						if (isSuccess(createResult)) {
							val projectDef = createResult.data
							serverProject.copyPolicy?.let { projectsRepository.setCopyPolicy(projectDef, it) }
							claimedNames += projectDef.name
							localByName[projectDef.name] = projectDef
							if (placed) ledger.recordProject(serverProject.uuid, baseline)
							onLog(
								syncAccLogI(
									strRes.get(
										Res.string.sync_log_account_project_create_client,
										localName
									)
								)
							)
						} else {
							onLog(
								syncAccLogE(
									strRes.get(
										Res.string.sync_log_account_project_create_local_failure,
										serverProject.name,
									)
								)
							)
						}
					}
				}
			}
		}
		return claimedNames
	}

	/** Anything at all in the projects directory under [localName]: a folder, marked or not, or a file. */
	private fun isTopLevelNameTaken(localName: String): Boolean =
		fileSystem.metadataOrNull(projectsRepository.getProjectDirectory(localName).toOkioPath()) != null

	/**
	 * Adopts the directory named [localName] under [serverId] if it has no project.toml, treating
	 * it like a restored backup. An I/O failure is logged and reported as [UnmarkedFolder.Failed]:
	 * creating the project there would fail on the same directory, and one project must not abort
	 * the rest of the account sync.
	 *
	 * A failed migration is logged rather than failing the sync: startup retries it, but does not
	 * reset sync state again, so a pre-4 folder migrated only then keeps its stale `lastSyncedHash`
	 * (its entities are still conflict-checked).
	 */
	@Suppress("TooGenericExceptionCaught")
	private suspend fun adoptUnmarkedFolder(localName: String, serverId: ProjectId, onLog: OnSyncLog): UnmarkedFolder {
		val adopted = try {
			projectsRepository.adoptUnmarkedDirectory(localName, serverId, serverKnowsProject = true)
		} catch (e: IOException) {
			Napier.e("Failed to adopt the folder of '$localName'", e)
			onLog(syncAccLogE(strRes.get(Res.string.sync_log_account_project_create_local_failure, localName)))
			return UnmarkedFolder.Failed
		} ?: return UnmarkedFolder.None

		try {
			dataMigrator.migrateProject(adopted)
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			Napier.e("Adopted '${adopted.name}' but failed to migrate it", e)
		}
		// Migration3_4 can move a pre-4 settings file, stale sync baseline included, into place.
		// The journal was already flagged when the folder was adopted, so a failure here is logged.
		try {
			projectsRepository.resetSyncStateAfterRestore(adopted, serverKnowsProject = true)
		} catch (e: IOException) {
			Napier.e("Adopted '${adopted.name}' but failed to reset its sync state", e)
		}

		onLog(syncAccLogI(strRes.get(Res.string.sync_log_account_project_adopt_folder, localName)))
		return UnmarkedFolder.Adopted(adopted)
	}

	private sealed interface UnmarkedFolder {
		data object None : UnmarkedFolder
		data object Failed : UnmarkedFolder
		data class Adopted(val projectDef: ProjectDef) : UnmarkedFolder
	}

	/**
	 * Create projects on the server which this client has created locally: every local id absent
	 * from [serverKnownIds]. That covers a project never synced as well as one last synced against
	 * a different or since-reset server, which per-project sync could only 410 on.
	 *
	 * [claimedNames] are local projects that just adopted a server project by name; uploading them
	 * would duplicate that project on the server. A project is created in its group only when the
	 * server holds that group; the next session pushes the placement once it does.
	 */
	private suspend fun createProjectsOnServer(
		tree: ProjectTree,
		claimedNames: Set<String>,
		serverSyncData: BeginProjectsSyncResponse,
		serverKnownIds: Set<ProjectId>,
		excluded: Set<ProjectId>,
		ledger: BaselineLedger,
		onLog: OnSyncLog,
		onUnauthorized: suspend () -> Unit = {},
	) {
		// A shared project is the owner's: uploading it would fork the owner's book under this account.
		val localOnly = tree.projects.filter { def ->
			def.id !in serverKnownIds && def.id !in excluded && def.name !in claimedNames &&
				projectsRepository.getOwner(def) == null
		}

		localOnly.forEach { projectDef ->
			val projectName = projectDef.name
			// Checked up front: the server create runs before any setProjectId that would refuse it.
			if (projectsRepository.isProjectInUse(projectDef)) {
				placer.logInUse(projectDef, onLog)
				return@forEach
			}
			val outcome = try {
				val groupId = tree.placement[projectDef.id]?.takeIf { it in ledger.confirmedGroupIds }
				projectCreateResolver.create(projectDef, serverSyncData.syncId, groupId)
			} catch (_: ProjectInUseException) {
				placer.logInUse(projectDef, onLog)
				return@forEach
			}

			when (outcome) {
				is ServerCreateOutcome.Created -> {
					ledger.recordProject(outcome.projectId, outcome.baseline)
					if (outcome.reminted) {
						onLog(
							syncAccLogW(
								strRes.get(Res.string.sync_log_account_project_id_reminted, projectName)
							)
						)
					}
					onLog(
						syncAccLogI(
							strRes.get(
								Res.string.sync_log_account_project_create_server_success,
								projectName
							)
						)
					)
				}

				ServerCreateOutcome.DeletedElsewhere -> onLog(
					syncAccLogW(
						strRes.get(Res.string.sync_log_account_project_deleted_elsewhere, projectName)
					)
				)

				is ServerCreateOutcome.AdoptConflict -> onLog(
					syncAccLogW(
						strRes.get(
							Res.string.sync_log_account_project_adopt_conflict,
							projectName,
							outcome.heldBy.name,
						)
					)
				)

				ServerCreateOutcome.NeedsAccountSync ->
					error("Account sync may change a project's id, so it never needs account sync")

				ServerCreateOutcome.SharedProject -> Napier.w("'$projectName' is shared with this account, not created")

				is ServerCreateOutcome.Failed -> {
					outcome.error.throwIfSyncSessionInvalid()
					Napier.e("Failed to create project on server: $projectName", outcome.error)
					onLog(
						syncAccLogE(
							strRes.get(
								Res.string.sync_log_account_project_create_server_failure,
								projectName
							)
						)
					)

					if (outcome.error.isAuthenticationFailure()) {
						onUnauthorized()
					}
				}
			}
		}
	}

	/** The account has synced this project's name and placement with the server, so the server holds it. */
	suspend fun hasProjectBaseline(project: ProjectDef): Boolean =
		project.id in accountSyncDatasource.load().projectBaselines

	suspend fun deleteProject(project: ProjectDef) {
		accountSyncDatasource.update { syncData ->
			syncData.copy(
				projectsToDelete = syncData.projectsToDelete + project.id,
				projectsToRename = syncData.projectsToRename
					.filterNot { it.projectId == project.id }
					.toSet(),
				projectBaselines = syncData.projectBaselines - project.id,
			)
		}
	}

	/**
	 * Forgets the account-level queues and baselines, which describe one particular server and mean
	 * nothing to another.
	 */
	suspend fun deleteSyncData() {
		accountSyncDatasource.delete()
	}
}

internal fun Throwable?.isAuthenticationFailure(): Boolean =
	(this is HttpFailureException && statusCode == HttpStatusCode.Unauthorized)

/**
 * Every project id the server accounted for, live or tombstoned. Must be read from the raw
 * begin_sync response: `processProjectSyncData` drops projects this client has queued for
 * deletion, and a project missing for that reason is still known to the server, not dead.
 */
private fun ApiProjectDefinition.owner(): ProjectOwner? = ownerId?.let { ProjectOwner(it, ownerName) }

/** Little Dragon build: the answer to an invitation offered in the account sync. */
enum class InvitationAnswer { Accept, Decline }

/** Asks whether to join a book another author shared; null leaves the invitation for the next sync. */
typealias InvitationResolver = suspend (ApiInvitation) -> InvitationAnswer?

private fun BeginProjectsSyncResponse.knownProjectIds(): Set<ProjectId> =
	projects.mapTo(mutableSetOf()) { it.uuid } + deletedProjects