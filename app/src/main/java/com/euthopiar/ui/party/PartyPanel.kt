package com.euthopiar.ui.party

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.euthopiar.data.party.*
import kotlin.math.roundToInt

private enum class PartyPanelTab {
    ROOM,
    CHAT,
    VIEW,
}

private val QUICK_EMOJIS = listOf("😂", "🔥", "❤️", "😮", "👏", "😭", "🎉", "🍿")

/**
 * Right-side sliding Watch Party panel for the media player (matches PlayerSidePanel).
 */
@Composable
fun PartySidePanel(
    visible: Boolean,
    currentMedia: PartyMedia?,
    currentPositionMs: Long,
    currentPaused: Boolean,
    currentSpeed: Float,
    currentStream: PartyStream?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val partyState by PartyRepository.state.collectAsStateWithLifecycle()
    val voiceState by PartyVoice.state.collectAsStateWithLifecycle()
    val videoState by PartyVideo.state.collectAsStateWithLifecycle()
    val chatState by PartyChat.state.collectAsStateWithLifecycle()

    val mediaPermissionsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true || PartyVoice.hasPermission()
        val camGranted = results[Manifest.permission.CAMERA] == true || PartyVideo.hasPermission()
        PartyVoice.onPermissionResult(micGranted)
        PartyVideo.onPermissionResult(camGranted)
        if (micGranted) PartyVoice.enableByDefault()
        if (camGranted) PartyVideo.enableByDefault()
    }

    LaunchedEffect(visible, partyState.party?.id, videoState.supported) {
        if (!visible) return@LaunchedEffect
        PartyRepository.initialize(context)
        if (partyState.party != null) {
            val missing = buildList {
                if (!PartyVoice.hasPermission()) add(Manifest.permission.RECORD_AUDIO)
                if (videoState.supported && !PartyVideo.hasPermission()) add(Manifest.permission.CAMERA)
            }
            if (missing.isNotEmpty()) {
                mediaPermissionsLauncher.launch(missing.toTypedArray())
            } else {
                PartyVoice.enableByDefault()
                if (videoState.supported) PartyVideo.enableByDefault()
            }
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.35f))
                    .clickable(onClick = onDismiss),
            )
        }

        AnimatedVisibility(
            visible = visible,
            enter = slideInHorizontally(initialOffsetX = { it }) + fadeIn(),
            exit = slideOutHorizontally(targetOffsetX = { it }) + fadeOut(),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(vertical = 14.dp, horizontal = 12.dp),
        ) {
            Surface(
                modifier = Modifier
                    .widthIn(min = 310.dp, max = 380.dp)
                    .fillMaxHeight()
                    .imePadding()
                    .clickable(enabled = false) {},
                shape = RoundedCornerShape(22.dp),
                color = Color(0xFF05070B).copy(alpha = 0.94f),
                tonalElevation = 8.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(22.dp))
                        .padding(16.dp),
                ) {
                    val activeParty = partyState.party
                    if (activeParty == null) {
                        PartyLobbyContent(
                            partyState = partyState,
                            currentMedia = currentMedia,
                            currentPositionMs = currentPositionMs,
                            currentPaused = currentPaused,
                            currentSpeed = currentSpeed,
                            currentStream = currentStream,
                            fromPlayer = true,
                            onDismiss = onDismiss,
                        )
                    } else {
                        PartyActiveRoomContent(
                            party = activeParty,
                            voiceState = voiceState,
                            videoState = videoState,
                            chatState = chatState,
                            onRequestMediaPermissions = {
                                val perms = buildList {
                                    add(Manifest.permission.RECORD_AUDIO)
                                    if (videoState.supported) add(Manifest.permission.CAMERA)
                                }
                                mediaPermissionsLauncher.launch(perms.toTypedArray())
                            },
                            onDismiss = onDismiss,
                        )
                    }
                }
            }
        }
    }
}

