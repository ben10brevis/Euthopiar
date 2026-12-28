package com.euthopiar.data.party

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Serializable
internal data class P2pEnvelope(
    val type: String,
    @kotlinx.serialization.SerialName("party_id") val partyId: String = "",
    @kotlinx.serialization.SerialName("sender_id") val senderId: String = "",
    val code: String = "",
    val media: PartyMedia? = null,
    val playback: PartyPlayback? = null,
    val stream: PartyStream? = null,
    val member: PartyMember? = null,
    val members: List<PartyMember>? = null,
    val presence: PartyPresence? = null,
    @kotlinx.serialization.SerialName("presence_map") val presenceMap: Map<String, PartyPresence>? = null,
    @kotlinx.serialization.SerialName("host_member_id") val hostMemberId: String? = null,
    @kotlinx.serialization.SerialName("host_only") val hostOnly: Boolean? = null,
    val sharing: Boolean? = null,
    @kotlinx.serialization.SerialName("target_member_id") val targetMemberId: String? = null,
    @kotlinx.serialization.SerialName("chat_message") val chatMessage: PartyChatMessage? = null,
    @kotlinx.serialization.SerialName("chat_history") val chatHistory: List<PartyChatMessage>? = null,
    @kotlinx.serialization.SerialName("t0") val t0: Long? = null,
    @kotlinx.serialization.SerialName("server_now") val serverNow: Long? = null,
    val payload: JsonObject? = null,
)

