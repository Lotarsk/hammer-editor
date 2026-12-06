import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.darkrockstudios.apps.hammer.common.compose.markdown.HammerMarkdownConfiguration
import com.darkrockstudios.apps.hammer.common.compose.markdowneditor.MARKDOWN_FORMAT_BAR_IMAGE_LAYOUT_TAG
import com.darkrockstudios.apps.hammer.common.compose.markdowneditor.MarkdownFormatBar
import com.darkrockstudios.apps.hammer.common.preview.KoinApplicationPreview
import com.darkrockstudios.texteditor.CharLineOffset
import com.darkrockstudios.texteditor.markdown.MarkdownExtension
import com.darkrockstudios.texteditor.markdown.withMarkdown
import com.darkrockstudios.texteditor.richstyle.InMemoryImageProvider
import com.darkrockstudios.texteditor.state.rememberTextEditorState
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertTrue

class ImageLayoutMenuTest {

	@get:Rule
	val compose = createComposeRule()

	// Made on first use: Compose registers its graphics only once the test is running.
	private val provider by lazy { InMemoryImageProvider().apply { put("hammer://image/12", ImageBitmap(4, 3)) } }
	private var editor: MarkdownExtension? = null

	private fun mount(cursorLine: Int, imageLayouts: Boolean = true) {
		compose.setContent {
			KoinApplicationPreview {
				val state = rememberTextEditorState()
				val markdown = remember(state) { state.withMarkdown(HammerMarkdownConfiguration, provider) }
				editor = markdown
				LaunchedEffect(markdown) {
					markdown.importMarkdown("Above\n![a](hammer://image/12)\nBelow")
					state.cursor.updatePosition(CharLineOffset(cursorLine, 0))
				}
				MarkdownFormatBar(markdownState = markdown, imageLayouts = imageLayouts)
			}
		}
		compose.waitForIdle()
	}

	private fun optionsButton() = compose.onNodeWithTag(MARKDOWN_FORMAT_BAR_IMAGE_LAYOUT_TAG, useUnmergedTree = true)

	@Test
	fun `image options are offered with the cursor on an image`() {
		mount(cursorLine = 1)

		optionsButton().assertExists()
	}

	@Test
	fun `image options are not offered away from an image`() {
		mount(cursorLine = 2)

		optionsButton().assertDoesNotExist()
	}

	@Test
	fun `image options are not offered unless the editor asks for them`() {
		mount(cursorLine = 1, imageLayouts = false)

		optionsButton().assertDoesNotExist()
	}

	@Test
	fun `picking a size and a position saves them on the image`() {
		mount(cursorLine = 1)

		optionsButton().performClick()
		compose.onNodeWithText("Small (25%)").performClick()
		optionsButton().performClick()
		compose.onNodeWithText("Align left").performClick()
		compose.waitForIdle()

		val saved = editor!!.exportAsMarkdown()
		assertTrue("![a](hammer://image/12?w=25&align=left)" in saved, saved)
	}

	@Test
	fun `wrap is offered only for an aligned image`() {
		mount(cursorLine = 1)

		optionsButton().performClick()
		compose.onNodeWithText(WRAP).assertDoesNotExist()
		compose.onNodeWithText("Align right").performClick()
		optionsButton().performClick()
		compose.onNodeWithText(WRAP).assertExists()
	}

	@Test
	fun `wrap is saved on the image, and centring the image clears it`() {
		mount(cursorLine = 1)

		optionsButton().performClick()
		compose.onNodeWithText("Align left").performClick()
		optionsButton().performClick()
		compose.onNodeWithText(WRAP).performClick()
		compose.waitForIdle()
		val wrapped = editor!!.exportAsMarkdown()
		assertTrue("![a](hammer://image/12?align=left&wrap=1)" in wrapped, wrapped)

		optionsButton().performClick()
		compose.onNodeWithText("Center").performClick()
		compose.waitForIdle()
		val centred = editor!!.exportAsMarkdown()
		assertTrue("![a](hammer://image/12)" in centred, centred)
	}

	private companion object {
		const val WRAP = "Wrap text around it"
	}
}