/**
 * AMOLED Black & Glass Watch Party modal dialog for Settings.
 */
@Composable
fun PartyPanelDialog(
    visible: Boolean,
    currentMedia: PartyMedia?,
    currentPositionMs: Long,
    currentPaused: Boolean,
    currentSpeed: Float,
    currentStream: PartyStream?,
    onDismiss: () -> Unit,
) {
    if (!visible) return

    val context = LocalContext.current
    val partyState by PartyRepository.state.collectAsStateWithLifecycle()
    val voiceState by PartyVoice.state.collectAsStateWithLifecycle()
    val videoState by PartyVideo.state.collectAsStateWithLifecycle()
    val chatState by PartyChat.state.collectAsStateWithLifecycle()

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> PartyVoice.onPermissionResult(granted) }

    val camPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> PartyVideo.onPermissionResult(granted) }

    val mediaPermissionsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true || PartyVoice.hasPermission()
        val camGranted = results[Manifest.permission.CAMERA] == true || PartyVideo.hasPermission()
        PartyVoice.onPermissionResult(micGranted)
        PartyVideo.onPermissionResult(camGranted)
        if (micGranted) PartyVoice.enableByDefault()
        if (camGranted) PartyVideo.enableByDefault()
    }

    DisposableEffect(context) {
        PartyRepository.initialize(context)
        val installedVoiceRequester = !PartyVoice.hasPermissionRequester()
        val installedVideoRequester = !PartyVideo.hasPermissionRequester()
        PartyVoice.initialize(
            context,
            if (installedVoiceRequester) ({ micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) }) else null,
        )
        PartyVideo.initialize(
            context,
            if (installedVideoRequester) ({ camPermissionLauncher.launch(Manifest.permission.CAMERA) }) else null,
        )
        onDispose {
            if (installedVoiceRequester) PartyVoice.setPermissionRequester(null)
            if (installedVideoRequester) PartyVideo.setPermissionRequester(null)
            PartyChat.setChatOpen(false)
        }
    }

    LaunchedEffect(partyState.party?.id, videoState.supported) {
        if (partyState.party == null) return@LaunchedEffect
        val missing = buildList {
            if (!PartyVoice.hasPermission()) add(Manifest.permission.RECORD_AUDIO)
            if (videoState.supported && !PartyVideo.hasPermission()) add(Manifest.permission.CAMERA)
        }
        if (missing.isNotEmpty()) {
            mediaPermissionsLauncher.launch(missing.toTypedArray())
        } else {
            PartyVoice.enableByDefault()
            if (videoState.supported) PartyVideo.enableByDefault()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.72f))
                .clickable(onClick = onDismiss)
                .padding(horizontal = 20.dp, vertical = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = Modifier
                    .widthIn(max = 520.dp)
                    .fillMaxWidth()
                    .heightIn(max = 640.dp)
                    .clickable(enabled = false) {},
                shape = RoundedCornerShape(24.dp),
                color = Color(0xFF05070B).copy(alpha = 0.97f),
                tonalElevation = 8.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(24.dp))
                        .padding(20.dp),
                ) {
                    val activeParty = partyState.party
                    if (activeParty == null) {
                        PartyLobbyContent(
                            partyState = partyState,
                            currentMedia = currentMedia,
                            currentPositionMs = currentPositionMs,
                            currentPaused = currentPaused,
                            currentSpeed = currentSpeed,
                            currentStream = currentStream,
                            fromPlayer = false,
                            onDismiss = onDismiss,
                        )
                    } else {
                        PartyActiveRoomContent(
                            party = activeParty,
                            voiceState = voiceState,
                            videoState = videoState,
                            chatState = chatState,
                            onRequestMediaPermissions = {
                                val perms = buildList {
                                    add(Manifest.permission.RECORD_AUDIO)
                                    if (videoState.supported) add(Manifest.permission.CAMERA)
                                }
                                mediaPermissionsLauncher.launch(perms.toTypedArray())
                            },
                            onDismiss = onDismiss,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PartyLobbyContent(
    partyState: PartyUiState,
    currentMedia: PartyMedia?,
    currentPositionMs: Long,
    currentPaused: Boolean,
    currentSpeed: Float,
    currentStream: PartyStream?,
    fromPlayer: Boolean,
    onDismiss: () -> Unit,
) {
    var codeInput by remember { mutableStateOf("") }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
            Icon(
                imageVector = Icons.Rounded.Groups,
                contentDescription = null,
                tint = Color(0xFF8B5CF6),
                modifier = Modifier.size(24.dp),
            )
            Spacer(Modifier.width(10.dp))
            Column {
                Text(
                    text = "Watch Party",
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = if (fromPlayer) "Equal playback sync, voice, video & chat" else "Auto-plays inviter's movie & addon",
                    color = Color.White.copy(alpha = 0.65f),
                    fontSize = 11.sp,
                )
            }
        }
        IconButton(onClick = onDismiss) {
            Icon(Icons.Rounded.Close, contentDescription = "Close", tint = Color.White.copy(alpha = 0.7f))
        }
    }

    Spacer(Modifier.height(14.dp))

    val err = partyState.error
    if (err != null) {
        val errorText = when (err) {
            PartyError.InvalidCode -> "Invalid room code."
            PartyError.RoomNotFound -> "Room not found."
            PartyError.RoomFull -> "This Watch Party room is full."
            PartyError.ConnectionFailed -> "Could not connect to the Watch Party server."
            PartyError.RemovedByHost -> "You were removed from the room by the host."
            PartyError.RoomEnded -> "The host ended the Watch Party."
            is PartyError.Custom -> err.message
        }
        Surface(
            color = Color(0xFFEF4444).copy(alpha = 0.18f),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = errorText,
                color = Color(0xFFFCA5A5),
                fontSize = 12.sp,
                modifier = Modifier.padding(12.dp),
            )
        }
        Spacer(Modifier.height(12.dp))
    }

    Button(
        onClick = {
            val media = currentMedia ?: PartyMedia(
                type = "movie",
                metaId = "lobby",
                metaType = "movie",
                title = "Watch Party",
            )
            PartyRepository.createRoom(
                media = media,
                initialPlayback = PartyPlayback(
                    seq = 1L,
                    paused = currentPaused,
                    positionMs = currentPositionMs,
                    rate = currentSpeed,
                    at = PartyRepository.nowMs(),
                    mediaKey = media.key,
                ),
                initialStream = currentStream,
            )
        },
        enabled = !partyState.busy,
        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF8B5CF6)),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(46.dp),
    ) {
        if (partyState.busy) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
        } else {
            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = if (currentMedia != null) "Host (${currentMedia.title})" else "Create Watch Party",
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            fontWeight = FontWeight.SemiBold,
        )
    }

    Spacer(Modifier.height(14.dp))
    HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
    Spacer(Modifier.height(14.dp))

    Text(
        text = "Join by Room Code",
        color = Color.White.copy(alpha = 0.85f),
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
    )
    Spacer(Modifier.height(8.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = codeInput,
            onValueChange = { codeInput = it.uppercase() },
            placeholder = { Text("Enter code", fontSize = 12.sp) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = {
                if (codeInput.isNotBlank()) PartyRepository.joinByCode(codeInput, fromPlayer = fromPlayer)
            }),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = Color.White,
                unfocusedTextColor = Color.White,
                focusedBorderColor = Color(0xFF8B5CF6),
                unfocusedBorderColor = Color.White.copy(alpha = 0.2f),
            ),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        Button(
            onClick = { PartyRepository.joinByCode(codeInput, fromPlayer = fromPlayer) },
            enabled = codeInput.isNotBlank() && !partyState.busy,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB)),
            modifier = Modifier.height(52.dp),
        ) {
            Text("Join")
        }
    }
}

