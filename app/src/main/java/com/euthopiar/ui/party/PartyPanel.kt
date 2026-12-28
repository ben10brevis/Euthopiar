package com.euthopiar.ui.party

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
    ) { granted ->
        PartyVoice.onPermissionResult(granted)
    }

    val camPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        PartyVideo.onPermissionResult(granted)
    }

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
        if (partyState.party == null) {
            PartyRepository.startDiscovery()
        }
        onDispose {
            if (installedVoiceRequester) PartyVoice.setPermissionRequester(null)
            if (installedVideoRequester) PartyVideo.setPermissionRequester(null)
        }
    }

    LaunchedEffect(partyState.party?.id, videoState.supported) {
        val active = partyState.party ?: return@LaunchedEffect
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

    DisposableEffect(Unit) {
        onDispose {
            PartyRepository.stopDiscovery()
            PartyChat.setChatOpen(false)
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.65f))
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
                color = Color(0xFF12151C).copy(alpha = 0.96f),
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
    onDismiss: () -> Unit,
) {
    var codeInput by remember { mutableStateOf("") }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Rounded.Groups,
                contentDescription = null,
                tint = Color(0xFF8B5CF6),
                modifier = Modifier.size(26.dp),
            )
            Spacer(Modifier.width(10.dp))
            Column {
                Text(
                    text = "Watch Party",
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "Synchronized playback, voice, video & chat via NavPlay Server",
                    color = Color.White.copy(alpha = 0.65f),
                    fontSize = 12.sp,
                )
            }
        }
        IconButton(onClick = onDismiss) {
            Icon(Icons.Rounded.Close, contentDescription = "Close", tint = Color.White.copy(alpha = 0.7f))
        }
    }

    Spacer(Modifier.height(16.dp))

    val err = partyState.error
    if (err != null) {
        val errorText = when (err) {
            PartyError.InvalidCode -> "Invalid room code or IP:Port."
            PartyError.RoomNotFound -> "Room not found on the network."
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
            .height(48.dp),
    ) {
        if (partyState.busy) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
        } else {
            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = if (currentMedia != null) "Host Watch Party (${currentMedia.title})" else "Create P2P Watch Party",
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            fontWeight = FontWeight.SemiBold,
        )
    }

    Spacer(Modifier.height(16.dp))
    HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
    Spacer(Modifier.height(16.dp))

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
            placeholder = { Text("Enter room code (e.g. NP4K9M)", fontSize = 12.sp) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = {
                if (codeInput.isNotBlank()) PartyRepository.joinByCode(codeInput)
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
            onClick = { PartyRepository.joinByCode(codeInput) },
            enabled = codeInput.isNotBlank() && !partyState.busy,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB)),
            modifier = Modifier.height(52.dp),
        ) {
            Text("Join")
        }
    }

    Spacer(Modifier.height(8.dp))
}

@Composable
private fun PartyActiveRoomContent(
    party: ActiveParty,
    voiceState: PartyVoiceUiState,
    videoState: PartyVideoUiState,
    chatState: PartyChatUiState,
    onRequestMediaPermissions: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var showChat by remember { mutableStateOf(chatState.isChatOpen) }
    var chatDraft by remember { mutableStateOf("") }

    LaunchedEffect(showChat) {
        PartyChat.setChatOpen(showChat)
    }

    // Header
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (party.connected) Color(0xFF22C55E) else Color(0xFFF59E0B)),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = party.code,
                    color = Color.White,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp,
                )
                Spacer(Modifier.width(6.dp))
                IconButton(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("Watch Party Code", party.code))
                    },
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy Code", tint = Color.White.copy(alpha = 0.7f), modifier = Modifier.size(16.dp))
                }
            }
            if (party.isHost && party.hostAddress.isNotBlank()) {
                Text(
                    text = "Direct: ${party.hostAddress}:${party.port} • ${party.members.size} watching",
                    color = Color.White.copy(alpha = 0.6f),
                    fontSize = 11.sp,
                )
            } else {
                Text(
                    text = "${party.members.size} watching • ${if (party.connected) "Synced" else "Reconnecting..."}",
                    color = Color.White.copy(alpha = 0.6f),
                    fontSize = 11.sp,
                )
            }
        }
        IconButton(onClick = onDismiss) {
            Icon(Icons.Rounded.Close, contentDescription = "Close", tint = Color.White.copy(alpha = 0.7f))
        }
    }

    Spacer(Modifier.height(12.dp))

    // Quick Media / Voice / Video / Chat Toolbar
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PartyToolChip(
            icon = if (voiceState.micEnabled) Icons.Rounded.Mic else Icons.Rounded.MicOff,
            label = if (voiceState.micEnabled) "Mic On" else "Mic Off",
            active = voiceState.micEnabled,
            activeColor = Color(0xFF22C55E),
            onClick = { PartyVoice.toggleMic() },
            modifier = Modifier.weight(1f),
        )
        PartyToolChip(
            icon = if (voiceState.speakerEnabled) Icons.AutoMirrored.Rounded.VolumeUp else Icons.AutoMirrored.Rounded.VolumeOff,
            label = if (voiceState.speakerEnabled) "Audio" else "Muted",
            active = voiceState.speakerEnabled,
            activeColor = Color(0xFF3B82F6),
            onClick = { PartyVoice.toggleSpeaker() },
            modifier = Modifier.weight(1f),
        )
        if (videoState.supported) {
            PartyToolChip(
                icon = if (videoState.camEnabled) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff,
                label = if (videoState.camEnabled) "Cam On" else "Cam Off",
                active = videoState.camEnabled,
                activeColor = Color(0xFF8B5CF6),
                onClick = { PartyVideo.toggleCamera() },
                modifier = Modifier.weight(1f),
            )
        }
        PartyToolChip(
            icon = Icons.Rounded.ChatBubbleOutline,
            label = if (chatState.unreadCount > 0) "Chat (${chatState.unreadCount})" else "Chat",
            active = showChat,
            activeColor = Color(0xFFF59E0B),
            onClick = { showChat = !showChat },
            modifier = Modifier.weight(1f),
        )
    }

    Spacer(Modifier.height(12.dp))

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
        Spacer(Modifier.height(10.dp))
    }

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
            Text("Host-Only Controls", color = Color.White, fontSize = 13.sp)
            Switch(checked = party.hostOnly, onCheckedChange = PartyRepository::setHostOnly)
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color.White.copy(alpha = 0.05f))
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("Share Stream Link", color = Color.White, fontSize = 13.sp)
            Switch(checked = party.sharing, onCheckedChange = PartyRepository::setSharing)
        }
        Spacer(Modifier.height(10.dp))
    }

    AnimatedVisibility(visible = !showChat) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 220.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(party.members, key = { it.id }) { member ->
                val isSpeaking = member.id in voiceState.speakingMemberIds
                val presence = party.presence[member.id]
                val isMemberHost = member.id == party.hostMemberId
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
                            .size(32.dp)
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
                            fontSize = 13.sp,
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
                        )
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
        }
    }

    AnimatedVisibility(visible = showChat) {
        Column(modifier = Modifier.fillMaxWidth()) {
            val listState = rememberLazyListState()
            LaunchedEffect(chatState.messages.size) {
                if (chatState.messages.isNotEmpty()) {
                    listState.animateScrollToItem(chatState.messages.lastIndex)
                }
            }
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(180.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black.copy(alpha = 0.3f))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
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
                Spacer(Modifier.width(8.dp))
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

    Spacer(Modifier.height(14.dp))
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