/**
 * Peer-to-peer Watch Party repository. Runs an embedded RFC-6455 WebSocket server
 * when hosting and connects directly via OkHttp WebSocket when joining—with zero
 * external backend or Supabase dependency.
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
    private var nsdDiscovery: PartyNsdDiscovery? = null
    private var server: PartyP2pServer? = null
    private var client: PartyP2pClient? = null
    private var clockSyncJob: Job? = null
    private var nsdObserveJob: Job? = null

    private val peerIdToMemberId = ConcurrentHashMap<String, String>()
    private val memberIdToPeerId = ConcurrentHashMap<String, String>()
    private var localSeq = 0L

    fun initialize(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        val discovery = PartyNsdDiscovery(context.applicationContext)
        nsdDiscovery = discovery
        nsdObserveJob = scope.launch {
            launch {
                discovery.rooms.collect { rooms ->
                    _state.update { it.copy(discoveredRooms = rooms) }
                }
            }
            launch {
                discovery.isDiscovering.collect { active ->
                    _state.update { it.copy(isDiscovering = active) }
                }
            }
        }
    }

    fun startDiscovery() {
        nsdDiscovery?.startDiscovery()
    }

    fun stopDiscovery() {
        nsdDiscovery?.stopDiscovery()
    }

    fun nowMs(): Long = clock.nowMs()

    fun clearError() {
        _state.update { it.copy(error = null) }
    }

    fun createRoom(media: PartyMedia, initialPlayback: PartyPlayback? = null, initialStream: PartyStream? = null) {
        scope.launch {
            mutex.withLock {
                tearDownLocked()
                _state.update { it.copy(busy = true, error = null) }

                val identity = currentIdentity()
                val hostIp = PartyCode.findLocalIpv4Address() ?: "127.0.0.1"
                val partyId = UUID.randomUUID().toString()
                val hostMember = PartyMember(
                    id = identity.deviceId,
                    displayName = identity.displayName,
                    avatarId = identity.avatarId,
                    avatarColor = identity.avatarColor,
                )

                val p2pServer = PartyP2pServer(
                    onClientMessage = { peerId, text -> handleServerMessage(peerId, text) },
                    onClientDisconnected = { peerId -> handleServerPeerLeft(peerId) },
                    onPreviewRequested = { buildPreview() },
                )

                val code = PartyCode.generateThreeDigitCode()
                val port = runCatching { p2pServer.start(code = code) }.getOrElse {
                    _state.update { it.copy(busy = false, error = PartyError.ConnectionFailed) }
                    return@withLock
                }

                server = p2pServer
                clock.markHost()
                localSeq = initialPlayback?.seq ?: 1L
                val initialState = ActiveParty(
                    id = partyId,
                    code = code,
                    memberId = identity.deviceId,
                    hostMemberId = identity.deviceId,
                    isHost = true,
                    hostOnly = false,
                    sharing = initialStream != null && isShareableStreamUrl(initialStream.url),
                    connected = true,
                    hostAddress = hostIp,
                    port = port,
                    media = media,
                    members = listOf(hostMember),
                    presence = mapOf(
                        identity.deviceId to PartyPresence(
                            memberId = identity.deviceId,
                            mediaKey = media.key,
                            status = PartyMemberStatus.Online,
                            updatedAt = clock.nowMs(),
                        ),
                    ),
                )

                _playback.value = initialPlayback?.copy(
                    seq = localSeq,
                    memberId = identity.deviceId,
                    at = clock.nowMs(),
                ) ?: PartyPlayback(
                    seq = localSeq,
                    memberId = identity.deviceId,
                    paused = false,
                    positionMs = 0L,
                    rate = 1f,
                    at = clock.nowMs(),
                    mediaKey = media.key,
                )
                _sharedStream.value = initialStream?.takeIf { isShareableStreamUrl(it.url) }
                _state.update { it.copy(party = initialState, busy = false, error = null) }

                nsdDiscovery?.registerRoom(
                    code = code,
                    port = port,
                    hostName = identity.displayName,
                    mediaTitle = media.title,
                )

                PartyChat.startSession(partyId, identity.deviceId)
                PartyVoice.startSession(partyId, identity.deviceId)
                PartyVideo.startSession(partyId, identity.deviceId)
            }
        }
    }

    fun joinByCode(rawCode: String) {
        val direct = PartyCode.decodeDirectEndpoint(rawCode)
        if (direct != null) {
            joinEndpoint(direct.first, direct.second)
            return
        }
        val clean = PartyCode.normalize(rawCode)
        if (!PartyCode.isThreeDigitCode(clean)) {
            _state.update { it.copy(error = PartyError.InvalidCode) }
            return
        }
        scope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val nsdMatch = _state.value.discoveredRooms.firstOrNull { it.code == clean }
            val endpoint = if (nsdMatch != null) {
                nsdMatch.host to nsdMatch.port
            } else {
                PartyP2pClient.resolveThreeDigitCodeOnLan(clean)
            }
            if (endpoint == null) {
                _state.update { it.copy(busy = false, error = PartyError.RoomNotFound) }
            } else {
                joinEndpoint(endpoint.first, endpoint.second)
            }
        }
    }

    fun joinDiscovered(room: DiscoveredPartyRoom) {
        joinEndpoint(room.host, room.port)
    }

    private fun joinEndpoint(host: String, port: Int) {
        scope.launch {
            mutex.withLock {
                tearDownLocked()
                _state.update { it.copy(busy = true, error = null) }
                clock.reset()

                val identity = currentIdentity()
                val selfMember = PartyMember(
                    id = identity.deviceId,
                    displayName = identity.displayName,
                    avatarId = identity.avatarId,
                    avatarColor = identity.avatarColor,
                )

                val p2pClient = PartyP2pClient(
                    host = host,
                    port = port,
                    onOpen = {
                        scope.launch {
                            sendClientEnvelope(
                                P2pEnvelope(
                                    type = "join",
                                    senderId = identity.deviceId,
                                    member = selfMember,
                                ),
                            )
                            startClockSyncLoop()
                        }
                    },
                    onMessage = { text -> handleClientMessage(text) },
                    onClosed = { reason ->
                        scope.launch {
                            val active = _state.value.party
                            if (active != null) {
                                _state.update { it.copy(party = active.copy(connected = false), busy = false) }
                                _notices.tryEmit(PartyNotice(reason ?: "Disconnected from host"))
                            } else {
                                _state.update { it.copy(busy = false, error = PartyError.ConnectionFailed) }
                            }
                        }
                    },
                )
                client = p2pClient
                p2pClient.connect()
            }
        }
    }

    suspend fun previewRoom(rawCode: String): PartyPreview? {
        val endpoint = PartyCode.decodeDirectEndpoint(rawCode)
            ?: PartyP2pClient.resolveThreeDigitCodeOnLan(PartyCode.normalize(rawCode))
            ?: return null
        return PartyP2pClient.fetchPreview(endpoint.first, endpoint.second)
    }

    fun leave() {
        scope.launch {
            mutex.withLock {
                val party = _state.value.party ?: return@withLock
                if (party.isHost) {
                    endLocked()
                } else {
                    sendClientEnvelope(P2pEnvelope(type = "leave", partyId = party.id, senderId = party.memberId))
                    tearDownLocked()
                }
            }
        }
    }

    fun end() {
        scope.launch {
            mutex.withLock {
                endLocked()
            }
        }
    }

    private fun endLocked() {
        val party = _state.value.party
        if (party != null && party.isHost) {
            broadcastEnvelope(P2pEnvelope(type = "end", partyId = party.id, senderId = party.memberId))
        }
        tearDownLocked()
    }

    fun setHostOnly(hostOnly: Boolean) {
        scope.launch {
            val party = _state.value.party ?: return@launch
            if (!party.isHost) return@launch
            _state.update { it.copy(party = party.copy(hostOnly = hostOnly)) }
            broadcastEnvelope(
                P2pEnvelope(
                    type = "host_only",
                    partyId = party.id,
                    senderId = party.memberId,
                    hostOnly = hostOnly,
                ),
            )
        }
    }

    fun setSharing(sharing: Boolean) {
        scope.launch {
            val party = _state.value.party ?: return@launch
            if (!party.isHost) return@launch
            _state.update { it.copy(party = party.copy(sharing = sharing)) }
            val streamToShare = if (sharing) _sharedStream.value else null
            broadcastEnvelope(
                P2pEnvelope(
                    type = "stream_update",
                    partyId = party.id,
                    senderId = party.memberId,
                    sharing = sharing,
                    stream = streamToShare,
                ),
            )
        }
    }

    fun publishStream(stream: PartyStream?) {
        scope.launch {
            val shareable = stream?.takeIf { isShareableStreamUrl(it.url) }
            _sharedStream.value = shareable
            val party = _state.value.party ?: return@launch
            if (!party.isHost || !party.sharing) return@launch
            broadcastEnvelope(
                P2pEnvelope(
                    type = "stream_update",
                    partyId = party.id,
                    senderId = party.memberId,
                    sharing = true,
                    stream = shareable,
                ),
            )
        }
    }

    fun removeMember(memberId: String) {
        scope.launch {
            val party = _state.value.party ?: return@launch
            if (!party.isHost || memberId == party.memberId) return@launch
            val peerId = memberIdToPeerId.remove(memberId)
            if (peerId != null) {
                peerIdToMemberId.remove(peerId)
                server?.sendTo(
                    peerId,
                    partyJson.encodeToString(
                        P2pEnvelope(
                            type = "kick",
                            partyId = party.id,
                            senderId = party.memberId,
                            targetMemberId = memberId,
                        ),
                    ),
                )
                server?.closePeer(peerId)
            }
            val updatedMembers = party.members.filterNot { it.id == memberId }
            val updatedPresence = party.presence - memberId
            _state.update {
                it.copy(party = party.copy(members = updatedMembers, presence = updatedPresence))
            }
            broadcastEnvelope(
                P2pEnvelope(
                    type = "members_update",
                    partyId = party.id,
                    senderId = party.memberId,
                    members = updatedMembers,
                    presenceMap = updatedPresence,
                ),
            )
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
            val envelope = P2pEnvelope(
                type = "playback",
                partyId = party.id,
                senderId = party.memberId,
                playback = nextPlayback,
            )
            if (party.isHost) {
                broadcastEnvelope(envelope)
            } else {
                sendClientEnvelope(envelope)
            }
        }
    }

    fun publishMedia(media: PartyMedia, stream: PartyStream? = null) {
        scope.launch {
            val party = _state.value.party ?: return@launch
            if (!party.isHost) return@launch
            val shareable = stream?.takeIf { isShareableStreamUrl(it.url) }
            if (shareable != null) _sharedStream.value = shareable
            _state.update { it.copy(party = party.copy(media = media)) }
            nsdDiscovery?.registerRoom(party.code, party.port, party.members.firstOrNull()?.displayName.orEmpty(), media.title)
            broadcastEnvelope(
                P2pEnvelope(
                    type = "media_update",
                    partyId = party.id,
                    senderId = party.memberId,
                    media = media,
                    stream = if (party.sharing) _sharedStream.value else null,
                ),
            )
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
            _state.update {
                it.copy(party = party.copy(presence = party.presence + (party.memberId to presence)))
            }
            val envelope = P2pEnvelope(
                type = "presence",
                partyId = party.id,
                senderId = party.memberId,
                presence = presence,
            )
            if (party.isHost) {
                broadcastEnvelope(envelope)
            } else {
                sendClientEnvelope(envelope)
            }
        }
    }

    internal fun sendChatEnvelope(message: PartyChatMessage) {
        scope.launch {
            val party = _state.value.party ?: return@launch
            val envelope = P2pEnvelope(
                type = "chat",
                partyId = party.id,
                senderId = party.memberId,
                chatMessage = message,
            )
            if (party.isHost) {
                broadcastEnvelope(envelope)
            } else {
                sendClientEnvelope(envelope)
            }
        }
    }

    internal fun sendRealtimePayload(event: String, payload: JsonObject) {
        scope.launch {
            val party = _state.value.party ?: return@launch
            val envelope = P2pEnvelope(
                type = event,
                partyId = party.id,
                senderId = party.memberId,
                payload = payload,
            )
            if (party.isHost) {
                broadcastEnvelope(envelope)
            } else {
                sendClientEnvelope(envelope)
            }
        }
    }

    private fun handleServerMessage(peerId: String, text: String) {
        val env = runCatching { partyJson.decodeFromString(P2pEnvelope.serializer(), text) }.getOrNull() ?: return
        scope.launch {
            val party = _state.value.party ?: return@launch
            when (env.type) {
                "clock_ping" -> {
                    val pong = partyJson.encodeToString(
                        P2pEnvelope(
                            type = "clock_pong",
                            partyId = party.id,
                            senderId = party.memberId,
                            t0 = env.t0,
                            serverNow = System.currentTimeMillis(),
                        ),
                    )
                    server?.sendTo(peerId, pong)
                }
                "join" -> {
                    val member = env.member ?: return@launch
                    if (party.members.size >= party.maxMembers && party.members.none { it.id == member.id }) {
                        server?.sendTo(peerId, partyJson.encodeToString(P2pEnvelope(type = "room_full")))
                        server?.closePeer(peerId)
                        return@launch
                    }
                    peerIdToMemberId[peerId] = member.id
                    memberIdToPeerId[member.id] = peerId

                    val updatedMembers = party.members.filterNot { it.id == member.id } + member
                    val presence = PartyPresence(
                        memberId = member.id,
                        mediaKey = party.media.key,
                        status = PartyMemberStatus.Online,
                        updatedAt = clock.nowMs(),
                    )
                    val updatedPresence = party.presence + (member.id to presence)
                    val updatedParty = party.copy(members = updatedMembers, presence = updatedPresence)
                    _state.update { it.copy(party = updatedParty) }

                    val snapshot = P2pEnvelope(
                        type = "snapshot",
                        partyId = updatedParty.id,
                        senderId = updatedParty.memberId,
                        code = updatedParty.code,
                        media = updatedParty.media,
                        playback = _playback.value,
                        stream = if (updatedParty.sharing) _sharedStream.value else null,
                        members = updatedMembers,
                        presenceMap = updatedPresence,
                        hostMemberId = updatedParty.hostMemberId,
                        hostOnly = updatedParty.hostOnly,
                        sharing = updatedParty.sharing,
                        chatHistory = PartyChat.snapshotMessages(),
                    )
                    server?.sendTo(peerId, partyJson.encodeToString(snapshot))
                    broadcastEnvelope(
                        P2pEnvelope(
                            type = "members_update",
                            partyId = updatedParty.id,
                            senderId = updatedParty.memberId,
                            members = updatedMembers,
                            presenceMap = updatedPresence,
                        ),
                        excludePeerId = peerId,
                    )
                    _events.tryEmit(PartyEvent.MemberJoined(member.displayName))
                    com.euthopiar.data.notifications.LiveAlertManager.postLiveAlert(
                        title = "Watch Party • ${updatedParty.code}",
                        message = "${member.displayName} joined your Watch Party",
                    )
                }
                "leave" -> {
                    handlePeerRemoval(peerId)
                }
                "playback" -> {
                    val incoming = env.playback ?: return@launch
                    if (party.hostOnly && env.senderId != party.hostMemberId) return@launch
                    applyIncomingPlayback(party, incoming)
                    broadcastEnvelope(env, excludePeerId = peerId)
                }
                "presence" -> {
                    val p = env.presence ?: return@launch
                    _state.update { it.copy(party = party.copy(presence = party.presence + (p.memberId to p))) }
                    broadcastEnvelope(env, excludePeerId = peerId)
                }
                "chat" -> {
                    val msg = env.chatMessage ?: return@launch
                    PartyChat.onRemoteMessage(msg)
                    broadcastEnvelope(env, excludePeerId = peerId)
                }
                "voice", "video" -> {
                    val payload = env.payload ?: return@launch
                    if (env.type == "voice") PartyVoice.onRemotePacket(payload) else PartyVideo.onRemotePacket(payload)
                    broadcastEnvelope(env, excludePeerId = peerId)
                }
            }
        }
    }

    private fun handleServerPeerLeft(peerId: String) {
        scope.launch {
            handlePeerRemoval(peerId)
        }
    }

    private fun handlePeerRemoval(peerId: String) {
        val memberId = peerIdToMemberId.remove(peerId) ?: return
        memberIdToPeerId.remove(memberId)
        val party = _state.value.party ?: return
        val departed = party.members.firstOrNull { it.id == memberId }
        val updatedMembers = party.members.filterNot { it.id == memberId }
        val updatedPresence = party.presence - memberId
        _state.update { it.copy(party = party.copy(members = updatedMembers, presence = updatedPresence)) }
        broadcastEnvelope(
            P2pEnvelope(
                type = "members_update",
                partyId = party.id,
                senderId = party.memberId,
                members = updatedMembers,
                presenceMap = updatedPresence,
            ),
        )
        if (departed != null) {
            _events.tryEmit(PartyEvent.MemberLeft(departed.displayName))
        }
    }

    private fun handleClientMessage(text: String) {
        val env = runCatching { partyJson.decodeFromString(P2pEnvelope.serializer(), text) }.getOrNull() ?: return
        scope.launch {
            when (env.type) {
                "clock_pong" -> {
                    val t0 = env.t0 ?: return@launch
                    val serverNow = env.serverNow ?: return@launch
                    clock.recordSample(t0, serverNow)
                }
                "room_full" -> {
                    _state.update { it.copy(busy = false, error = PartyError.RoomFull) }
                    tearDownLocked()
                }
                "snapshot" -> {
                    val identity = currentIdentity()
                    val media = env.media ?: return@launch
                    val active = ActiveParty(
                        id = env.partyId,
                        code = env.code,
                        memberId = identity.deviceId,
                        hostMemberId = env.hostMemberId,
                        isHost = false,
                        hostOnly = env.hostOnly == true,
                        sharing = env.sharing == true,
                        connected = true,
                        hostAddress = "",
                        port = 0,
                        media = media,
                        members = env.members.orEmpty(),
                        presence = env.presenceMap.orEmpty(),
                    )
                    _state.update { it.copy(party = active, busy = false, error = null) }
                    env.playback?.let {
                        localSeq = it.seq
                        _playback.value = it
                    }
                    env.stream?.let {
                        _sharedStream.value = it
                        _events.tryEmit(PartyEvent.StreamShared(it))
                    }
                    PartyChat.startSession(active.id, active.memberId, env.chatHistory.orEmpty())
                    PartyVoice.startSession(active.id, active.memberId)
                    PartyVideo.startSession(active.id, active.memberId)
                }
                "playback" -> {
                    val party = _state.value.party ?: return@launch
                    val incoming = env.playback ?: return@launch
                    applyIncomingPlayback(party, incoming)
                }
                "media_update" -> {
                    val party = _state.value.party ?: return@launch
                    val media = env.media ?: return@launch
                    _state.update { it.copy(party = party.copy(media = media)) }
                    env.stream?.let {
                        _sharedStream.value = it
                        _events.tryEmit(PartyEvent.StreamShared(it))
                    }
                }
                "stream_update" -> {
                    val party = _state.value.party ?: return@launch
                    val sharing = env.sharing ?: party.sharing
                    _state.update { it.copy(party = party.copy(sharing = sharing)) }
                    _sharedStream.value = env.stream
                    env.stream?.let { _events.tryEmit(PartyEvent.StreamShared(it)) }
                }
                "members_update" -> {
                    val party = _state.value.party ?: return@launch
                    _state.update {
                        it.copy(
                            party = party.copy(
                                members = env.members ?: party.members,
                                presence = env.presenceMap ?: party.presence,
                            ),
                        )
                    }
                }
                "presence" -> {
                    val party = _state.value.party ?: return@launch
                    val p = env.presence ?: return@launch
                    _state.update { it.copy(party = party.copy(presence = party.presence + (p.memberId to p))) }
                }
                "host_only" -> {
                    val party = _state.value.party ?: return@launch
                    _state.update { it.copy(party = party.copy(hostOnly = env.hostOnly == true)) }
                }
                "chat" -> {
                    env.chatMessage?.let { PartyChat.onRemoteMessage(it) }
                }
                "voice" -> {
                    env.payload?.let { PartyVoice.onRemotePacket(it) }
                }
                "video" -> {
                    env.payload?.let { PartyVideo.onRemotePacket(it) }
                }
                "kick" -> {
                    _state.update { it.copy(error = PartyError.RemovedByHost) }
                    tearDownLocked()
                }
                "end" -> {
                    _state.update { it.copy(error = PartyError.RoomEnded) }
                    tearDownLocked()
                }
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

    private fun startClockSyncLoop() {
        clockSyncJob?.cancel()
        clockSyncJob = scope.launch {
            while (isActive && client != null) {
                sendClientEnvelope(
                    P2pEnvelope(
                        type = "clock_ping",
                        t0 = SystemClock.elapsedRealtime(),
                    ),
                )
                delay(if (clock.isSynced) 15_000L else 1_500L)
            }
        }
    }

    private fun broadcastEnvelope(envelope: P2pEnvelope, excludePeerId: String? = null) {
        val text = partyJson.encodeToString(envelope)
        server?.broadcast(text, excludePeerId)
    }

    private fun sendClientEnvelope(envelope: P2pEnvelope) {
        client?.send(partyJson.encodeToString(envelope))
    }

    private fun buildPreview(): PartyPreview {
        val party = _state.value.party ?: return PartyPreview(error = "No active room")
        return PartyPreview(
            partyId = party.id,
            code = party.code,
            media = party.media,
            host = party.members.firstOrNull { it.id == party.hostMemberId },
            members = party.members.size,
            maxMembers = party.maxMembers,
        )
    }

    private fun tearDownLocked() {
        clockSyncJob?.cancel()
        clockSyncJob = null
        nsdDiscovery?.unregisterRoom()
        server?.stop()
        server = null
        client?.close()
        client = null
        peerIdToMemberId.clear()
        memberIdToPeerId.clear()
        clock.reset()
        localSeq = 0L
        _playback.value = null
        _sharedStream.value = null
        _state.update { it.copy(party = null, busy = false) }
        PartyChat.endSession()
        PartyVoice.endSession()
        PartyVideo.endSession()
    }

    private fun currentIdentity(): PartyIdentity {
        val ctx = appContext
        val profile = ctx?.let { runCatching { ProfileManager.getInstance(it).activeProfile.value }.getOrNull() }
        val deviceId = ctx?.let {
            runCatching { Settings.Secure.getString(it.contentResolver, Settings.Secure.ANDROID_ID) }.getOrNull()
        }?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val displayName = profile?.name?.takeIf { it.isNotBlank() } ?: "Euthopiar User"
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
