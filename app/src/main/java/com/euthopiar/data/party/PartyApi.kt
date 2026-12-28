package com.euthopiar.data.party

import com.euthopiar.core.BuildConfig
import com.euthopiar.core.network.DohDns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

internal val partyJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

@Serializable
internal data class PartySnapshotDto(
    @SerialName("party_id") val partyId: String = "",
    val code: String = "",
    @SerialName("member_id") val memberId: String = "",
    @SerialName("host_member_id") val hostMemberId: String? = null,
    @SerialName("host_only") val hostOnly: Boolean = false,
    val media: PartyMedia? = null,
    val playback: PartyPlayback? = null,
    val stream: PartyStream? = null,
    val members: List<PartyMember> = emptyList(),
    @SerialName("max_members") val maxMembers: Int = 12,
    val error: String? = null,
)

@Serializable
internal data class PartyChatHistoryDto(
    val messages: List<PartyChatMessage> = emptyList(),
)

/**
 * Supabase PostgREST RPC client for NavPlay Watch Party (`watch_party_*` functions).
 */
internal object PartyApi {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private fun baseUrl(): String = BuildConfig.SUPABASE_URL.trim().trimEnd('/')
    private fun anonKey(): String = BuildConfig.SUPABASE_ANON_KEY.trim()

    val isConfigured: Boolean
        get() = baseUrl().isNotBlank() && anonKey().isNotBlank()

    suspend fun create(
        identity: PartyIdentity,
        media: PartyMedia,
        playback: PartyPlayback?,
        accessToken: String?,
    ): PartySnapshotDto = callRpc(
        "watch_party_create",
        buildJsonObject {
            putIdentity(identity)
            put("p_media", partyJson.encodeToJsonElement(media))
            put("p_playback", playback?.let { partyJson.encodeToJsonElement(it) } ?: JsonNull)
        },
        accessToken,
        PartySnapshotDto.serializer(),
    )

    suspend fun join(
        code: String,
        identity: PartyIdentity,
        accessToken: String?,
    ): PartySnapshotDto = callRpc(
        "watch_party_join",
        buildJsonObject {
            put("p_code", code)
            putIdentity(identity)
        },
        accessToken,
        PartySnapshotDto.serializer(),
    )

    suspend fun preview(code: String, accessToken: String?): PartyPreview = callRpc(
        "watch_party_preview",
        buildJsonObject { put("p_code", code) },
        accessToken,
        PartyPreview.serializer(),
    )

    suspend fun heartbeat(partyId: String, deviceId: String, accessToken: String?): PartySnapshotDto = callRpc(
        "watch_party_heartbeat",
        buildJsonObject {
            put("p_party_id", partyId)
            put("p_device_id", deviceId)
        },
        accessToken,
        PartySnapshotDto.serializer(),
    )

    suspend fun update(
        partyId: String,
        deviceId: String,
        media: PartyMedia?,
        playback: PartyPlayback?,
        accessToken: String?,
        stream: PartyStream? = null,
    ): PartySnapshotDto = callRpc(
        "watch_party_update",
        buildJsonObject {
            put("p_party_id", partyId)
            put("p_device_id", deviceId)
            media?.let { put("p_media", partyJson.encodeToJsonElement(it)) }
            playback?.let { put("p_playback", partyJson.encodeToJsonElement(it)) }
            stream?.let { put("p_stream", partyJson.encodeToJsonElement(it)) }
        },
        accessToken,
        PartySnapshotDto.serializer(),
    )

    suspend fun leave(partyId: String, deviceId: String, accessToken: String?): PartySnapshotDto = callRpc(
        "watch_party_leave",
        buildJsonObject {
            put("p_party_id", partyId)
            put("p_device_id", deviceId)
        },
        accessToken,
        PartySnapshotDto.serializer(),
    )

    suspend fun end(partyId: String, deviceId: String, accessToken: String?): PartySnapshotDto = callRpc(
        "watch_party_end",
        buildJsonObject {
            put("p_party_id", partyId)
            put("p_device_id", deviceId)
        },
        accessToken,
        PartySnapshotDto.serializer(),
    )

    suspend fun setHostOnly(partyId: String, deviceId: String, hostOnly: Boolean, accessToken: String?): PartySnapshotDto = callRpc(
        "watch_party_set_host_only",
        buildJsonObject {
            put("p_party_id", partyId)
            put("p_device_id", deviceId)
            put("p_host_only", hostOnly)
        },
        accessToken,
        PartySnapshotDto.serializer(),
    )

    suspend fun removeMember(partyId: String, deviceId: String, memberId: String, accessToken: String?): PartySnapshotDto = callRpc(
        "watch_party_remove_member",
        buildJsonObject {
            put("p_party_id", partyId)
            put("p_device_id", deviceId)
            put("p_member_id", memberId)
        },
        accessToken,
        PartySnapshotDto.serializer(),
    )

    suspend fun sendMessage(
        partyId: String,
        deviceId: String,
        body: String,
        clientId: String,
        accessToken: String?,
    ) {
        callRawRpc(
            "watch_party_send_message",
            buildJsonObject {
                put("p_party_id", partyId)
                put("p_device_id", deviceId)
                put("p_body", body)
                put("p_client_id", clientId)
            },
            accessToken,
        )
    }

    suspend fun listMessages(
        partyId: String,
        deviceId: String,
        after: Long?,
        accessToken: String?,
    ): List<PartyChatMessage> {
        val raw = callRawRpc(
            "watch_party_list_messages",
            buildJsonObject {
                put("p_party_id", partyId)
                put("p_device_id", deviceId)
                after?.let { put("p_after", it) }
            },
            accessToken,
        )
        return runCatching { partyJson.decodeFromString(PartyChatHistoryDto.serializer(), raw).messages }
            .getOrDefault(emptyList())
    }

    suspend fun clock(accessToken: String?): Long =
        callRawRpc("watch_party_clock", buildJsonObject {}, accessToken).trim().toLong()

    private fun kotlinx.serialization.json.JsonObjectBuilder.putIdentity(identity: PartyIdentity) {
        put("p_device_id", identity.deviceId)
        put("p_display_name", identity.displayName)
        put("p_avatar_id", identity.avatarId)
        identity.avatarColor?.let { put("p_avatar_color", it) }
    }

    private suspend fun <T> callRpc(
        name: String,
        params: JsonObject,
        accessToken: String?,
        serializer: kotlinx.serialization.KSerializer<T>,
    ): T {
        val raw = callRawRpc(name, params, accessToken)
        return partyJson.decodeFromString(serializer, raw)
    }

    private suspend fun callRawRpc(
        name: String,
        params: JsonObject,
        accessToken: String?,
    ): String = withContext(Dispatchers.IO) {
        val url = baseUrl()
        val key = anonKey()
        if (url.isBlank() || key.isBlank()) {
            throw IllegalStateException("Supabase server is not configured.")
        }
        val bearer = accessToken?.takeIf { it.isNotBlank() } ?: key
        val req = Request.Builder()
            .url("$url/rest/v1/rpc/$name")
            .header("apikey", key)
            .header("Authorization", "Bearer $bearer")
            .header("Content-Type", "application/json")
            .post(partyJson.encodeToString(params).toRequestBody(jsonMediaType))
            .build()
        DohDns.sharedBaseClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("RPC $name failed [${resp.code}]: $body")
            }
            body
        }
    }
}
