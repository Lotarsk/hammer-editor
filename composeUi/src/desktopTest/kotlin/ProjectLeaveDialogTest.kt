import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.darkrockstudios.apps.hammer.base.http.ApiCopyPolicy
import com.darkrockstudios.apps.hammer.common.components.projectselection.projectslist.ProjectsList
import com.darkrockstudios.apps.hammer.common.preview.fakeProjectData
import com.darkrockstudios.apps.hammer.common.projectselection.LEAVE_REASON_FIELD_TAG
import com.darkrockstudios.apps.hammer.common.projectselection.ProjectLeaveDialog
import io.mockk.mockk
import io.mockk.verify
import org.junit.Rule
import org.junit.Test

/**
 * Little Dragon build (deliberate change to #1054's test): leaving needs a reason, the dialog says the book
 * syncs first, and what the owner's copy policy does with this copy.
 */
class ProjectLeaveDialogTest {
	@get:Rule
	val compose = createComposeRule()

	private val projectDef = fakeProjectData().definition

	@Test
	fun `Leaving names the owner, states the keep policy and needs a reason`() {
		val component = mockk<ProjectsList>(relaxed = true)
		compose.setContent {
			ProjectLeaveDialog(component, projectDef, ownerName = "Alice", close = {}, copyPolicy = ApiCopyPolicy.KEEP)
		}

		compose.onNodeWithText("Alice's copy is not touched", substring = true).assertIsDisplayed()
		compose.onNodeWithText("syncs once more first", substring = true).assertIsDisplayed()
		compose.onNodeWithText("your copy stays on this device", substring = true).assertIsDisplayed()
		compose.onNodeWithText("Leave").assertIsNotEnabled()

		compose.onNodeWithTag(LEAVE_REASON_FIELD_TAG, useUnmergedTree = true).performTextInput("Moving on")
		compose.onNodeWithText("Leave").performClick()
		compose.waitForIdle()

		verify { component.leaveProject(projectDef, "Moving on") }
		verify(exactly = 0) { component.deleteProject(any(), any()) }
	}

	@Test
	fun `Under the delete policy it says the copy is deleted`() {
		val component = mockk<ProjectsList>(relaxed = true)
		compose.setContent {
			ProjectLeaveDialog(component, projectDef, ownerName = "Alice", close = {}, copyPolicy = ApiCopyPolicy.DELETE)
		}

		compose.onNodeWithText("your copy is deleted from this device", substring = true).assertIsDisplayed()
	}

	@Test
	fun `Cancelling leaves nothing`() {
		val component = mockk<ProjectsList>(relaxed = true)
		compose.setContent { ProjectLeaveDialog(component, projectDef, ownerName = null, close = {}) }

		compose.onNodeWithText("The owner's copy is not touched", substring = true).assertIsDisplayed()
		compose.onNodeWithText("Cancel").performClick()
		compose.waitForIdle()

		verify(exactly = 0) { component.leaveProject(any(), any()) }
	}
}
