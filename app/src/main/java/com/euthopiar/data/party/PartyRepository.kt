package com.euthopiar.data.party

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.euthopiar.core.sync.supabase.SupabaseAuthClient
import com.euthopiar.data.notifications.LiveAlertManager
import com.euthopiar.data.preferences.PreferencesRepository
import com.euthopiar.data.profile.ProfileManager
import com.euthopiar.data.profile.getAvatarGlowColor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * Supabase server-backed Watch Party repository (Postgrest RPCs + Realtime channel).
 */
@OptIn(ExperimentalCoroutinesApi::class)
object PartyRepository {
    private val dispatcher = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutex = Mutex()
    private val clock = PartyClock()

    private val _state = MutableStateFlow(PartyUiState())
    val state: StateFlow<PartyUiState> = _state.asStateFlow()

    private val _playback = MutableStateFlow<PartyPlayback?>(null)
    val playback: StateFlow<PartyPlayback?> = _playback.asStateFlow()

    private val _events = MutableSharedFlow<PartyEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<PartyEvent> = _events.asSharedFlow()

    private val _notices = MutableSharedFlow<PartyNotice>(extraBufferCapacity = 8)
    val notices: SharedFlow<PartyNotice> = _notices.asSharedFlow()

    private val _sharedStream = MutableStateFlow<PartyStream?>(null)
    val sharedStream: StateFlow<PartyStream?> = _sharedStream.asStateFlow()

    private val _available = MutableStateFlow(true)
    val available: StateFlow<Boolean> = _available.asStateFlow()

    private var appContext: Context? = null
    private var channel: PartyChannel? = null
    private var heartbeatJob: Job? = null
    private var clockSyncJob: Job? = null
    private var localSeq = 0L

    fun initialize(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        _available.value = PartyApi.isConfigured
    }

    fun startDiscovery() {}
    fun stopDiscovery() {}

    fun nowMs(): Long = clock.nowMs()

    fun clearError() {
        _state.update { it.copy(error = null) }
    }

    fun createRoom(media: PartyMedia, initialPlayback: PartyPlayback? = null, initialStream: PartyStream? = null) {
        scope.launch {
            mutex.withLock {
                tearDownLocked()
                _state.update { it.copy(busy = true, error = null) }
                if (!PartyApi.isConfigured) {
                    _state.update { it.copy(busy = false, error = PartyError.Custom("Supabase server is not configured.")) }
                    return@withLock
                }

                val identity = currentIdentity()
                val token = currentAccessToken()
                syncServerClock(token)

                val snap = runCatching {
                    PartyApi.create(identity, media, initialPlayback, token)
                }.getOrElse { err ->
                    _state.update { it.copy(busy = false, error = PartyError.Custom(err.message ?: "Failed to create room")) }
                    return@withLock
                }

                applySnapshot(snap, isHostOverride = true, joinedFromPlayerOverride = true)
                val shareable = initialStream?.takeIf { isShareableStreamUrl(it.url) }
                _sharedStream.value = shareable
                openChannel(snap.partyId, snap.memberId)
                if (shareable != null) {
                    _state.update { st -> st.copy(party = st.party?.copy(sharing = true)) }
                    broadcastStream(shareable)
                }
            }
        }
    }

    fun joinByCode(rawCode: String, fromPlayer: Boolean = false) {
        val code = PartyCode.normalize(rawCode)
        if (code.length < 3) {
            _state.update { it.copy(error = PartyError.InvalidCode) }
            return
        }
        scope.launch {
            mutex.withLock {
                tearDownLocked()
                _state.update { it.copy(busy = true, error = null) }
                if (!PartyApi.isConfigured) {
                    _state.update { it.copy(busy = false, error = PartyError.Custom("Supabase server is not configured.")) }
                    return@withLock
                }

                val identity = currentIdentity()
                val token = currentAccessToken()
                syncServerClock(token)

                val snap = runCatching {
                    PartyApi.join(code, identity, token)
                }.getOrElse { err ->
                    val msg = err.message.orEmpty().lowercase()
                    val partyErr = when {
                        msg.contains("full") -> PartyError.RoomFull
                        msg.contains("not found") || msg.contains("invalid") -> PartyError.RoomNotFound
                        else -> PartyError.Custom(err.message ?: "Could not join room")
                    }
                    _state.update { it.copy(busy = false, error = partyErr) }
                    return@withLock
                }

                if (!snap.error.isNullOrBlank()) {
                    val partyErr = when {
                        snap.error.contains("full", ignoreCase = true) -> PartyError.RoomFull
                        else -> PartyError.Custom(snap.error)
                    }
                    _state.update { it.copy(busy = false, error = partyErr) }
                    return@withLock
                }

                applySnapshot(snap, joinedFromPlayerOverride = fromPlayer)
                val history = runCatching { PartyApi.listMessages(snap.partyId, identity.deviceId, null, token) }.getOrDefault(emptyList())
                PartyChat.startSession(snap.partyId, snap.memberId, history)
                openChannel(snap.partyId, snap.memberId)
            }
        }
    }

