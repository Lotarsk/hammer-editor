package com.darkrockstudios.apps.hammer.common.projectselection

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.darkrockstudios.apps.hammer.Res
import com.darkrockstudios.apps.hammer.base.http.ApiCopyPolicy
import com.darkrockstudios.apps.hammer.base.http.MAX_COLLABORATION_REASON_LENGTH
import com.darkrockstudios.apps.hammer.base.http.normalizeCollaborationReason
import com.darkrockstudios.apps.hammer.common.components.projectselection.projectslist.ProjectsList
import com.darkrockstudios.apps.hammer.common.compose.AnimatedDialog
import com.darkrockstudios.apps.hammer.common.compose.FormDialogScaffold
import com.darkrockstudios.apps.hammer.common.compose.designsystem.HdHairlineField
import com.darkrockstudios.apps.hammer.common.compose.resources.get
import com.darkrockstudios.apps.hammer.common.data.ProjectDef
import com.darkrockstudios.apps.hammer.delete_project_cancel
import com.darkrockstudios.apps.hammer.leave_project_confirm
import com.darkrockstudios.apps.hammer.leave_project_copy_deleted
import com.darkrockstudios.apps.hammer.leave_project_copy_kept
import com.darkrockstudios.apps.hammer.leave_project_copy_terms_unknown
import com.darkrockstudios.apps.hammer.leave_project_owner_untouched
import com.darkrockstudios.apps.hammer.leave_project_owner_untouched_unnamed
import com.darkrockstudios.apps.hammer.leave_project_reason_hint
import com.darkrockstudios.apps.hammer.leave_project_reason_label
import com.darkrockstudios.apps.hammer.leave_project_syncs_first
import com.darkrockstudios.apps.hammer.leave_project_title

const val LEAVE_REASON_FIELD_TAG = "leave-project-reason"

/**
 * In place of the delete dialog for a project shared with this account. Little Dragon build: a reason is
 * required, the book syncs once more before it is left, and the text says what the owner's copy
 * policy does with this copy.
 */
@Composable
fun ProjectLeaveDialog(
	component: ProjectsList,
	projectDef: ProjectDef,
	ownerName: String?,
	close: () -> Unit,
	copyPolicy: ApiCopyPolicy? = null,
) {
	var isOpen by remember { mutableStateOf(true) }

	AnimatedDialog(
		visible = isOpen,
		onCloseRequest = { isOpen = false },
		onDismissed = close,
		modifier = Modifier.fillMaxSize(),
		contentAlignment = Alignment.Center,
	) {
		ProjectLeaveContent(
			projectName = projectDef.name,
			ownerName = ownerName,
			copyPolicy = copyPolicy,
			onConfirm = { reason ->
				component.leaveProject(projectDef, reason)
				isOpen = false
			},
			onCancel = { isOpen = false },
		)
	}
}

@Composable
fun ProjectLeaveContent(
	projectName: String,
	ownerName: String?,
	onConfirm: (reason: String) -> Unit,
	onCancel: () -> Unit,
	copyPolicy: ApiCopyPolicy? = null,
) {
	var reason by rememberSaveable { mutableStateOf("") }
	val reasonValid = normalizeCollaborationReason(reason) != null
	val copyText = when (copyPolicy) {
		ApiCopyPolicy.DELETE -> Res.string.leave_project_copy_deleted.get()
		ApiCopyPolicy.KEEP -> Res.string.leave_project_copy_kept.get()
		null -> Res.string.leave_project_copy_terms_unknown.get()
	}
	val ownerUntouched = ownerName?.takeIf { it.isNotBlank() }
		?.let { Res.string.leave_project_owner_untouched.get(it) }
		?: Res.string.leave_project_owner_untouched_unnamed.get()

	FormDialogScaffold(
		title = Res.string.leave_project_title.get(),
		subject = projectName,
		confirmLabel = Res.string.leave_project_confirm.get(),
		cancelLabel = Res.string.delete_project_cancel.get(),
		onConfirm = { onConfirm(reason.trim()) },
		onCancel = onCancel,
		confirmEnabled = reasonValid,
	) {
		listOf(ownerUntouched, Res.string.leave_project_syncs_first.get(), copyText).forEach { paragraph ->
			Text(
				text = paragraph,
				style = MaterialTheme.typography.bodyMedium,
				color = MaterialTheme.colorScheme.onSurfaceVariant,
			)
		}
		HdHairlineField(
			label = Res.string.leave_project_reason_label.get(),
			value = reason,
			onValueChange = { reason = it.take(MAX_COLLABORATION_REASON_LENGTH) },
			hint = Res.string.leave_project_reason_hint.get(),
			singleLine = false,
			minLines = 2,
			testTag = LEAVE_REASON_FIELD_TAG,
		)
	}
}
