import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.darkrockstudios.apps.hammer.base.http.ServerEdit
import com.darkrockstudios.apps.hammer.common.storyeditor.sceneeditor.SCENE_LAST_EDITED_TAG
import com.darkrockstudios.apps.hammer.common.storyeditor.sceneeditor.SceneLastEdited
import org.junit.Rule
import org.junit.Test
import kotlin.time.Instant

/** "Last edited by" (Little Dragon build) in the scene editor of a shared book. */
class SceneLastEditedTest {
	@get:Rule
	val compose = createComposeRule()

	@Test
	fun `a shared scene names who last edited it`() {
		val edit = ServerEdit("Member Pen", Instant.parse("2026-11-08T09:00:00Z"))
		compose.setContent { SceneLastEdited(edit) }

		compose.onNodeWithText("Last edited by Member Pen", substring = true).assertIsDisplayed()
	}

	@Test
	fun `a scene without a recorded edit shows nothing`() {
		compose.setContent { SceneLastEdited(null) }

		compose.onNodeWithTag(SCENE_LAST_EDITED_TAG).assertDoesNotExist()
	}
}