    fun joinDiscovered(room: DiscoveredPartyRoom) {
        joinByCode(room.code)
    }

    suspend fun previewRoom(rawCode: String): PartyPreview? {
        val code = PartyCode.normalize(rawCode)
        if (code.length < 3 || !PartyApi.isConfigured) return null
        return runCatching { PartyApi.preview(code, currentAccessToken()) }.getOrNull()
    }

    fun leave() {
        scope.launch {
            mutex.withLock {
                val party = _state.value.party ?: return@withLock
                val token = currentAccessToken()
                runCatching {
                    if (party.isHost) PartyApi.end(party.id, currentIdentity().deviceId, token)
                    else PartyApi.leave(party.id, currentIdentity().deviceId, token)
                }
                if (party.isHost) {
                    channel?.send("end", buildJsonObject { put("party_id", party.id) })
                } else {
                    channel?.send("leave", buildJsonObject { put("member_id", party.memberId) })
                }
                tearDownLocked()
            }
        }
    }

    fun end() {
        leave()
    }

    fun setHostOnly(hostOnly: Boolean) {
        scope.launch {
            val party = _state.value.party ?: return@launch
            if (!party.isHost) return@launch
            _state.update { it.copy(party = party.copy(hostOnly = hostOnly)) }
            runCatching { PartyApi.setHostOnly(party.id, currentIdentity().deviceId, hostOnly, currentAccessToken()) }
            channel?.send("host_only", buildJsonObject { put("host_only", hostOnly) })
        }
    }

    fun setSharing(sharing: Boolean) {
        scope.launch {
            val party = _state.value.party ?: return@launch
            if (!party.isHost) return@launch
            _state.update { it.copy(party = party.copy(sharing = sharing)) }
            broadcastStream(if (sharing) _sharedStream.value else null)
        }
    }

    fun publishStream(stream: PartyStream?) {
        scope.launch {
            val shareable = stream?.takeIf { isShareableStreamUrl(it.url) }
            _sharedStream.value = shareable
            val party = _state.value.party ?: return@launch
            if (!party.isHost || !party.sharing) return@launch
            broadcastStream(shareable)
            if (shareable != null) {
                runCatching { PartyApi.update(party.id, currentIdentity().deviceId, null, null, currentAccessToken(), stream = shareable) }
            }
        }
    }

    fun removeMember(memberId: String) {
        scope.launch {
            val party = _state.value.party ?: return@launch
            if (!party.isHost || memberId == party.memberId) return@launch
            runCatching {
                val snap = PartyApi.removeMember(party.id, currentIdentity().deviceId, memberId, currentAccessToken())
                applySnapshot(snap)
            }
            channel?.send("kick", buildJsonObject { put("member_id", memberId) })
        }
    }

    fun publishPlayback(paused: Boolean, positionMs: Long, rate: Float, waiting: Boolean = false) {
        scope.launch {
            val party = _state.value.party ?: return@launch
            if (!party.canControl) return@launch
            val nextSeq = maxOf(localSeq + 1L, (_playback.value?.seq ?: 0L) + 1L)
            localSeq = nextSeq
            val nextPlayback = PartyPlayback(
                seq = nextSeq,
                memberId = party.memberId,
                paused = paused,
                positionMs = positionMs.coerceAtLeast(0L),
                rate = rate,
                at = clock.nowMs(),
                mediaKey = party.media.key,
                waiting = waiting,
            )
            _playback.value = nextPlayback
            channel?.send("playback", partyJson.encodeToJsonElement(nextPlayback).jsonObject)
            runCatching { PartyApi.update(party.id, currentIdentity().deviceId, null, nextPlayback, currentAccessToken()) }
        }
    }

