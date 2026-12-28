package com.euthopiar.data.party

import com.euthopiar.core.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Supabase Realtime Phoenix WebSocket channel (`realtime:watch-party:<partyId>`)
 * using OkHttp WebSockets.
 */
internal class PartyChannel(
    private val partyId: String,
    private val memberId: String,
    private val accessToken: String?,
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val refCounter = AtomicInteger(1)
    private val topic = "realtime:watch-party:$partyId"

    @Volatile
    private var webSocket: WebSocket? = null
    private var heartbeatJob: Job? = null

    fun open(
        scope: CoroutineScope,
        onBroadcast: (event: String, payload: JsonObject) -> Unit,
        onConnected: (Boolean) -> Unit,
    ) {
        val baseUrl = BuildConfig.SUPABASE_URL.trim().trimEnd('/')
        val anonKey = BuildConfig.SUPABASE_ANON_KEY.trim()
        if (baseUrl.isBlank() || anonKey.isBlank()) {
            onConnected(false)
            return
        }
        val wsBase = baseUrl.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")
        val wsUrl = "$wsBase/realtime/v1/websocket?apikey=$anonKey&vsn=1.0.0"

        val request = Request.Builder().url(wsUrl).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val joinPayload = buildJsonObject {
                    put("topic", topic)
                    put("event", "phx_join")
                    put("ref", refCounter.getAndIncrement().toString())
                    put("payload", buildJsonObject {
                        put("config", buildJsonObject {
                            put("broadcast", buildJsonObject {
                                put("self", false)
                                put("ack", false)
                            })
                            put("presence", buildJsonObject {
                                put("key", memberId)
                            })
                        })
                        accessToken?.takeIf { it.isNotBlank() }?.let { put("access_token", it) }
                    })
                }
                webSocket.send(partyJson.encodeToString(JsonObject.serializer(), joinPayload))
                heartbeatJob?.cancel()
                heartbeatJob = scope.launch {
                    while (isActive) {
                        delay(25_000L)
                        val hb = buildJsonObject {
                            put("topic", "phoenix")
                            put("event", "heartbeat")
                            put("ref", refCounter.getAndIncrement().toString())
                            put("payload", buildJsonObject {})
                        }
                        webSocket.send(partyJson.encodeToString(JsonObject.serializer(), hb))
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = runCatching { partyJson.decodeFromString(JsonObject.serializer(), text) }.getOrNull() ?: return
                val event = (msg["event"] as? JsonPrimitive)?.contentOrNull ?: return
                val payload = msg["payload"] as? JsonObject ?: return
                when (event) {
                    "phx_reply" -> {
                        val status = (payload["status"] as? JsonPrimitive)?.contentOrNull
                        if (status == "ok") onConnected(true)
                    }
                    "broadcast" -> {
                        val innerEvent = (payload["event"] as? JsonPrimitive)?.contentOrNull ?: return
                        val innerPayload = payload["payload"]?.jsonObject ?: return
                        onBroadcast(innerEvent, innerPayload)
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                onConnected(false)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                onConnected(false)
            }
        })
    }

    fun send(event: String, payload: JsonObject) {
        val ws = webSocket ?: return
        val envelope = buildJsonObject {
            put("topic", topic)
            put("event", "broadcast")
            put("ref", refCounter.getAndIncrement().toString())
            put("payload", buildJsonObject {
                put("type", "broadcast")
                put("event", event)
                put("payload", payload)
            })
        }
        ws.send(partyJson.encodeToString(JsonObject.serializer(), envelope))
    }

    fun close() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        runCatching { webSocket?.close(1000, "closed") }
        webSocket = null
        client.dispatcher.executorService.shutdown()
    }
}
