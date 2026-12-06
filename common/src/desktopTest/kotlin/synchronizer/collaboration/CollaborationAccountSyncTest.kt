package synchronizer.collaboration

import com.darkrockstudios.apps.hammer.Res
import com.darkrockstudios.apps.hammer.base.ProjectId
import com.darkrockstudios.apps.hammer.base.http.ApiAccessEnd
import com.darkrockstudios.apps.hammer.base.http.ApiCopyPolicy
import com.darkrockstudios.apps.hammer.base.http.ApiEndedAccess
import com.darkrockstudios.apps.hammer.base.http.ApiErrorCode
import com.darkrockstudios.apps.hammer.base.http.ApiInvitation
import com.darkrockstudios.apps.hammer.base.http.ApiLeaveResponse
import com.darkrockstudios.apps.hammer.base.http.ApiProjectDefinition
import com.darkrockstudios.apps.hammer.base.http.BeginProjectsSyncResponse
import com.darkrockstudios.apps.hammer.base.http.CollaborationErrorCode
import com.darkrockstudios.apps.hammer.base.http.CreateProjectResponse
import com.darkrockstudios.apps.hammer.base.http.HttpResponseError
import com.darkrockstudios.apps.hammer.common.data.ProjectDef
import com.darkrockstudios.apps.hammer.common.data.projectbackup.ProjectBackupDef
import com.darkrockstudios.apps.hammer.common.data.projectbackup.ProjectBackupService
import com.darkrockstudios.apps.hammer.common.data.projectsrepository.ProjectOwner
import com.darkrockstudios.apps.hammer.common.data.projectsrepository.ProjectsRepository
import com.darkrockstudios.apps.hammer.common.data.projectsrepository.ProjectsService
import com.darkrockstudios.apps.hammer.common.data.sync.accountsync.AccountSessionLock
import com.darkrockstudios.apps.hammer.common.data.sync.accountsync.ClientAccountSynchronizer
import com.darkrockstudios.apps.hammer.common.data.sync.accountsync.InvitationAnswer
import com.darkrockstudios.apps.hammer.common.data.sync.accountsync.ProjectAttributeSyncPhase
import com.darkrockstudios.apps.hammer.common.data.sync.accountsync.SharedCopyRemover
import com.darkrockstudios.apps.hammer.common.data.sync.accountsync.groups.GroupSyncPhase
import com.darkrockstudios.apps.hammer.common.data.sync.ideassync.ClientIdeasSynchronizer
import com.darkrockstudios.apps.hammer.common.data.sync.projectsync.ProjectCreateResolver
import com.darkrockstudios.apps.hammer.common.fileio.okio.toOkioPath
import com.darkrockstudios.apps.hammer.common.server.HttpFailureException
import com.darkrockstudios.apps.hammer.sync_log_account_invitation_accepted
import com.darkrockstudios.apps.hammer.sync_log_account_invitation_declined
import com.darkrockstudios.apps.hammer.sync_log_account_invitation_pen_name
import com.darkrockstudios.apps.hammer.sync_log_account_leave_waiting
import com.darkrockstudios.apps.hammer.sync_log_account_shared_project_renamed_on_arrival
import com.darkrockstudios.apps.hammer.sync_log_account_shared_removed
import com.darkrockstudios.apps.hammer.sync_log_account_shared_terms_changed
import com.darkrockstudios.apps.hammer.sync_shared_copy_deleted
import com.darkrockstudios.apps.hammer.sync_shared_copy_kept
import io.ktor.http.HttpStatusCode
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import okio.Path
import okio.Path.Companion.toPath
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import synchronizer.ProjectsDirSyncTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The Little Dragon build's collaboration in the account sync, on a real projects directory: invitations
 * answered mid-sync, "(shared)" names, the copy policy applied when access ends, and leaving.
 */
class CollaborationAccountSyncTest : ProjectsDirSyncTest() {

	private val sharedId = ProjectId.randomUUID()
	private val alice = ProjectOwner(7L, "Alice")
	private val listing = ApiProjectDefinition(
		"Shared", sharedId, ownerId = alice.id, ownerName = alice.name, copyPolicy = ApiCopyPolicy.DELETE,
	)
	private val cacheRoot: Path = "/cache/projects".toPath()
	private lateinit var backups: ProjectBackupService

