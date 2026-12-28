package com.euthopiar.data.party

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.Surface
import android.view.WindowManager
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import kotlin.time.TimeMark
import kotlin.time.TimeSource

enum class PartyOverlayShape {
    PORTRAIT,
    SQUARE,
    CIRCLE,
    WIDE,
}

data class PartyVideoUiState(
    val supported: Boolean = false,
    val camEnabled: Boolean = false,
    val showSelfOnScreen: Boolean = true,
    val cinemaAutoFade: Boolean = true,
    val idleFadeEnabled: Boolean = true,
    val idleOpacity: Float = 0.35f,
    val overlayScale: Float = 1.0f,
    val overlayShape: PartyOverlayShape = PartyOverlayShape.PORTRAIT,
    val permissionDenied: Boolean = false,
    val selfFrame: ImageBitmap? = null,
    val remoteFrames: Map<String, ImageBitmap> = emptyMap(),
    val remoteCamActiveMemberIds: Set<String> = emptySet(),
)

internal sealed interface PartyVideoPacket {
    val memberId: String
    val seq: Long

    data class Frame(
        override val memberId: String,
        override val seq: Long,
        val jpegBytes: ByteArray,
    ) : PartyVideoPacket

    data class CameraOff(
        override val memberId: String,
        override val seq: Long,
    ) : PartyVideoPacket
}

internal object PartyVideoCodec {
    const val MIN_FRAME_INTERVAL_MS = 220L
    const val MAX_PACKET_BYTES = 28_000

    fun encodeFramePayload(memberId: String, seq: Long, jpegBytes: ByteArray): JsonObject = buildJsonObject {
        put("m", memberId)
        put("s", seq)
        put("on", true)
        put("v", Base64.encodeToString(jpegBytes, Base64.NO_WRAP))
    }

    fun encodeCameraOffPayload(memberId: String, seq: Long): JsonObject = buildJsonObject {
        put("m", memberId)
        put("s", seq)
        put("on", false)
    }

