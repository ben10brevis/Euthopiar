package com.euthopiar.data.party

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
data class PartyChatMessage(
    val id: String,
    @SerialName("member_id") val memberId: String,
    @SerialName("display_name") val displayName: String,
    @SerialName("avatar_id") val avatarId: String = "default1",
    @SerialName("avatar_color") val avatarColor: String? = null,
    val body: String,
    @SerialName("sent_at_ms") val sentAtMs: Long,
)

data class PartyChatUiState(
    val messages: List<PartyChatMessage> = emptyList(),
    val unreadCount: Int = 0,
    val isChatOpen: Boolean = false,
)

object PartyChat {
    private const val MAX_MESSAGES = 150

    private val _state = MutableStateFlow(PartyChatUiState())
    val state: StateFlow<PartyChatUiState> = _state.asStateFlow()

    private val _unread = MutableStateFlow(0)
    val unread: StateFlow<Int> = _unread.asStateFlow()

    private var activePartyId: String? = null
    private var activeMemberId: String? = null

    fun startSession(partyId: String, memberId: String, initialMessages: List<PartyChatMessage> = emptyList()) {
        activePartyId = partyId
        activeMemberId = memberId
        val trimmed = initialMessages.takeLast(MAX_MESSAGES)
        _state.value = PartyChatUiState(messages = trimmed, unreadCount = 0, isChatOpen = false)
        _unread.value = 0
    }

    fun endSession() {
        activePartyId = null
        activeMemberId = null
        _state.value = PartyChatUiState()
        _unread.value = 0
    }

    fun setChatOpen(open: Boolean) {
        _state.update {
            it.copy(
                isChatOpen = open,
                unreadCount = if (open) 0 else it.unreadCount,
            )
        }
        if (open) _unread.value = 0
    }

    fun markRead() {
        _state.update { it.copy(unreadCount = 0) }
        _unread.value = 0
    }

    fun send(rawBody: String) {
        val party = PartyRepository.state.value.party ?: return
        val body = rawBody.trim()
        if (body.isEmpty()) return
        val self = party.members.firstOrNull { it.id == party.memberId }
        val message = PartyChatMessage(
            id = UUID.randomUUID().toString(),
            memberId = party.memberId,
            displayName = self?.displayName ?: "You",
            avatarId = self?.avatarId ?: "default1",
            avatarColor = self?.avatarColor,
            body = body.take(500),
            sentAtMs = PartyRepository.nowMs(),
        )
        appendMessage(message, countUnread = false)
        PartyRepository.sendChatEnvelope(message)
    }

    internal fun onRemoteMessage(message: PartyChatMessage) {
        if (message.memberId == activeMemberId) return
        appendMessage(message, countUnread = !_state.value.isChatOpen)
    }

    internal fun snapshotMessages(): List<PartyChatMessage> = _state.value.messages

    private fun appendMessage(message: PartyChatMessage, countUnread: Boolean) {
        _state.update { current ->
            if (current.messages.any { it.id == message.id }) return@update current
            val next = (current.messages + message).takeLast(MAX_MESSAGES)
            val nextUnread = if (countUnread) current.unreadCount + 1 else current.unreadCount
            _unread.value = nextUnread
            current.copy(messages = next, unreadCount = nextUnread)
        }
    }
}