	@BeforeEach
	override fun setup() {
		super.setup()
		coEvery { serverProjectsApi.endProjectsSync(any()) } returns Result.success("ok")
		coEvery { serverProjectsApi.reportSharedCopy(any(), any()) } returns Result.success("ok")
		backups = mockk(relaxed = true)
		every { backups.getBackups(any()) } returns emptyList()
	}

	private fun synchronizer(): ClientAccountSynchronizer {
		val ideas = mockk<ClientIdeasSynchronizer>()
		coEvery { ideas.syncIdeas(any(), any(), any(), any()) } returns true
		val sessionLock = AccountSessionLock()
		return ClientAccountSynchronizer(
			fileSystem = ffs,
			globalSettingsStore = globalSettingsStore,
			projectsRepository = repo,
			serverProjectsApi = serverProjectsApi,
			accountSyncDatasource = accountSyncDatasource,
			groupSyncPhase = GroupSyncPhase(repo, serverProjectsApi, strRes),
			projectAttributeSyncPhase = ProjectAttributeSyncPhase(repo, serverProjectsApi, strRes),
			projectCreateResolver = ProjectCreateResolver(serverProjectsApi, repo, accountSyncDatasource, sessionLock),
			sessionLock = sessionLock,
			ideasSynchronizer = ideas,
			dataMigrator = mockk(relaxed = true),
			networkConnectivity = mockk(relaxed = true),
			json = json,
			toml = toml,
			strRes = strRes,
			sharedCopyRemover = SharedCopyRemover(ffs, repo, backups) { cacheRoot },
		)
	}

	private fun serverLists(
		vararg projects: ApiProjectDefinition,
		invitations: List<ApiInvitation> = emptyList(),
		endedAccess: List<ApiEndedAccess> = emptyList(),
	) {
		coEvery { serverProjectsApi.beginProjectsSync() } returns Result.success(
			BeginProjectsSyncResponse(
				syncId = "sync-1",
				projects = projects.toSet(),
				deletedProjects = emptySet(),
				invitations = invitations,
				endedAccess = endedAccess,
			)
		)
	}

	private suspend fun sync(answer: InvitationAnswer? = null): Boolean =
		synchronizer().syncProjects(onLog = {}, onUnauthorized = {}, onInvitation = { answer })

	private fun named(name: String): ProjectDef? = repo.findProject(name)

	private suspend fun sharedAndSynced(): ProjectDef {
		serverLists(listing)
		assertTrue(sync())
		return assertNotNull(named("Shared"))
	}

	private fun ended(
		policy: ApiCopyPolicy,
		how: ApiAccessEnd = ApiAccessEnd.REMOVED,
		reason: String? = "Agreement ended",
	) = ApiEndedAccess(
		projectId = sharedId,
		projectName = "Shared",
		ownerName = "Alice",
		ended = how,
		reason = reason,
		copyPolicy = policy,
		endedAt = Instant.parse("2026-11-17T10:00:00Z"),
	)

	private val invitation = ApiInvitation(
		inviteId = 11L,
		projectId = sharedId,
		projectName = "Shared",
		ownerId = alice.id,
		ownerName = "Alice",
		copyPolicy = ApiCopyPolicy.KEEP,
	)

	// --- invitations -------------------------------------------------------------------------

	@Test
	fun `an accepted invitation's book arrives in the same sync`() = runTest {
		serverLists(invitations = listOf(invitation))
		coEvery { serverProjectsApi.acceptInvitation(11L) } returns
			Result.success(listing.copy(copyPolicy = ApiCopyPolicy.KEEP))

		assertTrue(sync(InvitationAnswer.Accept))

		val def = assertNotNull(named("Shared"))
		assertEquals(sharedId, def.id)
		assertEquals(alice, repo.getOwner(def))
		assertEquals(ApiCopyPolicy.KEEP, repo.getCopyPolicy(def))
		assertTrue(strRes.requested.contains(Res.string.sync_log_account_invitation_accepted))
	}

