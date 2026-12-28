package com.euthopiar.data.party

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.core.content.ContextCompat
import com.euthopiar.data.party.PartyVoiceCodec.FRAME_SAMPLES
import com.euthopiar.data.party.PartyVoiceCodec.VOICE_HANGOVER_FRAMES
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlin.concurrent.thread
import kotlin.time.TimeMark
import kotlin.time.TimeSource

data class PartyVoiceUiState(
    val supported: Boolean = true,
    val micEnabled: Boolean = false,
    val speakerEnabled: Boolean = true,
    val permissionDenied: Boolean = false,
    val speakingMemberIds: Set<String> = emptySet(),
)

internal class PartyVoiceMixer(
    private val frameSamples: Int = FRAME_SAMPLES,
    private val maxJitterFrames: Int = MAX_JITTER_FRAMES,
) {
    private val lock = Any()
    private val queues = linkedMapOf<String, ArrayDeque<ShortArray>>()
    private val active = mutableMapOf<String, Boolean>()

    fun enqueue(memberId: String, pcm: ShortArray) {
        if (memberId.isBlank() || pcm.isEmpty()) return
        synchronized(lock) {
            val q = queues.getOrPut(memberId) { ArrayDeque() }
            while (q.size >= maxJitterFrames) {
                q.removeFirst()
            }
            q.addLast(pcm)
            if (!active.getOrDefault(memberId, false) && q.size >= PREBUFFER_FRAMES) {
                active[memberId] = true
            }
        }
    }

    fun nextMixedFrame(): ShortArray? = synchronized(lock) {
        if (queues.isEmpty()) return null
        val mixed = IntArray(frameSamples)
        var anyAudio = false
        val emptySpeakers = mutableListOf<String>()

        queues.forEach { (id, q) ->
            if (!active.getOrDefault(id, false)) return@forEach
            val frame = q.removeFirstOrNull()
            if (frame == null) {
                active[id] = false
                emptySpeakers += id
                return@forEach
            }
            anyAudio = true
            val limit = minOf(frame.size, frameSamples)
            for (i in 0 until limit) {
                mixed[i] += frame[i].toInt()
            }
            if (q.isEmpty()) {
                active[id] = false
                emptySpeakers += id
            }
        }
        emptySpeakers.forEach { id ->
            if (queues[id]?.isEmpty() == true) queues.remove(id)
        }
        if (!anyAudio) return null
        ShortArray(frameSamples) { i ->
            mixed[i].coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    fun clear() {
        synchronized(lock) {
            queues.clear()
            active.clear()
        }
    }

    companion object {
        const val PREBUFFER_FRAMES = 1
        const val MAX_JITTER_FRAMES = 5
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
object PartyVoice {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val mixer = PartyVoiceMixer()
    private val clock = TimeSource.Monotonic

    private val _state = MutableStateFlow(PartyVoiceUiState())
    val state: StateFlow<PartyVoiceUiState> = _state.asStateFlow()

    private var appContext: Context? = null
    private var permissionRequester: (() -> Unit)? = null
    private var pendingCallback: ((Boolean) -> Unit)? = null

    private var activePartyId: String? = null
    private var activeMemberId: String? = null
    private var userDisabledForPartyId: String? = null
    private var autoEnabledForPartyId: String? = null
    private var voiceSeq = 0L
    private var hangoverLeft = 0
    private var speakingDecayJob: Job? = null
    private val speakerMarks = mutableMapOf<String, TimeMark>()

    @Volatile
    private var capturing = false
    private var captureThread: Thread? = null
    private var activeRecord: AudioRecord? = null

    @Volatile
    private var playing = false
    private var playbackThread: Thread? = null

    fun initialize(context: Context, requestPermission: (() -> Unit)? = null) {
        appContext = context.applicationContext
        if (requestPermission != null) permissionRequester = requestPermission
    }

    fun setPermissionRequester(requester: (() -> Unit)?) {
        permissionRequester = requester
    }

    fun hasPermissionRequester(): Boolean = permissionRequester != null

    fun onPermissionResult(granted: Boolean) {
        val cb = pendingCallback
        pendingCallback = null
        cb?.invoke(granted)
    }

    fun hasPermission(): Boolean {
        val ctx = appContext ?: return false
        return ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun requestPermission(onResult: (Boolean) -> Unit) {
        if (hasPermission()) {
            onResult(true)
            return
        }
        val requester = permissionRequester
        if (requester == null) {
            onResult(false)
            return
        }
        pendingCallback = onResult
        if (Looper.myLooper() == Looper.getMainLooper()) requester()
        else Handler(Looper.getMainLooper()).post { requester() }
    }

    fun startSession(partyId: String, memberId: String) {
        if (activePartyId != partyId) {
            userDisabledForPartyId = null
            autoEnabledForPartyId = null
        }
        activePartyId = partyId
        activeMemberId = memberId
        voiceSeq = 0L
        hangoverLeft = 0
        mixer.clear()
        speakerMarks.clear()
        if (_state.value.speakerEnabled) {
            startPlayback()
        }
        startDecayWatcher()
    }

    fun endSession() {
        stopCapture()
        stopPlayback()
        speakingDecayJob?.cancel()
        speakingDecayJob = null
        activePartyId = null
        activeMemberId = null
        userDisabledForPartyId = null
        autoEnabledForPartyId = null
        mixer.clear()
        speakerMarks.clear()
        _state.update { it.copy(micEnabled = false, speakingMemberIds = emptySet()) }
    }

    fun enableByDefault() {
        val partyId = activePartyId ?: return
        if (_state.value.micEnabled || userDisabledForPartyId == partyId || autoEnabledForPartyId == partyId) return
        if (hasPermission()) {
            autoEnabledForPartyId = partyId
            enableMicInternal()
        } else {
            requestPermission { granted ->
                scope.launch {
                    if (granted && activePartyId == partyId && userDisabledForPartyId != partyId) {
                        autoEnabledForPartyId = partyId
                        _state.update { it.copy(permissionDenied = false) }
                        enableMicInternal()
                    } else if (!granted) {
                        _state.update { it.copy(permissionDenied = true, micEnabled = false) }
                    }
                }
            }
        }
    }

    fun toggleMic() {
        val partyId = activePartyId ?: return
        if (_state.value.micEnabled) {
            userDisabledForPartyId = partyId
            stopCapture()
            _state.update { it.copy(micEnabled = false) }
            return
        }
        userDisabledForPartyId = null
        if (hasPermission()) {
            enableMicInternal()
        } else {
            requestPermission { granted ->
                scope.launch {
                    if (granted) {
                        _state.update { it.copy(permissionDenied = false) }
                        enableMicInternal()
                    } else {
                        _state.update { it.copy(permissionDenied = true, micEnabled = false) }
                    }
                }
            }
        }
    }

    fun toggleSpeaker() {
        val next = !_state.value.speakerEnabled
        _state.update { it.copy(speakerEnabled = next) }
        if (activePartyId != null) {
            if (next) startPlayback() else {
                stopPlayback()
                mixer.clear()
            }
        }
    }

    private fun enableMicInternal() {
        if (activePartyId == null) return
        if (startCapture { frame -> onLocalFrame(frame) }) {
            _state.update { it.copy(micEnabled = true, permissionDenied = false) }
        }
    }

    private fun onLocalFrame(frame: ShortArray) {
        val memberId = activeMemberId ?: return
        val speaking = PartyVoiceCodec.isSpeech(frame)
        if (speaking) {
            hangoverLeft = VOICE_HANGOVER_FRAMES
        } else if (hangoverLeft > 0) {
            hangoverLeft--
        } else {
            return
        }
        markSpeaking(memberId)
        val encoded = PartyVoiceCodec.encodePacket(frame)
        val seq = ++voiceSeq
        val payload = buildJsonObject {
            put("m", memberId)
            put("s", seq)
            put("a", encoded)
        }
        PartyRepository.sendRealtimePayload("voice", payload)
    }

    internal fun onRemotePacket(payload: JsonObject) {
        if (!_state.value.speakerEnabled) return
        val memberId = (payload["m"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return
        if (memberId == activeMemberId) return
        val encoded = (payload["a"] as? JsonPrimitive)?.contentOrNull ?: return
        val pcm = PartyVoiceCodec.decodePacket(encoded) ?: return
        mixer.enqueue(memberId, pcm)
        markSpeaking(memberId)
    }

    private fun markSpeaking(memberId: String) {
        scope.launch {
            speakerMarks[memberId] = clock.markNow()
            _state.update { it.copy(speakingMemberIds = it.speakingMemberIds + memberId) }
        }
    }

    private fun startDecayWatcher() {
        speakingDecayJob?.cancel()
        speakingDecayJob = scope.launch {
            while (isActive) {
                delay(200L)
                val expired = speakerMarks.filterValues { it.elapsedNow().inWholeMilliseconds > 450L }.keys
                if (expired.isNotEmpty()) {
                    expired.forEach { speakerMarks.remove(it) }
                    _state.update { it.copy(speakingMemberIds = it.speakingMemberIds - expired) }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCapture(onFrame: (ShortArray) -> Unit): Boolean {
        if (!hasPermission()) return false
        if (capturing) return true

        val minBytes = AudioRecord.getMinBufferSize(
            PartyVoiceCodec.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBytes <= 0) return false
        val frameBytes = FRAME_SAMPLES * 2
        val bufferBytes = maxOf(minBytes, frameBytes * 3)

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                PartyVoiceCodec.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes,
            )
        } catch (_: Throwable) {
            return false
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }

        val sessionId = record.audioSessionId
        val aec = if (AcousticEchoCanceler.isAvailable()) {
            runCatching { AcousticEchoCanceler.create(sessionId)?.apply { enabled = true } }.getOrNull()
        } else null
        val ns = if (NoiseSuppressor.isAvailable()) {
            runCatching { NoiseSuppressor.create(sessionId)?.apply { enabled = true } }.getOrNull()
        } else null
        val agc = if (AutomaticGainControl.isAvailable()) {
            runCatching { AutomaticGainControl.create(sessionId)?.apply { enabled = true } }.getOrNull()
        } else null

        activeRecord = record
        capturing = true
        captureThread = thread(start = true, isDaemon = true, name = "euthopiar-party-mic") {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            try {
                record.startRecording()
                val buf = ShortArray(FRAME_SAMPLES)
                while (capturing) {
                    var offset = 0
                    while (offset < FRAME_SAMPLES && capturing) {
                        val read = record.read(buf, offset, FRAME_SAMPLES - offset)
                        if (read <= 0) break
                        offset += read
                    }
                    if (offset == FRAME_SAMPLES && capturing) {
                        onFrame(buf.copyOf())
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { record.stop() }
                runCatching { aec?.release() }
                runCatching { ns?.release() }
                runCatching { agc?.release() }
                runCatching { record.release() }
                activeRecord = null
            }
        }
        return true
    }

    private fun stopCapture() {
        capturing = false
        runCatching { activeRecord?.stop() }
        captureThread?.interrupt()
        captureThread = null
    }

    private fun startPlayback(): Boolean {
        if (playing) return true
        val minBytes = AudioTrack.getMinBufferSize(
            PartyVoiceCodec.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBytes <= 0) return false
        val bufferBytes = maxOf(minBytes, FRAME_SAMPLES * 2 * 4)

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(PartyVoiceCodec.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (_: Throwable) {
            return false
        }
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            return false
        }

        playing = true
        playbackThread = thread(start = true, isDaemon = true, name = "euthopiar-party-speaker") {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            try {
                track.play()
                val silence = ShortArray(FRAME_SAMPLES)
                while (playing) {
                    val frame = mixer.nextMixedFrame()
                    if (frame != null) {
                        track.write(frame, 0, frame.size)
                    } else {
                        track.write(silence, 0, silence.size)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { track.stop() }
                runCatching { track.release() }
            }
        }
        return true
    }

    private fun stopPlayback() {
        playing = false
        playbackThread?.interrupt()
        playbackThread = null
    }
}