    fun publishMedia(media: PartyMedia, stream: PartyStream? = null) {
        scope.launch {
            val party = _state.value.party ?: return@launch
            if (!party.isHost) return@launch
            val shareable = stream?.takeIf { isShareableStreamUrl(it.url) }
            if (shareable != null) _sharedStream.value = shareable
            _state.update { it.copy(party = party.copy(media = media)) }
            runCatching { PartyApi.update(party.id, currentIdentity().deviceId, media, _playback.value, currentAccessToken()) }
            channel?.send("media", partyJson.encodeToJsonElement(media).jsonObject)
            if (party.sharing) broadcastStream(_sharedStream.value)
        }
    }

    fun updatePresence(status: PartyMemberStatus, gapMs: Long = 0L) {
        scope.launch {
            val party = _state.value.party ?: return@launch
            val presence = PartyPresence(
                memberId = party.memberId,
                mediaKey = party.media.key,
                status = status,
                gapMs = gapMs,
                updatedAt = clock.nowMs(),
            )
            _state.update { it.copy(party = party.copy(presence = party.presence + (party.memberId to presence))) }
            channel?.send("presence", partyJson.encodeToJsonElement(presence).jsonObject)
        }
    }

    internal fun sendChatEnvelope(message: PartyChatMessage) {
        scope.launch {
            val party = _state.value.party ?: return@launch
            channel?.send("chat", partyJson.encodeToJsonElement(message).jsonObject)
            runCatching {
                PartyApi.sendMessage(party.id, currentIdentity().deviceId, message.body, message.id, currentAccessToken())
            }
        }
    }

    internal fun sendRealtimePayload(event: String, payload: JsonObject) {
        channel?.send(event, payload)
    }

    private fun broadcastStream(stream: PartyStream?) {
        val payload = if (stream != null) {
            partyJson.encodeToJsonElement(stream).jsonObject
        } else {
            buildJsonObject { put("cleared", true) }
        }
        channel?.send("stream", payload)
    }

    private fun openChannel(partyId: String, memberId: String) {
        channel?.close()
        val ch = PartyChannel(partyId, memberId) { currentAccessToken() }
        channel = ch
        ch.open(
            scope = scope,
            onBroadcast = { event, payload -> handleBroadcast(event, payload) },
            onConnected = { connected ->
                scope.launch {
                    _state.update { st -> st.copy(party = st.party?.copy(connected = connected)) }
                    if (connected) {
                        val currentParty = _state.value.party
                        if (currentParty != null) {
                            val currentStatus = currentParty.presence[currentParty.memberId]?.status ?: PartyMemberStatus.Online
                            sendPresenceNow(currentParty, currentStatus)
                        }
                        val stream = _sharedStream.value
                        if (currentParty?.isHost == true && currentParty.sharing && stream != null) {
                            broadcastStream(stream)
                        }
                    }
                }
            },
        )
        PartyChat.startSession(partyId, memberId)
        PartyVoice.startSession(partyId, memberId)
        PartyVideo.startSession(partyId, memberId)
        startHeartbeatLoop()
    }