	@Test
	fun `a declined invitation is answered, and one left for later is not`() = runTest {
		serverLists(invitations = listOf(invitation))
		coEvery { serverProjectsApi.declineInvitation(11L) } returns Result.success("Declined")

		assertTrue(sync(null))
		coVerify(exactly = 0) { serverProjectsApi.declineInvitation(any()) }
		coVerify(exactly = 0) { serverProjectsApi.acceptInvitation(any()) }

		assertTrue(sync(InvitationAnswer.Decline))
		coVerify(exactly = 1) { serverProjectsApi.declineInvitation(11L) }
		assertNull(named("Shared"))
		assertTrue(strRes.requested.contains(Res.string.sync_log_account_invitation_declined))
	}

	@Test
	fun `accepting without a pen name says so and creates nothing`() = runTest {
		serverLists(invitations = listOf(invitation))
		coEvery { serverProjectsApi.acceptInvitation(11L) } returns Result.failure(
			HttpFailureException(
				statusCode = HttpStatusCode.Conflict,
				error = HttpResponseError(
					error = "Conflict",
					displayMessage = "pen name",
					errorCode = CollaborationErrorCode.PEN_NAME_REQUIRED,
				),
			)
		)

		assertTrue(sync(InvitationAnswer.Accept))

		assertNull(named("Shared"))
		assertTrue(strRes.requested.contains(Res.string.sync_log_account_invitation_pen_name))
	}

	// --- "(shared)" names --------------------------------------------------------------------

	@Test
	fun `a shared book whose name is taken here arrives as Name (shared), and stays so`() = runTest {
		val local = project("Shared")
		coEvery { serverProjectsApi.createProject("Shared", local.id, "sync-1", null) } returns
			Result.success(CreateProjectResponse(local.id, alreadyExisted = false))
		serverLists(listing)

		assertTrue(sync())

		val shared = assertNotNull(named("Shared (shared)"))
		assertEquals(sharedId, shared.id)
		assertEquals(alice, repo.getOwner(shared))
		assertNull(repo.getOwner(local))
		assertTrue(strRes.requested.contains(Res.string.sync_log_account_shared_project_renamed_on_arrival))

		// The next sync leaves both names alone: the shared one agrees with the server's.
		serverLists(listing, ApiProjectDefinition("Shared", local.id))
		assertTrue(sync())
		assertNotNull(named("Shared (shared)"))
		assertEquals(local.id, named("Shared")?.id)
		coVerify(exactly = 0) { serverProjectsApi.renameProject(any(), any(), any()) }
	}

	@Test
	fun `a second taken name is numbered`() = runTest {
		val first = project("Shared")
		val second = project("Shared (shared)")
		listOf(first, second).forEach { local ->
			coEvery { serverProjectsApi.createProject(local.name, local.id, "sync-1", null) } returns
				Result.success(CreateProjectResponse(local.id, alreadyExisted = false))
		}
		serverLists(listing)

		assertTrue(sync())

		assertEquals(sharedId, named("Shared (shared 2)")?.id)
	}

	@Test
	fun `an owner's rename follows to the next free shared name`() = runTest {
		val def = sharedAndSynced()
		val renamed = project("Renamed")
		coEvery { serverProjectsApi.createProject("Renamed", renamed.id, "sync-1", null) } returns
			Result.success(CreateProjectResponse(renamed.id, alreadyExisted = false))

		serverLists(listing.copy(name = "Renamed"))
		assertTrue(sync())

		assertEquals(def.id, named("Renamed (shared)")?.id)
	}

	// --- ended access ------------------------------------------------------------------------

	@Test
	fun `removal under the delete policy deletes the copy, its caches and backups, and reports it`() = runTest {
		val def = sharedAndSynced()
		val cache = cacheRoot / ProjectsRepository.encodeForFilename("Shared")
		ffs.createDirectories(cache)
		ffs.write(cache / "stats.toml") { writeUtf8("words = 1") }
		val backup = ProjectBackupDef(path = def.path, projectName = "Shared", date = Instant.parse("2026-11-01T00:00:00Z"))
		every { backups.getBackups("Shared") } returns listOf(backup)

		serverLists(endedAccess = listOf(ended(ApiCopyPolicy.DELETE)))
		assertTrue(sync())

		assertFalse(ffs.exists(def.path.toOkioPath()))
		assertFalse(ffs.exists(cache))
		verify { backups.deleteBackup(backup) }
		coVerify(exactly = 1) { serverProjectsApi.reportSharedCopy(sharedId, false) }
		assertEquals(
			listOf(listOf<Any>("Shared", "Alice", "Agreement ended")),
			strRes.argsOf(Res.string.sync_log_account_shared_removed),
		)
		assertTrue(strRes.requested.contains(Res.string.sync_shared_copy_deleted))
		assertFalse(sharedId in accountSyncDatasource.load().projectBaselines)
	}

