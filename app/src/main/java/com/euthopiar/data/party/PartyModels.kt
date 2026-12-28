package com.euthopiar.data.party

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class PartySource(
    @SerialName("info_hash") val infoHash: String? = null,
    @SerialName("file_idx") val fileIdx: Int? = null,
    val filename: String? = null,
    @SerialName("video_size") val videoSize: Long? = null,
    @SerialName("binge_group") val bingeGroup: String? = null,
    @SerialName("addon_id") val addonId: String? = null,
    val name: String? = null,
)

@Serializable
data class PartyMedia(
    val type: String,
    @SerialName("meta_id") val metaId: String,
    @SerialName("meta_type") val metaType: String,
    @SerialName("video_id") val videoId: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val title: String = "",
    @SerialName("episode_title") val episodeTitle: String? = null,
    val description: String? = null,
    val poster: String? = null,
    val background: String? = null,
    val logo: String? = null,
    val source: PartySource? = null,
) {
    val key: String
        get() = partyMediaKey(metaType, metaId, season, episode)
}

@Serializable
data class PartyStream(
    @SerialName("media_key") val mediaKey: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    @SerialName("response_headers") val responseHeaders: Map<String, String> = emptyMap(),
    val name: String? = null,
    val description: String? = null,
    @SerialName("addon_name") val addonName: String = "",
    @SerialName("addon_id") val addonId: String = "",
    val filename: String? = null,
    @SerialName("video_size") val videoSize: Long? = null,
    @SerialName("stream_type") val streamType: String? = null,
    val language: String? = null,
    @SerialName("audio_languages") val audioLanguages: List<String> = emptyList(),
)

private val SHAREABLE_URL_REGEX =
    Regex("^https?://(?!localhost|127\\.|0\\.0\\.0\\.0|\\[::1])[^\\s/]+", RegexOption.IGNORE_CASE)

fun isShareableStreamUrl(url: String): Boolean = SHAREABLE_URL_REGEX.containsMatchIn(url)

fun partyMediaKey(metaType: String, metaId: String, season: Int?, episode: Int?): String =
    listOf(metaType.lowercase(), metaId, season?.toString().orEmpty(), episode?.toString().orEmpty())
        .joinToString("|")

@Serializable
data class PartyPlayback(
    val seq: Long,
    @SerialName("member_id") val memberId: String? = null,
    val paused: Boolean,
    @SerialName("position_ms") val positionMs: Long,
    val rate: Float = 1f,
    val at: Long,
    @SerialName("media_key") val mediaKey: String? = null,
    val waiting: Boolean = false,
)

@Serializable
data class PartyMember(
    val id: String,
    @SerialName("display_name") val displayName: String,
    @SerialName("avatar_id") val avatarId: String = "default1",
    @SerialName("avatar_color") val avatarColor: String? = null,
)

@Serializable
enum class PartyMemberStatus {
    Online,
    Loading,
    Buffering,
    Behind,
    Paused,
}

@Serializable
data class PartyPresence(
    @SerialName("member_id") val memberId: String,
    @SerialName("media_key") val mediaKey: String,
    val status: PartyMemberStatus = PartyMemberStatus.Online,
    @SerialName("gap_ms") val gapMs: Long = 0L,
    @SerialName("updated_at") val updatedAt: Long = 0L,
)

@Serializable
data class PartyPreview(
    @SerialName("party_id") val partyId: String = "",
    val code: String = "",
    val media: PartyMedia? = null,
    val host: PartyMember? = null,
    val members: Int = 0,
    @SerialName("max_members") val maxMembers: Int = 12,
    val error: String? = null,
) {
    val isFull: Boolean
        get() = maxMembers in 1..members
}

data class DiscoveredPartyRoom(
    val serviceName: String,
    val code: String,
    val host: String,
    val port: Int,
    val hostName: String = "",
    val mediaTitle: String = "",
)

data class ActiveParty(
    val id: String,
    val code: String,
    val memberId: String,
    val hostMemberId: String?,
    val isHost: Boolean,
    val joinedFromPlayer: Boolean = false,
    val hostOnly: Boolean,
    val sharing: Boolean,
    val connected: Boolean,
    val hostAddress: String,
    val port: Int,
    val media: PartyMedia,
    val members: List<PartyMember>,
    val presence: Map<String, PartyPresence> = emptyMap(),
    val maxMembers: Int = 12,
) {
    val canControl: Boolean
        get() = isHost || !hostOnly
}

enum class PartyAction {
    Paused,
    Resumed,
    Seeked,
    Speed,
}

sealed interface PartyError {
    data object InvalidCode : PartyError
    data object RoomNotFound : PartyError
    data object RoomFull : PartyError
    data object ConnectionFailed : PartyError
    data object RemovedByHost : PartyError
    data object RoomEnded : PartyError
    data class Custom(val message: String) : PartyError
}

sealed interface PartyEvent {
    data class Action(val memberName: String, val action: PartyAction) : PartyEvent
    data class MemberJoined(val memberName: String) : PartyEvent
    data class MemberLeft(val memberName: String) : PartyEvent
    data class HostChanged(val newHostName: String) : PartyEvent
    data class StreamShared(val stream: PartyStream) : PartyEvent
    data class Error(val error: PartyError) : PartyEvent
}

data class PartyNotice(
    val message: String,
)

data class PartyUiState(
    val party: ActiveParty? = null,
    val busy: Boolean = false,
    val error: PartyError? = null,
    val discoveredRooms: List<DiscoveredPartyRoom> = emptyList(),
    val isDiscovering: Boolean = false,
)

internal data class PartyIdentity(
    val deviceId: String,
    val displayName: String,
    val avatarId: String,
    val avatarColor: String?,
)
