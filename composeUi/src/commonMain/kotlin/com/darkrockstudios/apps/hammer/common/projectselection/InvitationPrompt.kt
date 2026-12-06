package com.darkrockstudios.apps.hammer.common.projectselection

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.darkrockstudios.apps.hammer.Res
import com.darkrockstudios.apps.hammer.base.http.ApiCopyPolicy
import com.darkrockstudios.apps.hammer.base.http.ApiInvitation
import com.darkrockstudios.apps.hammer.common.compose.Ui
import com.darkrockstudios.apps.hammer.common.compose.designsystem.HdHairlineButton
import com.darkrockstudios.apps.hammer.common.compose.resources.get
import com.darkrockstudios.apps.hammer.common.data.sync.accountsync.InvitationAnswer
import com.darkrockstudios.apps.hammer.sync_invitation_accept
import com.darkrockstudios.apps.hammer.sync_invitation_decline
import com.darkrockstudios.apps.hammer.sync_invitation_detail
import com.darkrockstudios.apps.hammer.sync_invitation_later
import com.darkrockstudios.apps.hammer.sync_invitation_message
import com.darkrockstudios.apps.hammer.sync_invitation_terms_delete
import com.darkrockstudios.apps.hammer.sync_invitation_terms_keep

const val InvitationPromptTestTag = "sync-invitation-prompt"

/**
 * Little Dragon build: asks, mid-sync, whether to join a book another author shared: "<owner> wishes to
 * collaborate with you on:", the title on a line of its own, the copy-policy terms, then Accept,
 * Decline or Later. Later leaves it for the next sync.
 */
@Composable
fun InvitationPrompt(
	invitation: ApiInvitation,
	onAnswer: (InvitationAnswer?) -> Unit,
	modifier: Modifier = Modifier,
) {
	Column(
		modifier = modifier
			.fillMaxWidth()
			.verticalScroll(rememberScrollState())
			.padding(horizontal = Ui.Padding.XL, vertical = Ui.Padding.L)
			.testTag(InvitationPromptTestTag),
		verticalArrangement = Arrangement.spacedBy(Ui.Padding.L),
	) {
		Text(
			text = Res.string.sync_invitation_message.get(invitation.ownerName),
			style = MaterialTheme.typography.bodyLarge,
			color = MaterialTheme.colorScheme.onSurface,
		)
		// The book's title on a line of its own, so it reads apart from the sentence.
		Text(
			text = invitation.projectName,
			style = MaterialTheme.typography.titleLarge,
			color = MaterialTheme.colorScheme.primary,
			modifier = Modifier.padding(start = Ui.Padding.L),
		)
		Text(
			text = when (invitation.copyPolicy) {
				ApiCopyPolicy.DELETE -> Res.string.sync_invitation_terms_delete.get()
				ApiCopyPolicy.KEEP -> Res.string.sync_invitation_terms_keep.get()
			},
			style = MaterialTheme.typography.bodyMedium,
			color = MaterialTheme.colorScheme.onSurface,
		)
		Text(
			text = Res.string.sync_invitation_detail.get(),
			style = MaterialTheme.typography.bodyMedium,
			color = MaterialTheme.colorScheme.onSurfaceVariant,
		)
		Row(
			modifier = Modifier.fillMaxWidth(),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(Ui.Padding.M),
		) {
			HdHairlineButton(
				label = Res.string.sync_invitation_later.get(),
				onClick = { onAnswer(null) },
			)
			Spacer(modifier = Modifier.weight(1f))
			HdHairlineButton(
				label = Res.string.sync_invitation_decline.get(),
				onClick = { onAnswer(InvitationAnswer.Decline) },
				danger = true,
			)
			HdHairlineButton(
				label = Res.string.sync_invitation_accept.get(),
				onClick = { onAnswer(InvitationAnswer.Accept) },
				emphasised = true,
			)
		}
	}
}