    private fun handleBroadcast(event: String, payload: JsonObject) {
        scope.launch {
            val party = _state.value.party ?: return@launch
            when (event) {
                "playback" -> {
                    val incoming = runCatching { partyJson.decodeFromJsonElement(PartyPlayback.serializer(), payload) }.getOrNull() ?: return@launch
                    applyIncomingPlayback(party, incoming)
                }
                "media" -> {
                    val media = runCatching { partyJson.decodeFromJsonElement(PartyMedia.serializer(), payload) }.getOrNull() ?: return@launch
                    _state.update { it.copy(party = party.copy(media = media)) }
                }
                "stream" -> {
                    val stream = runCatching { partyJson.decodeFromJsonElement(PartyStream.serializer(), payload) }.getOrNull()
                    _sharedStream.value = stream
                    if (stream != null) _events.tryEmit(PartyEvent.StreamShared(stream))
                }
                "presence" -> {
                    val p = runCatching { partyJson.decodeFromJsonElement(PartyPresence.serializer(), payload) }.getOrNull() ?: return@launch
                    val wasKnownPresence = party.presence.containsKey(p.memberId)
                    val isKnownMember = party.members.any { it.id == p.memberId }
                    _state.update { it.copy(party = party.copy(presence = party.presence + (p.memberId to p))) }
                    if (p.memberId != party.memberId && !wasKnownPresence) {
                        val myStatus = party.presence[party.memberId]?.status ?: PartyMemberStatus.Online
                        sendPresenceNow(party, myStatus)
                    }
                    if (p.memberId != party.memberId && !isKnownMember) {
                        runCatching {
                            val snap = PartyApi.heartbeat(party.id, currentIdentity().deviceId, currentAccessToken())
                            if (snap.error.isNullOrBlank()) {
                                applySnapshot(snap, isHostOverride = party.isHost)
                            }
                        }
                    }
                }
                "leave" -> {
                    val leftId = payload["member_id"]?.toString()?.trim('"') ?: return@launch
                    if (leftId != party.memberId) {
                        val leftName = party.members.firstOrNull { it.id == leftId }?.displayName
                        _state.update { st ->
                            val current = st.party ?: return@update st
                            st.copy(
                                party = current.copy(
                                    members = current.members.filterNot { it.id == leftId },
                                    presence = current.presence - leftId,
                                )
                            )
                        }
                        if (!leftName.isNullOrBlank()) {
                            _events.tryEmit(PartyEvent.MemberLeft(leftName))
                        }
                    }
                }
                "host_only" -> {
                    val ho = payload["host_only"]?.toString()?.toBooleanStrictOrNull() ?: return@launch
                    _state.update { it.copy(party = party.copy(hostOnly = ho)) }
                }
                "chat" -> {
                    val msg = runCatching { partyJson.decodeFromJsonElement(PartyChatMessage.serializer(), payload) }.getOrNull() ?: return@launch
                    PartyChat.onRemoteMessage(msg)
                }
                "voice" -> PartyVoice.onRemotePacket(payload)
                "video" -> PartyVideo.onRemotePacket(payload)
                "kick" -> {
                    val target = payload["member_id"]?.toString()?.trim('"')
                    if (target == party.memberId) {
                        _state.update { it.copy(error = PartyError.RemovedByHost) }
                        tearDownLocked()
                    }
                }
                "end" -> {
                    _state.update { it.copy(error = PartyError.RoomEnded) }
                    tearDownLocked()
                }
            }
        }
    }

    private fun applySnapshot(
        snap: PartySnapshotDto,
        isHostOverride: Boolean? = null,
        joinedFromPlayerOverride: Boolean? = null,
    ) {
        val media = snap.media ?: PartyMedia(type = "movie", metaId = "party", metaType = "movie", title = "Watch Party")
        val isHost = isHostOverride ?: (snap.hostMemberId == snap.memberId)
        val joinedFromPlayer = joinedFromPlayerOverride ?: (_state.value.party?.joinedFromPlayer ?: false)
        val prevMembers = _state.value.party?.members.orEmpty().map { it.id }.toSet()
        val existingPresence = _state.value.party?.presence.orEmpty()
        val selfPresence = existingPresence[snap.memberId] ?: PartyPresence(
            memberId = snap.memberId,
            mediaKey = media.key,
            status = PartyMemberStatus.Online,
            updatedAt = clock.nowMs(),
        )
        val active = ActiveParty(
            id = snap.partyId,
            code = snap.code,
            memberId = snap.memberId,
            hostMemberId = snap.hostMemberId,
            isHost = isHost,
            joinedFromPlayer = joinedFromPlayer,
            hostOnly = snap.hostOnly,
            sharing = snap.stream != null || isHost,
            connected = _state.value.party?.connected ?: true,
            hostAddress = "",
            port = 0,
            media = media,
            members = snap.members,
            presence = existingPresence + (snap.memberId to selfPresence),
            maxMembers = snap.maxMembers,
        )
        _state.update { it.copy(party = active, busy = false, error = null) }
        snap.playback?.let {
            localSeq = maxOf(localSeq, it.seq)
            _playback.value = it
        }
        snap.stream?.let {
            _sharedStream.value = it
            _events.tryEmit(PartyEvent.StreamShared(it))
        }
        if (prevMembers.isNotEmpty()) {
            val joined = snap.members.filter { it.id !in prevMembers }
            joined.forEach { m ->
                _events.tryEmit(PartyEvent.MemberJoined(m.displayName))
                LiveAlertManager.postLiveAlert(
                    title = "Watch Party • ${snap.code}",
                    message = "${m.displayName} joined your Watch Party",
                )
            }
        }
    }

