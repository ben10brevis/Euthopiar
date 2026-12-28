package com.euthopiar.ui.settings.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.euthopiar.data.notifications.LiveAlertManager
import com.euthopiar.data.party.PartyMedia
import com.euthopiar.data.party.PartyOverlayShape
import com.euthopiar.data.party.PartyRepository
import com.euthopiar.data.party.PartyVideo
import com.euthopiar.data.party.PartyVoice
import com.euthopiar.ui.party.PartyPanelDialog
import com.euthopiar.ui.settings.components.OpenSettingsSectionHeader
import com.euthopiar.ui.settings.components.SettingsScaffold
import com.euthopiar.ui.theme.Dimens
import kotlin.math.abs
import kotlin.math.roundToInt

private val AmoledGlassFill = Color.White.copy(alpha = 0.045f)
private val AmoledGlassBorder = Color.White.copy(alpha = 0.12f)

@Composable
fun WatchPartySettingsPage(
    onBack: () -> Unit,
    onLaunchPartyMedia: (PartyMedia) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val partyState by PartyRepository.state.collectAsStateWithLifecycle()
    val voiceState by PartyVoice.state.collectAsStateWithLifecycle()
    val videoState by PartyVideo.state.collectAsStateWithLifecycle()
    val liveAlertsEnabled by LiveAlertManager.enabled.collectAsStateWithLifecycle()
    var showPartyLobby by remember { mutableStateOf(false) }
    var joinCodeInput by remember { mutableStateOf("") }
    var pendingAutoLaunch by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        PartyRepository.initialize(context)
        PartyVoice.initialize(context)
        PartyVideo.initialize(context)
    }

    LaunchedEffect(partyState.party?.id, pendingAutoLaunch) {
        val party = partyState.party ?: return@LaunchedEffect
        if (pendingAutoLaunch && !party.isHost && !party.joinedFromPlayer && party.media.metaId != "lobby") {
            pendingAutoLaunch = false
            onLaunchPartyMedia(party.media)
        }
    }

    SettingsScaffold(
        title = "Watch Party",
        onBack = onBack,
        modifier = modifier.background(Color.Black),
    ) { _ ->
        val activeParty = partyState.party

        OpenSettingsSectionHeader(title = "Join or Host")
        Spacer(Modifier.height(Dimens.spacing12))

        // AMOLED Black & Glass Card: Join by Code (auto-launches inviter's movie & addon)
        AmoledGlassCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = if (activeParty != null) "Connected • ${activeParty.code}" else "Join Watch Party by Code",
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                )
                Text(
                    text = if (activeParty != null) {
                        "${activeParty.members.size} participant(s) • ${if (activeParty.connected) "Online & Synced" else "Reconnecting..."}"
                    } else {
                        "Joining from Settings automatically opens the inviter's movie/series with the same addon & language (or falls back to a default addon)."
                    },
                    color = Color.White.copy(alpha = 0.65f),
                    fontSize = 12.sp,
                )

                if (activeParty == null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = joinCodeInput,
                            onValueChange = { joinCodeInput = it.uppercase() },
                            placeholder = { Text("Enter room code", fontSize = 12.sp) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                            keyboardActions = KeyboardActions(onGo = {
                                if (joinCodeInput.isNotBlank()) {
                                    pendingAutoLaunch = true
                                    PartyRepository.joinByCode(joinCodeInput, fromPlayer = false)
                                }
                            }),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White,
                                focusedBorderColor = Color(0xFF8B5CF6),
                                unfocusedBorderColor = AmoledGlassBorder,
                                focusedContainerColor = Color.Black.copy(alpha = 0.55f),
                                unfocusedContainerColor = Color.Black.copy(alpha = 0.45f),
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(10.dp))
                        Button(
                            onClick = {
                                pendingAutoLaunch = true
                                PartyRepository.joinByCode(joinCodeInput, fromPlayer = false)
                            },
                            enabled = joinCodeInput.isNotBlank() && !partyState.busy,
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF8B5CF6)),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.height(52.dp),
                        ) {
                            Text("Join")
                        }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = { showPartyLobby = true },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF8B5CF6)),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text("Open Room")
                        }
                        if (!activeParty.isHost && activeParty.media.metaId != "lobby") {
                            OutlinedButton(
                                onClick = { onLaunchPartyMedia(activeParty.media) },
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Text("Play Hosted Media", color = Color.White)
                            }
                        }
                    }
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
        OpenSettingsSectionHeader(title = "Voice & Video Overlay")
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
            title = "Show Your Camera on Screen",
            subtitle = "Display your nested self-camera inset inside the call overlay",
            checked = videoState.showSelfOnScreen,
            onCheckedChange = PartyVideo::setShowSelfOnScreen,
        )
        SettingsToggleRow(
            title = "Fade When Not Touching",
            subtitle = "Automatically fade the video overlay when idle",
            checked = videoState.idleFadeEnabled,
            onCheckedChange = PartyVideo::setIdleFadeEnabled,
        )

        if (videoState.idleFadeEnabled) {
            AmoledGlassCard(modifier = Modifier.padding(vertical = 4.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Idle Opacity Strength", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        Text("${(videoState.idleOpacity * 100).roundToInt()}%", color = Color(0xFFA78BFA), fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                    }
                    Slider(
                        value = videoState.idleOpacity,
                        onValueChange = PartyVideo::setIdleOpacity,
                        valueRange = 0.10f..1.0f,
                    )
                }
            }
        }

        AmoledGlassCard(modifier = Modifier.padding(vertical = 4.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Overlay Size", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Text("${(videoState.overlayScale * 100).roundToInt()}%", color = Color(0xFFA78BFA), fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                }
                Slider(
                    value = videoState.overlayScale,
                    onValueChange = PartyVideo::setOverlayScale,
                    valueRange = 0.30f..1.80f,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf("Tiny" to 0.35f, "Small" to 0.65f, "Med" to 1.0f, "Large" to 1.45f).forEach { (label, s) ->
                        AmoledChip(
                            label = label,
                            selected = abs(videoState.overlayScale - s) < 0.08f,
                            onClick = { PartyVideo.setOverlayScale(s) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        AmoledGlassCard(modifier = Modifier.padding(vertical = 4.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Overlay Shape", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(
                        "Portrait" to PartyOverlayShape.PORTRAIT,
                        "Square" to PartyOverlayShape.SQUARE,
                        "Circle" to PartyOverlayShape.CIRCLE,
                        "Wide" to PartyOverlayShape.WIDE,
                    ).forEach { (label, shape) ->
                        AmoledChip(
                            label = label,
                            selected = videoState.overlayShape == shape,
                            onClick = { PartyVideo.setOverlayShape(shape) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(Dimens.spacing16))
        OpenSettingsSectionHeader(title = "Live Alerts")
        Spacer(Modifier.height(Dimens.spacing8))

        SettingsToggleRow(
            title = "Live Alerts Notifications",
            subtitle = "Optimized capsule alerts for Watch Party joins & downloads",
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
private fun AmoledGlassCard(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(AmoledGlassFill)
            .border(1.dp, AmoledGlassBorder, RoundedCornerShape(16.dp))
            .padding(16.dp),
        content = content,
    )
}

@Composable
private fun AmoledChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) Color(0xFF8B5CF6).copy(alpha = 0.28f) else Color.Black.copy(alpha = 0.45f))
            .border(
                1.dp,
                if (selected) Color(0xFF8B5CF6) else AmoledGlassBorder,
                RoundedCornerShape(10.dp),
            )
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) Color.White else Color.White.copy(alpha = 0.72f),
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        )
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(AmoledGlassFill)
            .border(1.dp, AmoledGlassBorder, RoundedCornerShape(14.dp)),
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