@Composable
private fun ColumnScope.PartyActiveRoomContent(
    party: ActiveParty,
    voiceState: PartyVoiceUiState,
    videoState: PartyVideoUiState,
    chatState: PartyChatUiState,
    onRequestMediaPermissions: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var activeTab by remember { mutableStateOf(if (chatState.isChatOpen) PartyPanelTab.CHAT else PartyPanelTab.ROOM) }
    var chatDraft by remember { mutableStateOf("") }

    LaunchedEffect(activeTab) {
        PartyChat.setChatOpen(activeTab == PartyPanelTab.CHAT)
    }

    // Compact Header: Code + Copy on left, small Mic/Cam/Sound + Close icons on right
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (party.connected) Color(0xFF22C55E) else Color(0xFFF59E0B)),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = party.code,
                color = Color.White,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                maxLines = 1,
            )
            Spacer(Modifier.width(4.dp))
            IconButton(
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("Watch Party Code", party.code))
                },
                modifier = Modifier.size(26.dp),
            ) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy Code", tint = Color.White.copy(alpha = 0.7f), modifier = Modifier.size(14.dp))
            }
            Spacer(Modifier.width(4.dp))
            Text(
                text = "${party.members.size}•${if (party.connected) "Sync" else "..."}",
                color = Color.White.copy(alpha = 0.55f),
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // Small Mic, Cam, Sound + Close icons at very top-right
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            PartyTopIconButton(
                icon = if (voiceState.micEnabled) Icons.Rounded.Mic else Icons.Rounded.MicOff,
                contentDescription = if (voiceState.micEnabled) "Mic On" else "Mic Off",
                active = voiceState.micEnabled,
                activeColor = Color(0xFF22C55E),
                onClick = { PartyVoice.toggleMic() },
            )
            if (videoState.supported) {
                PartyTopIconButton(
                    icon = if (videoState.camEnabled) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff,
                    contentDescription = if (videoState.camEnabled) "Cam On" else "Cam Off",
                    active = videoState.camEnabled,
                    activeColor = Color(0xFF8B5CF6),
                    onClick = { PartyVideo.toggleCamera() },
                )
            }
            PartyTopIconButton(
                icon = if (voiceState.speakerEnabled) Icons.AutoMirrored.Rounded.VolumeUp else Icons.AutoMirrored.Rounded.VolumeOff,
                contentDescription = if (voiceState.speakerEnabled) "Sound On" else "Sound Muted",
                active = voiceState.speakerEnabled,
                activeColor = Color(0xFF3B82F6),
                onClick = { PartyVoice.toggleSpeaker() },
            )
            IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                Icon(Icons.Rounded.Close, contentDescription = "Close", tint = Color.White.copy(alpha = 0.75f), modifier = Modifier.size(16.dp))
            }
        }
    }

    Spacer(Modifier.height(8.dp))

    // Segmented Main Preferences Switcher (Room | Chat | View)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = 0.06f))
            .border(1.dp, Color.White.copy(alpha = 0.1f), RoundedCornerShape(10.dp))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        PartySegmentButton(
            label = "Room",
            selected = activeTab == PartyPanelTab.ROOM,
            onClick = { activeTab = PartyPanelTab.ROOM },
            modifier = Modifier.weight(1f),
        )
        PartySegmentButton(
            label = if (chatState.unreadCount > 0) "Chat (${chatState.unreadCount})" else "Chat",
            selected = activeTab == PartyPanelTab.CHAT,
            onClick = { activeTab = PartyPanelTab.CHAT },
            modifier = Modifier.weight(1f),
        )
        PartySegmentButton(
            label = "View",
            selected = activeTab == PartyPanelTab.VIEW,
            onClick = { activeTab = PartyPanelTab.VIEW },
            modifier = Modifier.weight(1f),
        )
    }

    Spacer(Modifier.height(10.dp))

    if (voiceState.permissionDenied || (videoState.supported && videoState.permissionDenied)) {
        Surface(
            color = Color(0xFFF59E0B).copy(alpha = 0.16f),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onRequestMediaPermissions),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Mic or Camera permission denied. Tap to allow.",
                    color = Color(0xFFFDE68A),
                    fontSize = 11.sp,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Allow",
                    color = Color(0xFFFBBF24),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
    }

    when (activeTab) {
        PartyPanelTab.ROOM -> {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (party.isHost) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White.copy(alpha = 0.05f))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Host-Only Controls", color = Color.White, fontSize = 12.sp)
                        Switch(checked = party.hostOnly, onCheckedChange = PartyRepository::setHostOnly)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White.copy(alpha = 0.05f))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Share Stream Link", color = Color.White, fontSize = 12.sp)
                        Switch(checked = party.sharing, onCheckedChange = PartyRepository::setSharing)
                    }
                } else if (party.joinedFromPlayer) {
                    Surface(
                        color = Color(0xFF22C55E).copy(alpha = 0.14f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = if (party.canControl) "Equal Playback Sync Active" else "Synced to Host Playback",
                            color = Color(0xFF86EFAC),
                            fontSize = 11.sp,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }

                party.members.forEach { member ->
                    val isSpeaking = member.id in voiceState.speakingMemberIds
                    val presence = party.presence[member.id]
                    val isMemberHost = member.id == party.hostMemberId
                    val isOnline = member.id == party.memberId || presence != null
                    val statusLabel = buildString {
                        if (isMemberHost) append("Host • ")
                        when {
                            presence != null -> append(presence.status.name)
                            member.id == party.memberId -> append("Online")
                            party.connected -> append("Connecting...")
                            else -> append("Offline")
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White.copy(alpha = 0.05f))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF8B5CF6).copy(alpha = 0.35f))
                                .then(
                                    if (isSpeaking) Modifier.border(2.dp, Color(0xFF22C55E), CircleShape)
                                    else Modifier,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = member.displayName.take(1).uppercase(),
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = buildString {
                                    append(member.displayName)
                                    if (member.id == party.memberId) append(" (You)")
                                },
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(
                                            when {
                                                isOnline -> Color(0xFF22C55E)
                                                party.connected -> Color(0xFFF59E0B)
                                                else -> Color(0xFFEF4444)
                                            },
                                        ),
                                )
                                Spacer(Modifier.width(5.dp))
                                Text(statusLabel, color = Color.White.copy(alpha = 0.65f), fontSize = 11.sp)
                            }
                        }
                        if (party.isHost && !isMemberHost) {
                            IconButton(onClick = { PartyRepository.removeMember(member.id) }) {
                                Icon(Icons.Rounded.PersonRemove, contentDescription = "Remove", tint = Color(0xFFF87171), modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Button(
                    onClick = {
                        if (party.isHost) PartyRepository.end() else PartyRepository.leave()
                        onDismiss()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (party.isHost) "End Watch Party" else "Leave Watch Party")
                }
            }
        }

        PartyPanelTab.CHAT -> {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                val listState = rememberLazyListState()
                LaunchedEffect(chatState.messages.size) {
                    if (chatState.messages.isNotEmpty()) {
                        listState.animateScrollToItem(chatState.messages.lastIndex)
                    }
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = 0.35f))
                        .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(12.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(chatState.messages, key = { it.id }) { msg ->
                        Column {
                            Text(
                                text = msg.displayName,
                                color = Color(0xFFA78BFA),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = msg.body,
                                color = Color.White,
                                fontSize = 13.sp,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                // Quick Emoji Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color.White.copy(alpha = 0.05f))
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    QUICK_EMOJIS.forEach { emoji ->
                        Text(
                            text = emoji,
                            fontSize = 16.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { chatDraft += emoji }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = chatDraft,
                        onValueChange = { chatDraft = it },
                        placeholder = { Text("Message room...", fontSize = 12.sp) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = {
                            if (chatDraft.isNotBlank()) {
                                PartyChat.send(chatDraft)
                                chatDraft = ""
                            }
                        }),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = Color(0xFF8B5CF6),
                            unfocusedBorderColor = Color.White.copy(alpha = 0.2f),
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(6.dp))
                    IconButton(
                        onClick = {
                            if (chatDraft.isNotBlank()) {
                                PartyChat.send(chatDraft)
                                chatDraft = ""
                            }
                        },
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "Send", tint = Color(0xFF8B5CF6))
                    }
                }
            }
        }

        PartyPanelTab.VIEW -> {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Size slider + presets
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White.copy(alpha = 0.05f))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Overlay Size", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Text("${(videoState.overlayScale * 100).roundToInt()}%", color = Color(0xFFA78BFA), fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    }
                    Slider(
                        value = videoState.overlayScale,
                        onValueChange = PartyVideo::setOverlayScale,
                        valueRange = 0.30f..1.80f,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf("Tiny" to 0.35f, "Small" to 0.65f, "Med" to 1.0f, "Large" to 1.45f).forEach { (label, s) ->
                            PartySegmentButton(
                                label = label,
                                selected = kotlin.math.abs(videoState.overlayScale - s) < 0.08f,
                                onClick = { PartyVideo.setOverlayScale(s) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                // Shape selector
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White.copy(alpha = 0.05f))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Overlay Shape", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            "Portrait" to PartyOverlayShape.PORTRAIT,
                            "Square" to PartyOverlayShape.SQUARE,
                            "Circle" to PartyOverlayShape.CIRCLE,
                            "Wide" to PartyOverlayShape.WIDE,
                        ).forEach { (label, shape) ->
                            PartySegmentButton(
                                label = label,
                                selected = videoState.overlayShape == shape,
                                onClick = { PartyVideo.setOverlayShape(shape) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                // Show self & Idle fade + Opacity strength
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White.copy(alpha = 0.05f))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Show Your Camera", color = Color.White, fontSize = 12.sp)
                        Switch(checked = videoState.showSelfOnScreen, onCheckedChange = PartyVideo::setShowSelfOnScreen)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Fade When Not Touching", color = Color.White, fontSize = 12.sp)
                        Switch(checked = videoState.idleFadeEnabled, onCheckedChange = PartyVideo::setIdleFadeEnabled)
                    }
                    if (videoState.idleFadeEnabled) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Idle Opacity", color = Color.White.copy(alpha = 0.7f), fontSize = 11.sp)
                            Text("${(videoState.idleOpacity * 100).roundToInt()}%", color = Color(0xFFA78BFA), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        }
                        Slider(
                            value = videoState.idleOpacity,
                            onValueChange = PartyVideo::setIdleOpacity,
                            valueRange = 0.10f..1.0f,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PartyTopIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    active: Boolean,
    activeColor: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(CircleShape)
            .background(if (active) activeColor.copy(alpha = 0.24f) else Color.White.copy(alpha = 0.08f))
            .border(
                1.dp,
                if (active) activeColor.copy(alpha = 0.7f) else Color.White.copy(alpha = 0.14f),
                CircleShape,
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (active) activeColor else Color.White.copy(alpha = 0.7f),
            modifier = Modifier.size(15.dp),
        )
    }
}

@Composable
private fun PartySegmentButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) Color(0xFF8B5CF6).copy(alpha = 0.32f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) Color.White else Color.White.copy(alpha = 0.68f),
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PartyToolChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    activeColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = if (active) activeColor.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.07f),
        shape = RoundedCornerShape(12.dp),
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .border(
                1.dp,
                if (active) activeColor.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.1f),
                RoundedCornerShape(12.dp),
            ),
    ) {
        Column(
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (active) activeColor else Color.White.copy(alpha = 0.75f),
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = label,
                color = Color.White,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