    fun decodePayload(payload: JsonObject): PartyVideoPacket? {
        val memberId = (payload["m"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val seq = (payload["s"] as? JsonPrimitive)?.longOrNull ?: 0L
        val on = (payload["on"] as? JsonPrimitive)?.booleanOrNull ?: true
        if (!on) return PartyVideoPacket.CameraOff(memberId = memberId, seq = seq)
        val encoded = (payload["v"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val bytes = runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull()?.takeIf {
            it.isNotEmpty() && it.size <= MAX_PACKET_BYTES
        } ?: return null
        return PartyVideoPacket.Frame(memberId = memberId, seq = seq, jpegBytes = bytes)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
object PartyVideo {
    private const val CAPTURE_WIDTH = 320
    private const val CAPTURE_HEIGHT = 240
    private const val OUTPUT_MAX_DIMENSION = 160
    private const val OUTPUT_JPEG_QUALITY = 52
    private const val MIN_CAPTURE_INTERVAL_MS = 180L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val clock = TimeSource.Monotonic
    private val camLock = Any()

    private val _state = MutableStateFlow(PartyVideoUiState())
    val state: StateFlow<PartyVideoUiState> = _state.asStateFlow()

    private var appContext: Context? = null
    private var permissionRequester: (() -> Unit)? = null
    private var pendingCallback: ((Boolean) -> Unit)? = null

    private var activePartyId: String? = null
    private var activeMemberId: String? = null
    private var userDisabledForPartyId: String? = null
    private var autoEnabledForPartyId: String? = null
    private var videoSeq = 0L
    private var lastSentMark: TimeMark? = null
    private var decayJob: Job? = null
    private val remoteMarks = mutableMapOf<String, TimeMark>()
    private val lastRemoteSeq = mutableMapOf<String, Long>()

    @Volatile
    private var capturing = false
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var lastFrameElapsedMs: Long = 0L

    fun initialize(context: Context, requestPermission: (() -> Unit)? = null) {
        appContext = context.applicationContext
        if (requestPermission != null) permissionRequester = requestPermission
        val supported = appContext?.packageManager?.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) == true
        _state.update { it.copy(supported = supported) }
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
        return ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) ==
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
        videoSeq = 0L
        lastSentMark = null
        remoteMarks.clear()
        lastRemoteSeq.clear()
        startDecayWatcher()
    }

    fun endSession() {
        disableCamera(sendOff = false)
        decayJob?.cancel()
        decayJob = null
        activePartyId = null
        activeMemberId = null
        userDisabledForPartyId = null
        autoEnabledForPartyId = null
        remoteMarks.clear()
        lastRemoteSeq.clear()
        _state.update {
            it.copy(
                camEnabled = false,
                selfFrame = null,
                remoteFrames = emptyMap(),
                remoteCamActiveMemberIds = emptySet(),
            )
        }
    }

    fun enableByDefault() {
        val partyId = activePartyId ?: return
        if (!_state.value.supported || _state.value.camEnabled || userDisabledForPartyId == partyId || autoEnabledForPartyId == partyId) return
        if (hasPermission()) {
            autoEnabledForPartyId = partyId
            enableCameraInternal()
        } else {
            requestPermission { granted ->
                scope.launch {
                    if (granted && activePartyId == partyId && userDisabledForPartyId != partyId) {
                        autoEnabledForPartyId = partyId
                        _state.update { it.copy(permissionDenied = false) }
                        enableCameraInternal()
                    } else if (!granted) {
                        _state.update { it.copy(permissionDenied = true, camEnabled = false) }
                    }
                }
            }
        }
    }

    fun toggleCamera() {
        val partyId = activePartyId ?: return
        if (!_state.value.supported) return
        if (_state.value.camEnabled) {
            userDisabledForPartyId = partyId
            disableCamera(sendOff = true)
            return
        }
        userDisabledForPartyId = null
        if (hasPermission()) {
            enableCameraInternal()
        } else {
            requestPermission { granted ->
                scope.launch {
                    if (granted) {
                        _state.update { it.copy(permissionDenied = false) }
                        enableCameraInternal()
                    } else {
                        _state.update { it.copy(permissionDenied = true, camEnabled = false) }
                    }
                }
            }
        }
    }

    fun setShowSelfOnScreen(show: Boolean) {
        _state.update { it.copy(showSelfOnScreen = show) }
    }

    fun setCinemaAutoFade(autoFade: Boolean) {
        _state.update { it.copy(cinemaAutoFade = autoFade, idleFadeEnabled = autoFade) }
    }

    fun setIdleFadeEnabled(enabled: Boolean) {
        _state.update { it.copy(idleFadeEnabled = enabled, cinemaAutoFade = enabled) }
    }

    fun setIdleOpacity(opacity: Float) {
        _state.update { it.copy(idleOpacity = opacity.coerceIn(0.10f, 1.0f)) }
    }

    fun setOverlayScale(scale: Float) {
        _state.update { it.copy(overlayScale = scale.coerceIn(0.30f, 1.80f)) }
    }

    fun setOverlayShape(shape: PartyOverlayShape) {
        _state.update { it.copy(overlayShape = shape) }
    }

    private fun enableCameraInternal() {
        if (activePartyId == null) return
        if (startCameraCapture { jpeg, preview -> onLocalFrame(jpeg, preview) }) {
            _state.update { it.copy(camEnabled = true, permissionDenied = false) }
        }
    }

    private fun disableCamera(sendOff: Boolean) {
        stopCameraCapture()
        val memberId = activeMemberId
        if (sendOff && memberId != null && activePartyId != null) {
            val payload = PartyVideoCodec.encodeCameraOffPayload(memberId, ++videoSeq)
            PartyRepository.sendRealtimePayload("video", payload)
        }
        _state.update { it.copy(camEnabled = false, selfFrame = null) }
    }

    private fun onLocalFrame(jpegBytes: ByteArray, preview: ImageBitmap?) {
        if (preview != null) {
            _state.update { it.copy(selfFrame = preview) }
        }
        val memberId = activeMemberId ?: return
        val mark = lastSentMark
        if (mark != null && mark.elapsedNow().inWholeMilliseconds < PartyVideoCodec.MIN_FRAME_INTERVAL_MS) {
            return
        }
        if (jpegBytes.size > PartyVideoCodec.MAX_PACKET_BYTES) return
        lastSentMark = clock.markNow()
        val payload = PartyVideoCodec.encodeFramePayload(memberId, ++videoSeq, jpegBytes)
        PartyRepository.sendRealtimePayload("video", payload)
    }

    internal fun onRemotePacket(payload: JsonObject) {
        val packet = PartyVideoCodec.decodePayload(payload) ?: return
        if (packet.memberId == activeMemberId) return
        scope.launch {
            val prevSeq = lastRemoteSeq[packet.memberId]
            if (prevSeq != null && packet.seq <= prevSeq) return@launch
            lastRemoteSeq[packet.memberId] = packet.seq
            when (packet) {
                is PartyVideoPacket.CameraOff -> {
                    remoteMarks.remove(packet.memberId)
                    lastRemoteSeq.remove(packet.memberId)
                    _state.update {
                        it.copy(
                            remoteFrames = it.remoteFrames - packet.memberId,
                            remoteCamActiveMemberIds = it.remoteCamActiveMemberIds - packet.memberId,
                        )
                    }
                }
                is PartyVideoPacket.Frame -> {
                    val bmp = BitmapFactory.decodeByteArray(packet.jpegBytes, 0, packet.jpegBytes.size)
                        ?.asImageBitmap() ?: return@launch
                    remoteMarks[packet.memberId] = clock.markNow()
                    _state.update {
                        it.copy(
                            remoteFrames = it.remoteFrames + (packet.memberId to bmp),
                            remoteCamActiveMemberIds = it.remoteCamActiveMemberIds + packet.memberId,
                        )
                    }
                }
            }
        }
    }

    private fun startDecayWatcher() {
        decayJob?.cancel()
        decayJob = scope.launch {
            while (isActive) {
                delay(1_000L)
                val expired = remoteMarks.filterValues { it.elapsedNow().inWholeMilliseconds > 4_000L }.keys
                if (expired.isNotEmpty()) {
                    expired.forEach {
                        remoteMarks.remove(it)
                        lastRemoteSeq.remove(it)
                    }
                    _state.update {
                        it.copy(
                            remoteFrames = it.remoteFrames - expired,
                            remoteCamActiveMemberIds = it.remoteCamActiveMemberIds - expired,
                        )
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCameraCapture(onFrame: (ByteArray, ImageBitmap?) -> Unit): Boolean {
        val ctx = appContext ?: return false
        if (!hasPermission()) return false
        val manager = ctx.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return false

        synchronized(camLock) {
            if (capturing) return true
            val selection = selectCamera(manager) ?: return false
            val cameraId = selection.first
            val isFront = selection.second
            val sensorOrientation = selection.third

            val thread = HandlerThread("euthopiar-party-cam").apply { start() }
            val handler = Handler(thread.looper)
            val reader = ImageReader.newInstance(CAPTURE_WIDTH, CAPTURE_HEIGHT, ImageFormat.YUV_420_888, 2)
            reader.setOnImageAvailableListener({ r ->
                val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastFrameElapsedMs < MIN_CAPTURE_INTERVAL_MS) return@setOnImageAvailableListener
                    lastFrameElapsedMs = now
                    val rotation = computeRotationDegrees(ctx, isFront, sensorOrientation)
                    val encoded = encodeImageToJpeg(image, rotation, isFront) ?: return@setOnImageAvailableListener
                    onFrame(encoded.first, encoded.second)
                } finally {
                    image.close()
                }
            }, handler)

            cameraThread = thread
            cameraHandler = handler
            imageReader = reader
            capturing = true

            runCatching {
                manager.openCamera(
                    cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            if (!capturing) {
                                runCatching { camera.close() }
                                return
                            }
                            cameraDevice = camera
                            val surface = reader.surface
                            runCatching {
                                @Suppress("DEPRECATION")
                                camera.createCaptureSession(
                                    listOf(surface),
                                    object : CameraCaptureSession.StateCallback() {
                                        override fun onConfigured(session: CameraCaptureSession) {
                                            if (!capturing) {
                                                session.close()
                                                return
                                            }
                                            captureSession = session
                                            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                                addTarget(surface)
                                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                            }.build()
                                            runCatching { session.setRepeatingRequest(req, null, handler) }
                                        }
                                        override fun onConfigureFailed(session: CameraCaptureSession) {
                                            stopCameraCapture()
                                        }
                                    },
                                    handler,
                                )
                            }.onFailure { stopCameraCapture() }
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            camera.close()
                            stopCameraCapture()
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            camera.close()
                            stopCameraCapture()
                        }
                    },
                    handler,
                )
            }.onFailure {
                stopCameraCapture()
                return false
            }
            return true
        }
    }

    private fun stopCameraCapture() {
        synchronized(camLock) {
            capturing = false
            runCatching { captureSession?.close() }
            captureSession = null
            runCatching { cameraDevice?.close() }
            cameraDevice = null
            runCatching { imageReader?.close() }
            imageReader = null
            runCatching { cameraThread?.quitSafely() }
            cameraThread = null
            cameraHandler = null
        }
    }

    private fun selectCamera(manager: CameraManager): Triple<String, Boolean, Int>? {
        val ids = runCatching { manager.cameraIdList }.getOrNull() ?: return null
        var fallback: Triple<String, Boolean, Int>? = null
        for (id in ids) {
            val chars = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
                return Triple(id, true, orientation)
            }
            if (fallback == null) {
                fallback = Triple(id, false, orientation)
            }
        }
        return fallback
    }

    @Suppress("DEPRECATION")
    private fun computeRotationDegrees(ctx: Context, isFront: Boolean, sensorOrientation: Int): Int {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val displayRotation = wm?.defaultDisplay?.rotation ?: Surface.ROTATION_0
        val deviceDegrees = when (displayRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return if (isFront) {
            (sensorOrientation + deviceDegrees) % 360
        } else {
            (sensorOrientation - deviceDegrees + 360) % 360
        }
    }

    private fun yuv420ToNv21(image: Image): ByteArray {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val nv21 = ByteArray(ySize + ySize / 2)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        var pos = 0
        if (yPixelStride == 1 && yRowStride == width) {
            yBuffer.get(nv21, 0, ySize)
            pos = ySize
        } else {
            val rowBuf = ByteArray(yRowStride)
            for (row in 0 until height) {
                val len = minOf(yRowStride, yBuffer.remaining())
                yBuffer.get(rowBuf, 0, len)
                if (yPixelStride == 1) {
                    System.arraycopy(rowBuf, 0, nv21, pos, width)
                    pos += width
                } else {
                    for (col in 0 until width) {
                        nv21[pos++] = rowBuf[col * yPixelStride]
                    }
                }
            }
        }

        val chromaHeight = height / 2
        val chromaWidth = width / 2
        val uRowStride = uPlane.rowStride
        val vRowStride = vPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vPixelStride = vPlane.pixelStride

        val uRow = ByteArray(uRowStride)
        val vRow = ByteArray(vRowStride)
        for (row in 0 until chromaHeight) {
            val uLen = minOf(uRowStride, uBuffer.remaining())
            val vLen = minOf(vRowStride, vBuffer.remaining())
            uBuffer.get(uRow, 0, uLen)
            vBuffer.get(vRow, 0, vLen)
            for (col in 0 until chromaWidth) {
                val vIdx = col * vPixelStride
                val uIdx = col * uPixelStride
                nv21[pos++] = if (vIdx < vLen) vRow[vIdx] else 128.toByte()
                nv21[pos++] = if (uIdx < uLen) uRow[uIdx] else 128.toByte()
            }
        }
        return nv21
    }

    private fun encodeImageToJpeg(image: Image, rotationDegrees: Int, mirror: Boolean): Pair<ByteArray, ImageBitmap>? {
        val nv21 = yuv420ToNv21(image)

        val yuv = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
        val rawOut = ByteArrayOutputStream()
        yuv.compressToJpeg(Rect(0, 0, image.width, image.height), 75, rawOut)
        val rawBytes = rawOut.toByteArray()
        val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return null

        val matrix = Matrix().apply {
            if (rotationDegrees != 0) postRotate(rotationDegrees.toFloat())
            if (mirror) postScale(-1f, 1f)
        }
        val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (rotated != decoded) decoded.recycle()

        val scale = OUTPUT_MAX_DIMENSION.toFloat() / maxOf(rotated.width, rotated.height).coerceAtLeast(1)
        val targetW = (rotated.width * scale).toInt().coerceAtLeast(1)
        val targetH = (rotated.height * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(rotated, targetW, targetH, true)
        if (scaled != rotated) rotated.recycle()

        val jpegOut = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, OUTPUT_JPEG_QUALITY, jpegOut)
        val finalBytes = jpegOut.toByteArray()
        return finalBytes to scaled.asImageBitmap()
    }
}
