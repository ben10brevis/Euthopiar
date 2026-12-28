package com.euthopiar.ui.party

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.euthopiar.data.party.PartyChat
import com.euthopiar.data.party.PartyRepository
import com.euthopiar.data.party.PartyVideo
import com.euthopiar.data.party.PartyVoice

/**
 * Floating participant camera bubbles rendered over the player surface during a Watch Party.
 */
@Composable
fun PartyVideoOverlay(
    controlsVisible: Boolean,
    onOpenPartyPanel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val partyState by PartyRepository.state.collectAsStateWithLifecycle()
    val videoState by PartyVideo.state.collectAsStateWithLifecycle()
    val voiceState by PartyVoice.state.collectAsStateWithLifecycle()

    val party = partyState.party ?: return
    val showSelf = videoState.camEnabled && videoState.showSelfOnScreen && videoState.selfFrame != null
    val remoteEntries = videoState.remoteFrames.entries.toList()
    if (!showSelf && remoteEntries.isEmpty()) return

    val targetAlpha = if (videoState.cinemaAutoFade && !controlsVisible) 0.55f else 1f
    val overlayAlpha by animateFloatAsState(targetValue = targetAlpha, label = "party_video_fade")

    Row(
        modifier = modifier
            .alpha(overlayAlpha)
            .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showSelf) {
            PartyCameraTile(
                bitmap = videoState.selfFrame!!,
                name = "You",
                isSpeaking = party.memberId in voiceState.speakingMemberIds,
                onClick = onOpenPartyPanel,
            )
        }
        remoteEntries.forEach { (memberId, frame) ->
            val name = party.members.firstOrNull { it.id == memberId }?.displayName ?: "Guest"
            PartyCameraTile(
                bitmap = frame,
                name = name,
                isSpeaking = memberId in voiceState.speakingMemberIds,
                onClick = onOpenPartyPanel,
            )
        }
    }
}

@Composable
private fun PartyCameraTile(
    bitmap: ImageBitmap,
    name: String,
    isSpeaking: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(width = 84.dp, height = 108.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black.copy(alpha = 0.6f))
            .border(
                width = if (isSpeaking) 2.dp else 1.dp,
                color = if (isSpeaking) Color(0xFF22C55E) else Color.White.copy(alpha = 0.25f),
                shape = RoundedCornerShape(14.dp),
            )
            .clickable(onClick = onClick),
    ) {
        Image(
            bitmap = bitmap,
            contentDescription = name,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.55f))
                .padding(horizontal = 6.dp, vertical = 3.dp),
        ) {
            Text(
                text = name,
                color = Color.White,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Compact status pill shown in the player HUD when a Watch Party is active.
 */
@Composable
fun PartyStatusPill(
    visible: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val partyState by PartyRepository.state.collectAsStateWithLifecycle()
    val unread by PartyChat.unread.collectAsStateWithLifecycle()
    val party = partyState.party ?: return

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier
                .clip(CircleShape)
                .background(Color(0xFF12151C).copy(alpha = 0.82f))
                .border(1.dp, Color(0xFF8B5CF6).copy(alpha = 0.65f), CircleShape)
                .clickable(onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (party.connected) Color(0xFF22C55E) else Color(0xFFF59E0B)),
            )
            Text(
                text = "${party.members.size} • ${party.code}",
                color = Color.White,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (unread > 0) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(Color(0xFFF59E0B))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = unread.toString(),
                        color = Color.Black,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}
