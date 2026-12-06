package com.darkrockstudios.apps.hammer.common.storyeditor.sceneeditor

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.darkrockstudios.apps.hammer.Res
import com.darkrockstudios.apps.hammer.base.http.ServerEdit
import com.darkrockstudios.apps.hammer.common.compose.Ui
import com.darkrockstudios.apps.hammer.common.compose.resources.get
import com.darkrockstudios.apps.hammer.common.util.format
import com.darkrockstudios.apps.hammer.scene_editor_last_edited_by
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

const val SCENE_LAST_EDITED_TAG = "scene-last-edited"

/**
 * "Last edited by <pen name> · <date>" (Little Dragon build): who last saved this scene of a shared book on
 * the server. Nothing is shown for a book that was never shared.
 */
@Composable
fun SceneLastEdited(edit: ServerEdit?, modifier: Modifier = Modifier) {
	if (edit == null) return
	val date = edit.editedAt.toLocalDateTime(TimeZone.currentSystemDefault()).format("dd MMM `yy HH:mm")
	Text(
		text = Res.string.scene_editor_last_edited_by.get(edit.editorName, date),
		style = MaterialTheme.typography.bodySmall,
		color = MaterialTheme.colorScheme.onSurfaceVariant,
		modifier = modifier
			.fillMaxWidth()
			.padding(horizontal = Ui.Padding.XL, vertical = Ui.Padding.S)
			.testTag(SCENE_LAST_EDITED_TAG),
	)
}