    private fun applyIncomingPlayback(party: ActiveParty, incoming: PartyPlayback) {
        val current = _playback.value
        if (!PartySync.isNewer(incoming, current)) return
        localSeq = maxOf(localSeq, incoming.seq)
        val action = PartySync.actionOf(current, incoming)
        _playback.value = incoming
        if (action != null && incoming.memberId != party.memberId) {
            val actorName = party.members.firstOrNull { it.id == incoming.memberId }?.displayName ?: "Host"
            _events.tryEmit(PartyEvent.Action(actorName, action))
        }
    }

    private fun sendPresenceNow(party: ActiveParty, status: PartyMemberStatus, gapMs: Long = 0L) {
        val presence = PartyPresence(
            memberId = party.memberId,
            mediaKey = party.media.key,
            status = status,
            gapMs = gapMs,
            updatedAt = clock.nowMs(),
        )
        _state.update { st ->
            val current = st.party ?: return@update st
            st.copy(party = current.copy(presence = current.presence + (party.memberId to presence)))
        }
        channel?.send("presence", partyJson.encodeToJsonElement(presence).jsonObject)
    }

    private fun startHeartbeatLoop() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(10_000L)
                val party = _state.value.party ?: break
                val currentStatus = party.presence[party.memberId]?.status ?: PartyMemberStatus.Online
                sendPresenceNow(party, currentStatus)
                val token = currentAccessToken()
                runCatching {
                    val snap = PartyApi.heartbeat(party.id, currentIdentity().deviceId, token)
                    if (!snap.error.isNullOrBlank()) {
                        _state.update { it.copy(error = PartyError.RoomEnded) }
                        tearDownLocked()
                    } else {
                        applySnapshot(snap, isHostOverride = party.isHost)
                    }
                }
            }
        }
        clockSyncJob?.cancel()
        clockSyncJob = scope.launch {
            while (isActive) {
                delay(30_000L)
                syncServerClock(currentAccessToken())
            }
        }
    }

    private suspend fun syncServerClock(accessToken: String?) {
        val t0 = SystemClock.elapsedRealtime()
        val serverNow = runCatching { PartyApi.clock(accessToken) }.getOrNull() ?: return
        clock.recordSample(t0, serverNow)
    }

    private fun tearDownLocked() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        clockSyncJob?.cancel()
        clockSyncJob = null
        channel?.close()
        channel = null
        clock.reset()
        localSeq = 0L
        _playback.value = null
        _sharedStream.value = null
        _state.update { it.copy(party = null, busy = false) }
        PartyChat.endSession()
        PartyVoice.endSession()
        PartyVideo.endSession()
    }

    private suspend fun currentAccessToken(): String? {
        val ctx = appContext ?: return null
        val prefs = PreferencesRepository.getInstance(ctx)
        val session = runCatching { prefs.supabaseSession.first() }.getOrNull() ?: return null
        val nowMs = System.currentTimeMillis()
        if (session.expiresAtMs > 0L && nowMs + 60_000L >= session.expiresAtMs && session.refreshToken.isNotBlank()) {
            val refreshed = runCatching { SupabaseAuthClient().refreshSession(session.refreshToken).getOrNull() }.getOrNull()
            if (refreshed != null) {
                runCatching { prefs.setSupabaseSession(refreshed) }
                return refreshed.accessToken
            }
        }
        return session.accessToken
    }

    private fun currentIdentity(): PartyIdentity {
        val ctx = appContext
        val profile = ctx?.let { runCatching { ProfileManager.getInstance(it).activeProfile.value }.getOrNull() }
        val deviceId = ctx?.let {
            runCatching { Settings.Secure.getString(it.contentResolver, Settings.Secure.ANDROID_ID) }.getOrNull()
        }?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val displayName = profile?.name?.takeIf { it.isNotBlank() } ?: "NavPlay User"
        val avatarId = profile?.avatarId ?: "default1"
        val glow = getAvatarGlowColor(avatarId)
        val hex = String.format("#%06X", (0xFFFFFF and glow.value.toInt()))
        return PartyIdentity(
            deviceId = deviceId,
            displayName = displayName,
            avatarId = avatarId,
            avatarColor = hex,
        )
    }
}
