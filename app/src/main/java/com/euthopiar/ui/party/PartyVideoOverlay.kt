package com.euthopiar.ui.party

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.euthopiar.data.party.PartyOverlayShape
import com.euthopiar.data.party.PartyRepository
import com.euthopiar.data.party.PartyVideo
import com.euthopiar.data.party.PartyVoice
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * Unified WhatsApp-style floating Watch Party video call overlay.
 * Supports dragging anywhere (including 90% off-screen edge tucking),
 * two-finger pinch-to-resize, 4 shapes, tap-to-swap PiP inset, inline mic/cam,
 * and automatic idle fade-out with configurable opacity strength.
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
    val hasAnyRemoteMember = party.members.any { it.id != party.memberId }
    if (!showSelf && remoteEntries.isEmpty() && !(videoState.camEnabled || hasAnyRemoteMember)) return

    var swapped by remember { mutableStateOf(false) }
    var lastTouchedMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var isIdle by remember { mutableStateOf(false) }

    LaunchedEffect(lastTouchedMs, videoState.idleFadeEnabled, controlsVisible) {
        if (!videoState.idleFadeEnabled) {
            isIdle = false
            return@LaunchedEffect
        }
        isIdle = false
        delay(2_200L)
        if (!controlsVisible) {
            isIdle = true
        }
    }

    val targetAlpha = if (videoState.idleFadeEnabled && isIdle && !controlsVisible) {
        videoState.idleOpacity.coerceIn(0.10f, 1.0f)
    } else {
        1.0f
    }
    val overlayAlpha by animateFloatAsState(
        targetValue = targetAlpha,
        animationSpec = tween(durationMillis = 280),
        label = "party_overlay_idle_fade",
    )

    val remotePrimary = remoteEntries.firstOrNull()
    val remoteMember = remotePrimary?.let { entry -> party.members.firstOrNull { it.id == entry.key } }
        ?: party.members.firstOrNull { it.id != party.memberId }
    val remoteName = remoteMember?.displayName ?: "Guest"
    val remoteBitmap: ImageBitmap? = remotePrimary?.value
    val selfBitmap: ImageBitmap? = if (videoState.camEnabled) videoState.selfFrame else null

    val effectiveSwapped = swapped && showSelf && remoteBitmap != null
    val mainBitmap = if (effectiveSwapped) selfBitmap else (remoteBitmap ?: if (showSelf) selfBitmap else null)
    val mainName = if (effectiveSwapped) "You" else if (remoteMember != null) remoteName else "You"
    val mainSpeaking = if (effectiveSwapped) {
        party.memberId in voiceState.speakingMemberIds
    } else {
        (remoteMember?.id ?: party.memberId) in voiceState.speakingMemberIds
    }

    val insetBitmap = if (effectiveSwapped) remoteBitmap else if (remoteBitmap != null && showSelf) selfBitmap else null
    val insetLabel = if (effectiveSwapped) remoteName else "You"

    val baseWidthDp = when (videoState.overlayShape) {
        PartyOverlayShape.PORTRAIT -> 136.dp
        PartyOverlayShape.SQUARE -> 148.dp
        PartyOverlayShape.CIRCLE -> 148.dp
        PartyOverlayShape.WIDE -> 196.dp
    }
    val baseHeightDp = when (videoState.overlayShape) {
        PartyOverlayShape.PORTRAIT -> 182.dp
        PartyOverlayShape.SQUARE -> 148.dp
        PartyOverlayShape.CIRCLE -> 148.dp
        PartyOverlayShape.WIDE -> 124.dp
    }
    val scale = videoState.overlayScale.coerceIn(0.30f, 1.80f)
    val cardWidth = baseWidthDp * scale
    val cardHeight = baseHeightDp * scale
    val cardShape = if (videoState.overlayShape == PartyOverlayShape.CIRCLE) {
        CircleShape
    } else {
        RoundedCornerShape((18f * scale).coerceIn(10f, 26f).dp)
    }

    val density = LocalDensity.current

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val maxW = with(density) { maxWidth.toPx() }
        val maxH = with(density) { maxHeight.toPx() }
        val cardW = with(density) { cardWidth.toPx() }
        val cardH = with(density) { cardHeight.toPx() }
        val defaultX = (maxW - cardW - with(density) { 16.dp.toPx() }).coerceAtLeast(0f)
        val defaultY = with(density) { 76.dp.toPx() }

        var offsetX by remember(party.id) { mutableFloatStateOf(defaultX) }
        var offsetY by remember(party.id) { mutableFloatStateOf(defaultY) }

        // Allow 90% off-screen edge tucking (10% always visible to pull back)
        val minPeekX = (cardW * 0.10f).coerceAtLeast(with(density) { 18.dp.toPx() })
        val minPeekY = (cardH * 0.10f).coerceAtLeast(with(density) { 18.dp.toPx() })
        val clampedX = offsetX.coerceIn(-(cardW - minPeekX), (maxW - minPeekX).coerceAtLeast(0f))
        val clampedY = offsetY.coerceIn(-(cardH - minPeekY), (maxH - minPeekY).coerceAtLeast(0f))

        Box(
            modifier = Modifier
                .offset { IntOffset(clampedX.roundToInt(), clampedY.roundToInt()) }
                .size(width = cardWidth, height = cardHeight)
                .alpha(overlayAlpha)
                .clip(cardShape)
                .background(Color(0xFF0E1118))
                .border(
                    width = if (mainSpeaking) 2.dp else 1.dp,
                    color = if (mainSpeaking) Color(0xFF22C55E) else Color.White.copy(alpha = 0.25f),
                    shape = cardShape,
                )
                .pointerInput(party.id, maxW, maxH, cardW, cardH) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        lastTouchedMs = System.currentTimeMillis()
                        if (zoom != 1f) {
                            PartyVideo.setOverlayScale(PartyVideo.state.value.overlayScale * zoom)
                        }
                        offsetX = (offsetX + pan.x).coerceIn(-(cardW - minPeekX), (maxW - minPeekX).coerceAtLeast(0f))
                        offsetY = (offsetY + pan.y).coerceIn(-(cardH - minPeekY), (maxH - minPeekY).coerceAtLeast(0f))
                    }
                }
                .pointerInput(party.id) {
                    detectDragGestures(
                        onDragStart = { lastTouchedMs = System.currentTimeMillis() },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            lastTouchedMs = System.currentTimeMillis()
                            offsetX = (offsetX + dragAmount.x).coerceIn(-(cardW - minPeekX), (maxW - minPeekX).coerceAtLeast(0f))
                            offsetY = (offsetY + dragAmount.y).coerceIn(-(cardH - minPeekY), (maxH - minPeekY).coerceAtLeast(0f))
                        },
                    )
                }
                .clickable {
                    lastTouchedMs = System.currentTimeMillis()
                    onOpenPartyPanel()
                },
        ) {
            if (mainBitmap != null) {
                Image(
                    bitmap = mainBitmap,
                    contentDescription = mainName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.linearGradient(
                                listOf(Color(0xFF312E81), Color(0xFF1E1B4B)),
                            ),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(
                            modifier = Modifier
                                .size((36f * scale).coerceIn(18f, 52f).dp)
                                .clip(CircleShape)
                                .background(Color.White.copy(alpha = 0.2f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = mainName.take(2).uppercase(),
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = (13f * scale).coerceIn(8f, 18f).sp,
                            )
                        }
                        if (scale >= 0.55f) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = mainName,
                                color = Color.White,
                                fontSize = (11f * scale).coerceIn(8f, 14f).sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            // Nested WhatsApp-style PiP self-camera inset
            if (insetBitmap != null && scale >= 0.50f) {
                val insetW = (cardWidth * 0.34f).coerceIn(28.dp, 64.dp)
                val insetH = if (videoState.overlayShape == PartyOverlayShape.CIRCLE) insetW else (insetW * 1.32f)
                val insetShape = if (videoState.overlayShape == PartyOverlayShape.CIRCLE) CircleShape else RoundedCornerShape(10.dp)
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding((6f * scale).coerceIn(3f, 10f).dp)
                        .size(width = insetW, height = insetH)
                        .clip(insetShape)
                        .border(1.dp, Color.White.copy(alpha = 0.45f), insetShape)
                        .clickable {
                            lastTouchedMs = System.currentTimeMillis()
                            swapped = !swapped
                        },
                ) {
                    Image(
                        bitmap = insetBitmap,
                        contentDescription = insetLabel,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }

            // Compact bottom bar with participant name & inline Mic/Cam toggles
            if (scale >= 0.55f) {
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f)),
                            ),
                        )
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = mainName,
                        color = Color.White,
                        fontSize = (10f * scale).coerceIn(8f, 13f).sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(if (voiceState.micEnabled) Color(0xFF22C55E) else Color(0xFF3F3F46))
                                .clickable {
                                    lastTouchedMs = System.currentTimeMillis()
                                    PartyVoice.toggleMic()
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (voiceState.micEnabled) Icons.Rounded.Mic else Icons.Rounded.MicOff,
                                contentDescription = "Toggle Mic",
                                tint = Color.White,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                        if (videoState.supported) {
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .clip(CircleShape)
                                    .background(if (videoState.camEnabled) Color(0xFF8B5CF6) else Color(0xFF3F3F46))
                                    .clickable {
                                        lastTouchedMs = System.currentTimeMillis()
                                        PartyVideo.toggleCamera()
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = if (videoState.camEnabled) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff,
                                    contentDescription = "Toggle Camera",
                                    tint = Color.White,
                                    modifier = Modifier.size(13.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
