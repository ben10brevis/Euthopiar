package com.euthopiar.ui.party

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.euthopiar.data.party.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Bridges Euthopiar's PlayerScreen playback state with the P2P [PartyRepository],
 * [PartyVoice], and [PartyVideo] runtime.
 */
@Composable
fun PartyPlayerSyncEffect(
    isPlaying: Boolean,
    isBuffering: Boolean,
    currentPositionMs: Long,
    durationMs: Long,
    playbackSpeed: Float,
    mediaKey: String?,
    onSeekTo: (Long) -> Unit,
    onSetPlaying: (Boolean) -> Unit,
    onSetSpeed: (Float) -> Unit,
    onSelectSharedStream: (PartyStream) -> Unit = {},
    onShowMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val partyState by PartyRepository.state.collectAsStateWithLifecycle()
    val partyPlayback by PartyRepository.playback.collectAsStateWithLifecycle()
    val party = partyState.party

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
        PartyVoice.initialize(context) { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) }
        PartyVideo.initialize(context) { camPermissionLauncher.launch(Manifest.permission.CAMERA) }
        onDispose {
            PartyVoice.setPermissionRequester(null)
            PartyVideo.setPermissionRequester(null)
        }
    }

    val videoState by PartyVideo.state.collectAsStateWithLifecycle()
    LaunchedEffect(party?.id, videoState.supported) {
        if (party == null) return@LaunchedEffect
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

    // Surface party events (join/leave/action) as player notices
    val sharedStream by PartyRepository.sharedStream.collectAsStateWithLifecycle()
    var lastAppliedSharedUrl by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(party?.id, party?.isHost, party?.joinedFromPlayer, sharedStream?.url, sharedStream?.addonName, sharedStream?.language) {
        val currentParty = party ?: return@LaunchedEffect
        val stream = sharedStream ?: return@LaunchedEffect
        if (currentParty.isHost || currentParty.joinedFromPlayer) return@LaunchedEffect
        if (mediaKey != null && stream.mediaKey != mediaKey) return@LaunchedEffect
        val signature = "${stream.url}|${stream.addonName}|${stream.language}"
        if (lastAppliedSharedUrl != signature) {
            lastAppliedSharedUrl = signature
            onSelectSharedStream(stream)
        }
    }

    LaunchedEffect(Unit) {
        PartyRepository.events.collect { event ->
            when (event) {
                is PartyEvent.MemberJoined -> onShowMessage("${event.memberName} joined the Watch Party")
                is PartyEvent.MemberLeft -> onShowMessage("${event.memberName} left the Watch Party")
                is PartyEvent.Action -> {
                    val verb = when (event.action) {
                        PartyAction.Paused -> "paused"
                        PartyAction.Resumed -> "resumed"
                        PartyAction.Seeked -> "seeked"
                        PartyAction.Speed -> "changed playback speed"
                    }
                    onShowMessage("${event.memberName} $verb")
                }
                is PartyEvent.StreamShared -> onShowMessage("Host shared a stream")
                is PartyEvent.HostChanged -> onShowMessage("${event.newHostName} is now host")
                is PartyEvent.Error -> Unit
            }
        }
    }

    // Track last local state to publish host/allowed-guest changes
    var lastPublishedPlaying by remember { mutableStateOf<Boolean?>(null) }
    var lastPublishedSpeed by remember { mutableStateOf<Float?>(null) }
    var isApplyingRemote by remember { mutableStateOf(false) }
    var isNudging by remember { mutableStateOf(false) }

    // Publish play/pause & speed changes when user has control
    LaunchedEffect(party?.id, party?.canControl, isPlaying, playbackSpeed) {
        if (party == null || !party.canControl || isApplyingRemote) {
            lastPublishedPlaying = isPlaying
            lastPublishedSpeed = playbackSpeed
            return@LaunchedEffect
        }
        val prevPlaying = lastPublishedPlaying
        val prevSpeed = lastPublishedSpeed
        if (prevPlaying != null && (prevPlaying != isPlaying || prevSpeed != playbackSpeed)) {
            PartyRepository.publishPlayback(
                paused = !isPlaying,
                positionMs = currentPositionMs,
                rate = playbackSpeed,
            )
        }
        lastPublishedPlaying = isPlaying
        lastPublishedSpeed = playbackSpeed
    }

    // Periodic drift correction loop while in a Watch Party
    LaunchedEffect(party?.id, party?.joinedFromPlayer, partyPlayback?.seq, partyPlayback?.paused, partyPlayback?.at, partyPlayback?.positionMs) {
        val currentParty = party ?: return@LaunchedEffect
        val target = partyPlayback ?: return@LaunchedEffect
        if (!currentParty.joinedFromPlayer && mediaKey != null && target.mediaKey != null && target.mediaKey != mediaKey) return@LaunchedEffect

        while (isActive) {
            val expectedMs = PartySync.expectedPositionMs(target, PartyRepository.nowMs(), durationMs)
            val shouldBePlaying = !target.paused

            if (isPlaying != shouldBePlaying && (!currentParty.isHost || target.memberId != currentParty.memberId)) {
                isApplyingRemote = true
                onSetPlaying(shouldBePlaying)
                isApplyingRemote = false
            }

            when (val corr = PartySync.correction(currentPositionMs, expectedMs, target, isNudging)) {
                is PartyCorrection.InSync -> {
                    if (isNudging) {
                        isNudging = false
                        isApplyingRemote = true
                        onSetSpeed(target.rate)
                        isApplyingRemote = false
                    }
                }
                is PartyCorrection.Nudge -> {
                    isNudging = true
                    isApplyingRemote = true
                    onSetSpeed(corr.rate)
                    isApplyingRemote = false
                }
                is PartyCorrection.Seek -> {
                    isNudging = false
                    isApplyingRemote = true
                    onSeekTo(corr.positionMs)
                    if (playbackSpeed != target.rate) onSetSpeed(target.rate)
                    isApplyingRemote = false
                }
            }
            delay(750L)
        }
    }

    // Presence heartbeat (Buffering / Paused / Online)
    LaunchedEffect(party?.id, isBuffering, isPlaying) {
        if (party == null) return@LaunchedEffect
        val status = when {
            isBuffering -> PartyMemberStatus.Buffering
            !isPlaying -> PartyMemberStatus.Paused
            else -> PartyMemberStatus.Online
        }
        PartyRepository.updatePresence(status)
    }
}
