import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.darkrockstudios.apps.hammer.base.ProjectId
import com.darkrockstudios.apps.hammer.base.http.ApiCopyPolicy
import com.darkrockstudios.apps.hammer.base.http.ApiInvitation
import com.darkrockstudios.apps.hammer.common.data.sync.accountsync.InvitationAnswer
import com.darkrockstudios.apps.hammer.common.projectselection.InvitationPrompt
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals

/** The sync dialog's invitation prompt (Little Dragon build). */
class InvitationPromptTest {
	@get:Rule
	val compose = createComposeRule()

	private fun invitation(policy: ApiCopyPolicy) = ApiInvitation(
		inviteId = 1L,
		projectId = ProjectId("p-1"),
		projectName = "The Long Road",
		ownerId = 7L,
		ownerName = "Alice",
		copyPolicy = policy,
	)

	@Test
	fun `the owner, the title on its own line and the terms are shown, and each answer is passed on`() {
		val answers = mutableListOf<InvitationAnswer?>()
		compose.setContent { InvitationPrompt(invitation(ApiCopyPolicy.DELETE), onAnswer = { answers += it }) }

		compose.onNodeWithText("Alice wishes to collaborate with you on:").assertIsDisplayed()
		compose.onNodeWithText("The Long Road").assertIsDisplayed()
		compose.onNodeWithText("your copy of the book is deleted", substring = true).assertIsDisplayed()

		compose.onNodeWithText("Later").performClick()
		compose.onNodeWithText("Decline").performClick()
		compose.onNodeWithText("Accept").performClick()
		compose.waitForIdle()

		assertEquals(listOf(null, InvitationAnswer.Decline, InvitationAnswer.Accept), answers)
	}

	@Test
	fun `keep terms say the copy may be kept`() {
		compose.setContent { InvitationPrompt(invitation(ApiCopyPolicy.KEEP), onAnswer = {}) }

		compose.onNodeWithText("you may keep a copy of the book", substring = true).assertIsDisplayed()
	}
}
