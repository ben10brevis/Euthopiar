package com.euthopiar.ui.settings.pages

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.euthopiar.data.notifications.LiveAlertManager
import com.euthopiar.data.party.PartyRepository
import com.euthopiar.data.party.PartyVideo
import com.euthopiar.data.party.PartyVoice
import com.euthopiar.ui.party.PartyPanelDialog
import com.euthopiar.ui.settings.components.OpenSettingsSectionHeader
import com.euthopiar.ui.settings.components.SettingsScaffold
import com.euthopiar.ui.theme.Dimens

@Composable
fun WatchPartySettingsPage(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val partyState by PartyRepository.state.collectAsStateWithLifecycle()
    val voiceState by PartyVoice.state.collectAsStateWithLifecycle()
    val videoState by PartyVideo.state.collectAsStateWithLifecycle()
    val liveAlertsEnabled by LiveAlertManager.enabled.collectAsStateWithLifecycle()
    var showPartyLobby by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        PartyRepository.initialize(context)
        PartyVoice.initialize(context)
        PartyVideo.initialize(context)
    }

    SettingsScaffold(
        title = "Watch Party",
        onBack = onBack,
        modifier = modifier,
    ) { _ ->
        val activeParty = partyState.party

        OpenSettingsSectionHeader(title = "Room Status")
        Spacer(Modifier.height(Dimens.spacing12))

        Surface(
            color = Color.White.copy(alpha = 0.05f),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = if (activeParty != null) "Connected to ${activeParty.code}" else "No active Watch Party",
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                )
                Text(
                    text = if (activeParty != null) {
                        "${activeParty.members.size} participant(s) • NavPlay Server Realtime"
                    } else {
                        "Host or join synchronized rooms with mic, video, and chat via your NavPlay Supabase server."
                    },
                    color = Color.White.copy(alpha = 0.65f),
                    fontSize = 12.sp,
                )
                Button(
                    onClick = { showPartyLobby = true },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF8B5CF6)),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(if (activeParty != null) "Open Watch Party Room" else "Open Watch Party Lobby")
                }
            }
        }

        if (activeParty != null && activeParty.isHost) {
            Spacer(Modifier.height(Dimens.spacing16))
            OpenSettingsSectionHeader(title = "Host Controls")
            Spacer(Modifier.height(Dimens.spacing8))
            SettingsToggleRow(
                title = "Host-Only Playback Controls",
                subtitle = "Prevent guests from pausing, seeking, or changing speed",
                checked = activeParty.hostOnly,
                onCheckedChange = PartyRepository::setHostOnly,
            )
            SettingsToggleRow(
                title = "Share Current Stream",
                subtitle = "Allow guests to receive your shareable stream URL",
                checked = activeParty.sharing,
                onCheckedChange = PartyRepository::setSharing,
            )
        }

        Spacer(Modifier.height(Dimens.spacing16))
        OpenSettingsSectionHeader(title = "Voice & Camera")
        Spacer(Modifier.height(Dimens.spacing8))

        SettingsToggleRow(
            title = "Speaker Audio",
            subtitle = "Hear other participants during Watch Party",
            checked = voiceState.speakerEnabled,
            onCheckedChange = { desired ->
                if (desired != voiceState.speakerEnabled) PartyVoice.toggleSpeaker()
            },
        )
        SettingsToggleRow(
            title = "Show Self Camera Preview",
            subtitle = "Display your own camera bubble in the player overlay",
            checked = videoState.showSelfOnScreen,
            onCheckedChange = PartyVideo::setShowSelfOnScreen,
        )
        SettingsToggleRow(
            title = "Cinema Auto-Fade",
            subtitle = "Dim camera bubbles when player controls are hidden",
            checked = videoState.cinemaAutoFade,
            onCheckedChange = PartyVideo::setCinemaAutoFade,
        )

        Spacer(Modifier.height(Dimens.spacing16))
        OpenSettingsSectionHeader(title = "Live Alerts")
        Spacer(Modifier.height(Dimens.spacing8))

        SettingsToggleRow(
            title = "Live Alerts Notifications",
            subtitle = "Show live notifications for Watch Party joins, downloads, and updates",
            checked = liveAlertsEnabled,
            onCheckedChange = LiveAlertManager::setEnabled,
        )

        Spacer(Modifier.height(Dimens.spacing24))
    }

    PartyPanelDialog(
        visible = showPartyLobby,
        currentMedia = null,
        currentPositionMs = 0L,
        currentPaused = true,
        currentSpeed = 1f,
        currentStream = null,
        onDismiss = { showPartyLobby = false },
    )
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Surface(
        color = Color.White.copy(alpha = 0.04f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(title, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Text(subtitle, color = Color.White.copy(alpha = 0.6f), fontSize = 12.sp)
            }
            Switch(checked = checked, onCheckedChange = onCheckedChange)
        }
    }
}