	@Test
	fun `removal under the keep policy parks the copy and reports it`() = runTest {
		val def = sharedAndSynced()

		serverLists(endedAccess = listOf(ended(ApiCopyPolicy.KEEP)))
		assertTrue(sync())

		assertTrue(ffs.exists(def.path.toOkioPath()))
		assertFalse(repo.isSyncEnabled(def))
		coVerify(exactly = 1) { serverProjectsApi.reportSharedCopy(sharedId, true) }
		assertTrue(strRes.requested.contains(Res.string.sync_shared_copy_kept))
	}

	@Test
	fun `an ended book this device never held is left alone`() = runTest {
		serverLists(endedAccess = listOf(ended(ApiCopyPolicy.DELETE)))
		assertTrue(sync())
		coVerify(exactly = 0) { serverProjectsApi.reportSharedCopy(any(), any()) }
	}

	@Test
	fun `the owner's change of terms is told at the next sync`() = runTest {
		sharedAndSynced()

		serverLists(listing.copy(copyPolicy = ApiCopyPolicy.KEEP))
		assertTrue(sync())

		assertEquals(ApiCopyPolicy.KEEP, repo.getCopyPolicy(assertNotNull(named("Shared"))))
		assertEquals(1, strRes.argsOf(Res.string.sync_log_account_shared_terms_changed).size)
	}

	// --- leaving -----------------------------------------------------------------------------

	@Test
	fun `leaving waits for the book's sync, then leaves with the reason and applies the policy`() = runTest {
		val def = sharedAndSynced()
		val synchronizer = synchronizer()
		coEvery { serverProjectsApi.leaveSharedProject(sharedId, "Finished my part") } returns
			Result.success(ApiLeaveResponse(ApiCopyPolicy.DELETE))

		assertTrue(ProjectsService(repo, synchronizer).leaveProject(def, "  Finished my part "))
		assertTrue(repo.isSyncEnabled(def), "The book keeps syncing until it is left")

		// Its sync failed: nothing is left yet.
		assertTrue(synchronizer.completeLeaves(emptySet(), onLog = {}).isEmpty())
		coVerify(exactly = 0) { serverProjectsApi.leaveSharedProject(any(), any()) }
		assertTrue(strRes.requested.contains(Res.string.sync_log_account_leave_waiting))

		assertEquals(setOf(sharedId), synchronizer.completeLeaves(setOf(sharedId), onLog = {}))
		assertFalse(ffs.exists(def.path.toOkioPath()))
		coVerify(exactly = 1) { serverProjectsApi.reportSharedCopy(sharedId, false) }
		assertTrue(accountSyncDatasource.load().projectsToLeave.isEmpty())
	}

	@Test
	fun `a blank reason does not leave`() = runTest {
		val def = sharedAndSynced()
		assertFalse(ProjectsService(repo, synchronizer()).leaveProject(def, "   "))
		assertTrue(accountSyncDatasource.load().projectsToLeave.isEmpty())
	}

	@Test
	fun `a leave the server answers not_member is dropped, for the ended access to settle`() = runTest {
		val def = sharedAndSynced()
		val synchronizer = synchronizer()
		coEvery { serverProjectsApi.leaveSharedProject(sharedId, any()) } returns Result.failure(
			HttpFailureException(
				statusCode = HttpStatusCode.Forbidden,
				error = HttpResponseError(error = "Forbidden", displayMessage = "nope", errorCode = ApiErrorCode.NOT_MEMBER),
			)
		)
		assertTrue(ProjectsService(repo, synchronizer).leaveProject(def, "Bye"))

		assertTrue(synchronizer.completeLeaves(setOf(sharedId), onLog = {}).isEmpty())

		assertTrue(accountSyncDatasource.load().projectsToLeave.isEmpty())
		assertTrue(ffs.exists(def.path.toOkioPath()))
	}
}
