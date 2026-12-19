package com.aipro.camera.engine

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.ColorSpace
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.MediaCodecList
import android.media.MediaCodecInfo
import android.media.MediaRecorder
import android.graphics.YuvImage
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.util.Range
import android.view.Surface
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import com.aipro.camera.capture.AspectRatioOption
import com.aipro.camera.capture.CropRect
import com.aipro.camera.capture.RatioSizing
import com.aipro.camera.discovery.CameraCapabilities
import com.aipro.camera.discovery.CameraDescriptor
import com.aipro.camera.discovery.CapabilityProbe
import com.aipro.camera.discovery.SizeInfo
import com.aipro.camera.manual.CaptureRequestApplier
import com.aipro.camera.manual.FlashMode
import com.aipro.camera.manual.ManualSettings
import com.aipro.camera.preview.PreviewGeometry
import com.aipro.camera.preview.PreviewMath
import com.aipro.camera.preview.PreviewTransform
import com.aipro.camera.video.VideoProfileSelector
import com.aipro.common.AiproLog
import com.aipro.common.CaptureMode
import com.aipro.common.Facing
import com.aipro.common.LensType
import com.aipro.common.ShootingPurpose
import com.aipro.nativebridge.NativeMath
import com.aipro.nativebridge.NativeMultiFrame
import kotlinx.coroutines.CompletableDeferred
import com.aipro.camera.stabilizer.VisualHorizonEstimator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Stage 1 Camera2 engine.
 *
 * Responsibilities (spec section 3, "Camera Core"): device discovery, lens switching, preview,
 * still capture (JPEG + optional RAW/DNG), video recording, manual controls and RAW support probing.
 * Everything is driven on a private HandlerThread; public API is main-safe and suspend-based.
 */
class CameraController(context: Context) {

    companion object {
        private const val TAG = "Controller"
        /**
         * Upper bound for a single-frame capture. 50 MP JPEG (8160×6120) is a special Samsung HAL
         * mode: requesting it in a normal session makes the capture time out, so the default tops out
         * at 12.5 MP and the user keeps a fast, reliable shutter.
         */
        private const val MAX_STILL_PIXELS = 12_500_000L

        private const val CAPTURE_TIMEOUT_MS = 12_000L
        private const val CONVERGENCE_TIMEOUT_MS = 160L
        private const val MIN_RECORDING_READY_MS = 1_200L

        // Storage layout from spec section 12.
        const val ORIGINAL_IMAGE_DIR = "Pictures/AIProCamera/Original"
        const val ENHANCED_IMAGE_DIR = "Pictures/AIProCamera/Enhanced"
        const val ORIGINAL_VIDEO_DIR = "Pictures/AIProCamera/Video/Original"
        const val ENHANCED_VIDEO_DIR = "Pictures/AIProCamera/Video/Enhanced"
    }

    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("AiproCamera").apply { start() }
    private val handler = Handler(thread.looper)

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    val state: StateFlow<EngineState> = _state.asStateFlow()

    private val _frameInfo = MutableStateFlow(FrameInfo())
    val frameInfo: StateFlow<FrameInfo> = _frameInfo.asStateFlow()

    /** Optional copied luma frames for app-layer on-device inference; never run AI on the camera callback thread. */
    @Volatile
    var horizonAiEnabled: Boolean = false

    @Volatile
    var onHorizonLumaFrame: ((bytes: ByteArray, width: Int, height: Int, rowStride: Int, pixelStride: Int, timestampNanos: Long) -> Unit)? = null

    private val horizonEstimator = VisualHorizonEstimator()
    private val _visualHorizon = MutableStateFlow(VisualHorizonEstimator.Estimate())
    /** Camera-frame visual estimate; confidence-gated and intentionally separate from sensor roll. */
    val visualHorizon: StateFlow<VisualHorizonEstimator.Estimate> = _visualHorizon.asStateFlow()
    @Volatile private var lastVisualHorizonAnalysisNanos = 0L
    @Volatile private var lastAiHorizonFrameNanos = 0L

    private val _previewGeometry = MutableStateFlow<PreviewGeometry?>(null)
    val previewGeometry: StateFlow<PreviewGeometry?> = _previewGeometry.asStateFlow()

    private val _activeCamera = MutableStateFlow<ActiveCamera?>(null)
    val activeCamera: StateFlow<ActiveCamera?> = _activeCamera.asStateFlow()

    private val _lastMessage = MutableStateFlow<String?>(null)
    val lastMessage: StateFlow<String?> = _lastMessage.asStateFlow()

    private val capabilityCache = LinkedHashMap<String, CameraCapabilities>()

    private var cameraId: String? = null
    private var device: CameraDevice? = null
    private val cameraOpenMutex = kotlinx.coroutines.sync.Mutex()
    @Volatile private var session: CameraCaptureSession? = null
    private var repeatingRequest: CaptureRequest? = null
    private var characteristics: CameraCharacteristics? = null

    private var previewTexture: SurfaceTexture? = null
    /** Current framing ratio for stills (video uses the same option, native sizes only). */
    @Volatile
    private var stillAspect: AspectRatioOption = AspectRatioOption.RATIO_4_3

    val aspectRatio: AspectRatioOption get() = stillAspect

    /**
     * Action mode (삼성 "액션 캠"): platform video stabilisation + optical stabilisation with a small
     * digital crop. It is real EIS/OIS requested through Camera2 — nothing is simulated.
     */
    @Volatile
    var actionMode: Boolean = false
        private set

    fun setActionMode(enabled: Boolean) {
        if (actionMode == enabled) return
        actionMode = enabled
        if (enabled) {
            actionReferenceSet = false
            actionPitchDegrees = 0f
            actionYawDegrees = 0f
            actionFilteredPitch = 0f
            actionFilteredYaw = 0f
            actionPitchVelocity = 0f
            actionYawVelocity = 0f
            actionPreviousTargetPitch = 0f
            actionPreviousTargetYaw = 0f
            actionLastSensorTimestampNanos = 0L
            actionPredictedPitch = 0f
            actionPredictedYaw = 0f
        }
        handler.post {
            if (device != null) recreateSession()
        }
    }

    /** Extra zoom that action mode adds so the stabiliser has room to move the crop window. */
    private fun actionCropZoom(): Float = if (actionMode) 1.25f else 1f

    /** Sensor pose drives a bounded crop-window offset while the encoder canvas stays fixed. */
    fun setActionMotion(pitchDegrees: Float, yawDegrees: Float, timestampNanos: Long = System.nanoTime()) {
        // Camera2 constrained-high-speed sessions reject ordinary setRepeatingRequest updates.
        // Their fixed high-speed burst path keeps recording stable; sensor-driven crop resumes
        // for regular frame rates.
        if (!actionMode || mode != CaptureMode.VIDEO || recordingHighSpeed) return
        // Do not stack our sensor-driven crop updates on top of Camera2 EIS. The two
        // independent correction loops fight each other and create visible shake.
        val stabilizationModes = characteristics?.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
        if (stabilizationModes?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true) return
        if (!pitchDegrees.isFinite() || !yawDegrees.isFinite()) return
        if (!actionReferenceSet) {
            actionReferencePitch = pitchDegrees
            actionReferenceYaw = yawDegrees
            actionReferenceSet = true
        }
        actionPitchDegrees = pitchDegrees
        actionYawDegrees = yawDegrees
        val targetPitch = normalizeMotionDelta(pitchDegrees - actionReferencePitch)
        val targetYaw = normalizeMotionDelta(yawDegrees - actionReferenceYaw)
        // Smooth sensor noise without adding a full-frame delay; camera requests still update at 60 Hz.
        val dt = if (actionLastSensorTimestampNanos > 0L && timestampNanos > actionLastSensorTimestampNanos) {
            ((timestampNanos - actionLastSensorTimestampNanos) / 1_000_000_000f).coerceIn(0.001f, 0.1f)
        } else {
            1f / 60f
        }
        val pitchRate = (normalizeMotionDelta(targetPitch - actionPreviousTargetPitch) / dt)
            .coerceIn(-240f, 240f)
        val yawRate = (normalizeMotionDelta(targetYaw - actionPreviousTargetYaw) / dt)
            .coerceIn(-240f, 240f)
        // Time-based filtering keeps the same response at 100 Hz and 400 Hz sensor rates.
        // A short velocity prediction compensates sensor-to-camera pipeline latency.
        val velocityAlpha = 1f - kotlin.math.exp((-dt / 0.055f).toDouble()).toFloat()
        val positionAlpha = 1f - kotlin.math.exp((-dt / 0.022f).toDouble()).toFloat()
        actionPitchVelocity += (pitchRate - actionPitchVelocity) * velocityAlpha
        actionYawVelocity += (yawRate - actionYawVelocity) * velocityAlpha
        actionFilteredPitch += normalizeMotionDelta(targetPitch - actionFilteredPitch) * positionAlpha
        actionFilteredYaw += normalizeMotionDelta(targetYaw - actionFilteredYaw) * positionAlpha
        actionPreviousTargetPitch = targetPitch
        actionPreviousTargetYaw = targetYaw
        actionLastSensorTimestampNanos = timestampNanos
        actionPredictedPitch = actionFilteredPitch + actionPitchVelocity * 0.024f
        actionPredictedYaw = actionFilteredYaw + actionYawVelocity * 0.024f
        val now = System.nanoTime()
        if (now - lastActionRequestNanos < 16_666_667L) return
        lastActionRequestNanos = now
        handler.post { if (actionMode && mode == CaptureMode.VIDEO) applyRepeatingRequest() }
    }

    /**
     * Live roll reported by the horizon lock, in degrees. Read when a still is written so the saved
     * image is leveled exactly like the preview the user framed.
     */
    @Volatile
    var horizonRollDegrees: Float = 0f
        private set

    fun setHorizonRoll(degrees: Float) {
        horizonRollDegrees = degrees
    }

    @Volatile
    private var horizonLockEnabled: Boolean = false

    fun setHorizonLockEnabled(enabled: Boolean) {
        horizonLockEnabled = enabled
    }

    /** Capture flash mode; only meaningful when the camera reports a flash unit. */
    @Volatile
    var flashMode: FlashMode = FlashMode.OFF
        private set

    fun setFlashMode(mode: FlashMode) {
        if (flashMode == mode) return
        flashMode = mode
        // Re-apply the repeating request so the change is visible in the preview immediately.
        if (device != null) handler.post { recreateSession() }
    }

    private var previewSurface: Surface? = null

    /** False when the preview surface belongs to the real-time GL chain (it releases it itself). */
    private var previewSurfaceOwnedByEngine = true
    private var previewSize: Size = Size(1280, 720)
    private var viewSize: Size = Size(1080, 2400)

    private var readersCameraId: String? = null
    private var jpegReader: android.media.ImageReader? = null
    private var rawReader: android.media.ImageReader? = null
    private var analysisReader: android.media.ImageReader? = null
    private var multiFrameReader: android.media.ImageReader? = null
    private var multiFrameSize: Size = Size(4000, 3000)
    private var pendingYuvFrame: kotlinx.coroutines.CompletableDeferred<YuvFrame>? = null
    private var stillSize: Size = Size(4000, 3000)
    @Volatile private var preferredStillSize: SizeInfo? = null
    @Volatile private var selectedStillFormat: StillFormat = StillFormat.JPEG
    private var stillReaderImageFormat: Int = ImageFormat.JPEG
    /** True when the selected JPEG exists only in Camera2's maximum-resolution pixel mode. */
    @Volatile private var maximumResolutionPhotoSelected: Boolean = false

    private var mode: CaptureMode = CaptureMode.PHOTO
    private var manual = ManualSettings()

    /** Aspect ratio of the session's output streams; the sensor crop must use exactly this ratio. */
    private val streamAspect: Float
        get() = when {
            mode == CaptureMode.VIDEO && recorderSize != null && recorderSize!!.width > 0 ->
                recorderSize!!.width.toFloat() / recorderSize!!.height
            previewSize.width > 0 && previewSize.height > 0 ->
                previewSize.width.toFloat() / previewSize.height
            else -> 4f / 3f
        }

    private var recorder: MediaRecorder? = null
    /** Cache the exact Surface returned after prepare(); Camera2 session and request must share it. */
    @Volatile private var recorderSurface: Surface? = null
    private var recorderTarget: SinkTarget? = null
    private var recorderSize: Size? = null
    /** Normal preview size to restore after a constrained-high-speed session. */
    private var previewSizeBeforeHighSpeed: Size? = null
    @Volatile private var preferredVideoSize: SizeInfo? = null
    @Volatile private var preferredVideoFps: Int = 60
    @Volatile private var recordingHighSpeed: Boolean = false
    @Volatile private var recordingFps: Int = 30
    @Volatile private var recordingCodecLabel: String = "H.264"
    @Volatile private var requestedDynamicRangeProfile: Long = DynamicRangeProfiles.STANDARD
    @Volatile private var recordingDynamicRangeProfile: Long = DynamicRangeProfiles.STANDARD
    @Volatile private var videoFlatLogEnabled: Boolean = false
    @Volatile private var actionPitchDegrees: Float = 0f
    @Volatile private var actionYawDegrees: Float = 0f
    @Volatile private var actionReferencePitch: Float = 0f
    @Volatile private var actionReferenceYaw: Float = 0f
    @Volatile private var actionFilteredPitch: Float = 0f
    @Volatile private var actionFilteredYaw: Float = 0f
    @Volatile private var actionPitchVelocity: Float = 0f
    @Volatile private var actionYawVelocity: Float = 0f
    @Volatile private var actionPreviousTargetPitch: Float = 0f
    @Volatile private var actionPreviousTargetYaw: Float = 0f
    @Volatile private var actionLastSensorTimestampNanos: Long = 0L
    @Volatile private var actionPredictedPitch: Float = 0f
    @Volatile private var actionPredictedYaw: Float = 0f
    @Volatile private var actionReferenceSet: Boolean = false
    @Volatile private var lastActionRequestNanos: Long = 0L
    private var recordStartedAt = 0L
    @Volatile private var videoCaptureFrameCount = 0L

    @Volatile private var lastResult: CaptureResult? = null
    @Volatile private var pendingStill: PendingStill? = null

    private val closing = AtomicBoolean(false)

    /** Last view size the preview was attached with, so repeated layout passes do not rebuild. */
    private var lastAttachedViewSize: android.util.Size? = null

    /** Display rotation in degrees, pushed in by the UI so JPEG orientation is always correct. */
    @Volatile private var displayRotationDegrees = 0

    /** Surfaces that belong to the *current* capture session; requests may only target these. */
    private val sessionSurfaces = mutableSetOf<Surface>()

    // ---------------------------------------------------------------- discovery

    /** Reads every camera the device exposes. Never cached across camera service restarts. */
    fun discoverCameras(): List<CameraDescriptor> {
        val result = mutableListOf<CameraDescriptor>()
        runCatching {
            manager.cameraIdList.forEach { id ->
                val caps = capabilities(id) ?: return@forEach
                result += CapabilityProbe.descriptor(caps)
            }
        }.onFailure { AiproLog.e(TAG, "camera discovery failed", it) }
        // Ultra-wide first for rear cameras, matching how camera apps order lenses left to right.
        return result.sortedWith(
            compareBy<CameraDescriptor> { if (it.facing == Facing.BACK) 0 else 1 }
                .thenBy { it.equivalentFocalLength35mm ?: 0.0 },
        )
    }

    fun capabilities(cameraId: String): CameraCapabilities? {
        capabilityCache[cameraId]?.let { return it }
        return runCatching {
            val characteristics = manager.getCameraCharacteristics(cameraId)
            CapabilityProbe.probe(cameraId, characteristics).also { capabilityCache[cameraId] = it }
        }.getOrNull()
    }

    fun allCapabilities(): List<CameraCapabilities> = discoverCameras().mapNotNull { capabilities(it.cameraId) }

    // ------------------------------------------------------------------ preview

    /**
     * Binds the UI SurfaceTexture. A view layout-size change is NOT a camera-stream change:
     * keep the same Surface and capture session unless the SurfaceTexture or requested buffer
     * resolution actually changes. The old code compared viewWidth/viewHeight and rebuilt the
     * CameraCaptureSession during normal Compose remeasurement, which made the shutter race a null
     * session ("프리뷰 세션이 준비되지 않았습니다").
     */
    fun attachPreviewTexture(texture: SurfaceTexture, viewWidth: Int, viewHeight: Int) {
        viewSize = Size(viewWidth.coerceAtLeast(1), viewHeight.coerceAtLeast(1))
        val id = cameraId ?: run {
            previewTexture = texture
            return
        }
        val caps = capabilities(id) ?: run {
            previewTexture = texture
            return
        }

        val newPreviewSize = choosePreviewSize(caps, viewSize)
        val surfaceChanged = previewTexture !== texture ||
            previewSurface == null ||
            !previewSurfaceOwnedByEngine
        val streamChanged = newPreviewSize != previewSize

        previewTexture = texture
        lastAttachedViewSize = viewSize
        if (streamChanged) previewSize = newPreviewSize
        if (surfaceChanged || streamChanged) {
            texture.setDefaultBufferSize(previewSize.width, previewSize.height)
        }
        if (surfaceChanged) {
            if (previewSurfaceOwnedByEngine) previewSurface?.release()
            previewSurface = Surface(texture)
            previewSurfaceOwnedByEngine = true
        }

        updateGeometry(caps)
        if (device != null && (surfaceChanged || streamChanged || session == null)) {
            handler.post {
                if (session == null) createSessionIfReady() else recreateSession()
            }
        }
    }

    /**
     * Binds an externally owned [surface] as the preview target. Used by the real-time GL chain
     * (LivePreviewProcessor), which owns the EGL window surface; the engine only feeds it.
     */
    fun attachPreviewSurface(surface: Surface, viewWidth: Int, viewHeight: Int) {
        viewSize = Size(viewWidth.coerceAtLeast(1), viewHeight.coerceAtLeast(1))
        val id = cameraId ?: return
        val caps = capabilities(id) ?: return
        val newPreviewSize = choosePreviewSize(caps, viewSize)
        val surfaceChanged = previewSurface !== surface || previewSurfaceOwnedByEngine
        val streamChanged = newPreviewSize != previewSize

        if (streamChanged) previewSize = newPreviewSize
        if (surfaceChanged) {
            if (previewSurfaceOwnedByEngine) previewSurface?.release()
            previewSurface = surface
            previewSurfaceOwnedByEngine = false
        }
        previewTexture = null
        updateGeometry(caps)
        if (device != null && (surfaceChanged || streamChanged || session == null)) {
            handler.post {
                if (session == null) createSessionIfReady() else recreateSession()
            }
        }
    }

    fun detachPreviewTexture() {
        if (previewSurfaceOwnedByEngine) previewSurface?.release()
        previewSurface = null
        previewSurfaceOwnedByEngine = true
        previewTexture = null
    }

    /** Detach without releasing: the GL chain still owns the surface until it is stopped. */
    fun detachPreviewSurface() {
        previewSurface = null
        previewSurfaceOwnedByEngine = true
        previewTexture = null
    }

    /**
     * Preview stream size.
     *
     * It is chosen in **sensor (landscape) orientation** and capped at ~2 MP. Matching the *view*
     * aspect instead produced square 2992×2992 / 2880×2992 streams on the Flip 6 (the HAL advertises
     * 1:1 preview sizes), which squashed the preview and, worse, ate so much bandwidth that JPEG
     * captures timed out.
     */
    private fun choosePreviewSize(caps: CameraCapabilities, view: Size): Size {
        // The stream aspect must equal the still stream aspect *and* the framing ratio, otherwise the
        // single SCALER_CROP_REGION either stretches a stream or forces a big crop. So: pick a preview
        // size whose ratio matches the still/ratio exactly, largest area first, capped at ~2.4 MP.
        val landscape = caps.previewSizes.map { size ->
            if (size.width >= size.height) size else SizeInfo(size.height, size.width)
        }
        val inRange = landscape.filter { size ->
            val area = size.width.toLong() * size.height
            area in 500_000L..3_000_000L
        }
        val target = if (stillSize.width > 0 && stillSize.height > 0) {
            stillSize.width.toDouble() / stillSize.height
        } else {
            stillAspect.ratio.toDouble()
        }
        // 1) exact ratio match (<=2%), biggest first  2) otherwise the closest ratio
        val exact = inRange.filter { size ->
            kotlin.math.abs(size.width.toDouble() / size.height - target) / target <= 0.02
        }
        val best = exact.maxByOrNull { it.width.toLong() * it.height }
            ?: inRange.minByOrNull { size ->
                kotlin.math.abs(size.width.toDouble() / size.height - target) / target
            }
            ?: SizeInfo(1280, 720)
        AiproLog.i(
            TAG,
            "preview size ${best.width}x${best.height} (aspect %.3f) for still %dx%d (aspect %.3f, ratio %s)"
                .format(
                    best.width.toDouble() / best.height,
                    stillSize.width, stillSize.height, target, stillAspect.label,
                ),
        )
        return Size(best.width, best.height)
    }

    private fun updateGeometry(caps: CameraCapabilities) {
        val geometry = PreviewTransform.compute(
            bufferWidth = previewSize.width,
            bufferHeight = previewSize.height,
            viewWidth = viewSize.width,
            viewHeight = viewSize.height,
            sensorOrientation = caps.sensorOrientation,
            displayRotationDegrees = displayRotationDegrees,
            facingFront = caps.facing == Facing.FRONT,
        )
        _previewGeometry.value = geometry
    }

    // ------------------------------------------------------------- open / close

    suspend fun openCamera(id: String) = cameraOpenMutex.withLock {
        if (cameraId == id && device != null) return@withLock
        closeSession()
        closeDevice()
        val caps = capabilities(id) ?: run {
            _state.value = EngineState.Error("카메라 $id 정보를 읽을 수 없습니다")
            return@withLock
        }
        if (selectedStillFormat == StillFormat.HEIF && caps.heifSizes.isEmpty()) {
            selectedStillFormat = StillFormat.JPEG
        }
        characteristics = manager.getCameraCharacteristics(id)
        cameraId = id
        _state.value = EngineState.Opening(id)
        stillSize = chooseStillSize(caps)
        previewSize = choosePreviewSize(caps, viewSize)
        alignStillToPreview(caps)
        previewTexture?.setDefaultBufferSize(previewSize.width, previewSize.height)
        updateGeometry(caps)
        manual = ManualSettings.auto(caps.maxDigitalZoom)
        // A SurfaceTexture may report available and then resized immediately. Serialize open calls
        // so the second callback cannot close the first camera while its session is being created.
        previewTexture?.let { texture ->
            if (previewSurfaceOwnedByEngine) previewSurface?.release()
            previewSurface = Surface(texture)
            previewSurfaceOwnedByEngine = true
            lastAttachedViewSize = viewSize
        }
        publishActiveCamera(caps)
        val opened = runCatching { openDeviceSuspend(id) }
        opened.onFailure {
            _state.value = EngineState.Error("카메라를 열 수 없습니다: ${it.message}", it)
            AiproLog.e(TAG, "openCamera($id) failed", it)
            return@withLock
        }
        createSessionIfReady()
    }

    /**
     * A request carries exactly one `SCALER_CROP_REGION` for all of its streams, so the preview and
     * still streams must share an aspect ratio - otherwise the driver stretches one of them. If the
     * selected ratio's JPEG size does not match the preview stream, the still size follows the stream
     * and the framing ratio is applied when the JPEG is written (and by the preview clip box).
     */
    private fun stillOutputSizes(caps: CameraCapabilities): List<SizeInfo> =
        if (selectedStillFormat == StillFormat.HEIF) caps.heifSizes else (caps.jpegSizes.ifEmpty { caps.yuvSizes })

    private fun alignStillToPreview(caps: CameraCapabilities) {
        // Maximum-resolution JPEG outputs are configured in a dedicated still-only session.
        if (maximumResolutionPhotoSelected) return
        if (previewSize.width <= 0 || stillSize.width <= 0) return
        val preview = previewSize.width.toFloat() / previewSize.height
        val still = stillSize.width.toFloat() / stillSize.height
        if (kotlin.math.abs(preview - still) / preview <= 0.02f) return
        val sizes = stillOutputSizes(caps)
        val plan = RatioSizing.planRatio(sizes, preview, MAX_STILL_PIXELS) ?: return
        AiproLog.i(
            TAG,
            "${selectedStillFormat} still size aligned to preview stream: ${stillSize.width}x${stillSize.height} → " +
                "${plan.outputWidth}x${plan.outputHeight} (stream aspect %.3f)".format(preview),
        )
        stillSize = Size(plan.streamSize.width, plan.streamSize.height)
    }

    /** Lists only real output sizes advertised for the selected still-image format. */
    fun photoResolutionOptions(): List<SizeInfo> {
        val caps = cameraId?.let { capabilities(it) } ?: return emptyList()
        val standard = stillOutputSizes(caps).filter { size ->
            size.width.toLong() * size.height <= MAX_STILL_PIXELS &&
                kotlin.math.abs(size.width.toDouble() / size.height - stillAspect.ratio) / stillAspect.ratio <= 0.02
        }
        val maximum = if (selectedStillFormat == StillFormat.JPEG) {
            caps.maximumResolutionJpegSizes.filter { size ->
                kotlin.math.abs(size.width.toDouble() / size.height - stillAspect.ratio) / stillAspect.ratio <= 0.02
            }
        } else emptyList()
        return (standard + maximum).distinct().sortedByDescending { it.width.toLong() * it.height }
    }

    fun selectedPhotoResolution(): SizeInfo =
        preferredStillSize?.takeIf { it in photoResolutionOptions() }
            ?: SizeInfo(stillSize.width, stillSize.height)

    fun selectedStillFormat(): StillFormat = selectedStillFormat

    fun setStillFormat(format: StillFormat): Boolean {
        if (mode != CaptureMode.PHOTO || format == StillFormat.JPEG_R) return false
        val caps = cameraId?.let { capabilities(it) } ?: return false
        if (format == StillFormat.HEIF && caps.heifSizes.isEmpty()) return false
        if (selectedStillFormat == format) return true
        val oldStill = stillSize
        val oldPreview = previewSize
        selectedStillFormat = format
        preferredStillSize = null
        maximumResolutionPhotoSelected = false
        stillSize = chooseStillSize(caps)
        previewSize = choosePreviewSize(caps, viewSize)
        alignStillToPreview(caps)
        previewTexture?.setDefaultBufferSize(previewSize.width, previewSize.height)
        updateGeometry(caps)
        publishActiveCamera(caps)
        if (device != null && mode == CaptureMode.PHOTO) {
            handler.post {
                if (oldStill != stillSize || oldPreview != previewSize || stillReaderImageFormat != imageFormatForStillFormat()) {
                    recreateSession()
                } else {
                    applyRepeatingRequest()
                }
            }
        }
        return true
    }

    fun isMaximumResolutionPhotoSelected(): Boolean = maximumResolutionPhotoSelected

    fun setPhotoResolution(size: SizeInfo): Boolean {
        if (size !in photoResolutionOptions()) return false
        val caps = cameraId?.let { capabilities(it) } ?: return false
        preferredStillSize = size
        val oldStill = stillSize
        val oldPreview = previewSize
        maximumResolutionPhotoSelected = selectedStillFormat == StillFormat.JPEG &&
            size in caps.maximumResolutionJpegSizes
        stillSize = Size(size.width, size.height)
        previewSize = choosePreviewSize(caps, viewSize)
        alignStillToPreview(caps)
        previewTexture?.setDefaultBufferSize(previewSize.width, previewSize.height)
        updateGeometry(caps)
        publishActiveCamera(caps)
        if (device != null && mode == CaptureMode.PHOTO) {
            handler.post {
                if (oldStill != stillSize || oldPreview != previewSize) recreateSession()
                else applyRepeatingRequest()
            }
        }
        return true
    }

    private fun chooseStillSize(caps: CameraCapabilities): Size {
        val ratioMatches: (SizeInfo) -> Boolean = { size ->
            kotlin.math.abs(size.width.toDouble() / size.height - stillAspect.ratio) / stillAspect.ratio <= 0.02
        }
        if (selectedStillFormat == StillFormat.JPEG) {
            val maximumPreferred = preferredStillSize?.takeIf {
                it in caps.maximumResolutionJpegSizes && ratioMatches(it)
            }
            if (maximumPreferred != null) {
                maximumResolutionPhotoSelected = true
                return Size(maximumPreferred.width, maximumPreferred.height)
            }
        }
        maximumResolutionPhotoSelected = false
        val available = stillOutputSizes(caps)
        val preferred = preferredStillSize?.takeIf { size ->
            size in available &&
                size.width.toLong() * size.height <= MAX_STILL_PIXELS &&
                ratioMatches(size)
        }
        val chosen = preferred ?: RatioSizing.plan(available, stillAspect, maxPixels = MAX_STILL_PIXELS)?.streamSize
            ?: available.minByOrNull { kotlin.math.abs(it.width.toDouble() / it.height - stillAspect.ratio) }
            ?: SizeInfo(4000, 3000)
        return Size(chosen.width, chosen.height)
    }

    private fun imageFormatForStillFormat(): Int =
        if (mode == CaptureMode.PHOTO && selectedStillFormat == StillFormat.HEIF) {
            ImageFormat.HEIC
        } else {
            ImageFormat.JPEG
        }

    /** Sets the framing ratio. Re-selects the JPEG stream size; the caller must reopen the session. */
    fun setAspectRatio(option: AspectRatioOption): Boolean {
        if (stillAspect == option) return false
        stillAspect = option
        val caps = cameraId?.let { capabilities(it) } ?: return true

        val oldStillSize = stillSize
        val oldPreviewSize = previewSize
        stillSize = chooseStillSize(caps)
        previewSize = choosePreviewSize(caps, viewSize)
        alignStillToPreview(caps)

        // Update the existing SurfaceTexture buffer in place. Do not call attachPreviewTexture()
        // here: it used to cause a second recreateSession() in addition to the one below.
        previewTexture?.setDefaultBufferSize(previewSize.width, previewSize.height)
        updateGeometry(caps)
        publishActiveCamera(caps)

        val streamConfigurationChanged = oldStillSize != stillSize || oldPreviewSize != previewSize
        if (device != null && mode == CaptureMode.PHOTO) {
            handler.post {
                if (streamConfigurationChanged) recreateSession()
                else applyRepeatingRequest()
            }
        }
        return true
    }

    /** Native recorder and constrained-high-speed sizes for the current framing ratio. */
    fun videoResolutionOptions(): List<SizeInfo> {
        val caps = cameraId?.let { capabilities(it) } ?: return emptyList()
        val all = (caps.videoSizes + caps.highSpeedVideoSizes).distinct()
        val matching = all.filter { size ->
            kotlin.math.abs(size.width.toDouble() / size.height - stillAspect.ratio) / stillAspect.ratio <= 0.02
        }
        val pool = matching.ifEmpty { all.filter { VideoProfileSelector.is16x9(it) } }
            .ifEmpty { all }
        return pool.sortedByDescending { it.width.toLong() * it.height }
    }

    fun selectedVideoResolution(): SizeInfo? =
        preferredVideoSize?.takeIf { it in videoResolutionOptions() } ?: videoResolutionOptions().firstOrNull()

    /** FPS choices are derived from normal AE ranges and constrained-high-speed ranges for this size. */
    fun videoFpsOptions(size: SizeInfo? = selectedVideoResolution()): List<Int> {
        val id = cameraId ?: return listOf(24, 30)
        val targetSize = size ?: return listOf(24, 30)
        val chars = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: return listOf(24, 30)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return listOf(24, 30)
        val advertisedRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        val minFrameDuration = runCatching {
            map.getOutputMinFrameDuration(MediaRecorder::class.java, Size(targetSize.width, targetSize.height))
        }.getOrDefault(0L)
        val maxBySize = if (minFrameDuration > 0L) (1_000_000_000.0 / minFrameDuration).toInt() else 60
        val normal = listOf(24, 30, 60).filter { fps ->
            fps <= maxBySize && advertisedRanges.any { it.lower <= fps && it.upper >= fps }
        }
        val highSpeed = capsForCurrentCamera()?.highSpeedFpsBySize
            ?.get("${targetSize.width}x${targetSize.height}")
            .orEmpty()
        return (normal + highSpeed).distinct().sorted()
    }

    fun selectedVideoFps(): Int {
        val options = videoFpsOptions()
        return preferredVideoFps.takeIf { it in options }
            ?: options.lastOrNull { it <= 60 }
            ?: options.firstOrNull()
            ?: 30
    }

    fun setVideoFps(fps: Int): Boolean {
        if (fps !in videoFpsOptions()) return false
        preferredVideoFps = fps
        return true
    }

    fun isVideoHdr10PlusSupported(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || selectedVideoFps() >= 120) return false
        val caps = capsForCurrentCamera() ?: return false
        if ("HDR10_PLUS" !in caps.dynamicRangeProfiles) return false
        val size = selectedVideoResolution() ?: return false
        if (findHevcProfileLevel(
                size,
                selectedVideoFps(),
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus,
            ) == null
        ) return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            supportedRecordingColorSpace(DynamicRangeProfiles.HDR10_PLUS) != null
    }

    /** API 34 lets the app bind a camera-session color space to the selected dynamic-range profile. */
    private fun supportedRecordingColorSpace(profile: Long): ColorSpace.Named? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        val chars = characteristics ?: return null
        val profiles = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_COLOR_SPACE_PROFILES) ?: return null
        val supported = runCatching {
            profiles.getSupportedColorSpacesForDynamicRange(ImageFormat.PRIVATE, profile)
        }.getOrDefault(emptySet())
        val preferred = when (profile) {
            DynamicRangeProfiles.HLG10 -> listOf(ColorSpace.Named.BT2020_HLG)
            DynamicRangeProfiles.HDR10, DynamicRangeProfiles.HDR10_PLUS ->
                listOf(ColorSpace.Named.BT2020_PQ)
            else -> emptyList()
        }
        return preferred.firstOrNull { it in supported }
    }

    fun isVideoHdr10PlusEnabled(): Boolean =
        requestedDynamicRangeProfile == DynamicRangeProfiles.HDR10_PLUS

    fun setVideoHdr10PlusEnabled(enabled: Boolean): Boolean {
        if (enabled) {
            if (!isVideoHdr10PlusSupported()) return false
            requestedDynamicRangeProfile = DynamicRangeProfiles.HDR10_PLUS
            videoFlatLogEnabled = false
        } else {
            requestedDynamicRangeProfile = DynamicRangeProfiles.STANDARD
        }
        return true
    }

    /** Custom camera tone curve. This is a flat/LOG-like look, not a vendor-native LOG encoding. */
    fun isVideoFlatLogSupported(): Boolean {
        val chars = characteristics ?: return false
        val modes = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
        val maxPoints = chars.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0
        return modes?.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE) == true && maxPoints >= 8
    }

    fun isVideoFlatLogEnabled(): Boolean = videoFlatLogEnabled

    fun setVideoFlatLogEnabled(enabled: Boolean): Boolean {
        if (enabled && !isVideoFlatLogSupported()) return false
        videoFlatLogEnabled = enabled
        if (enabled) requestedDynamicRangeProfile = DynamicRangeProfiles.STANDARD
        if (device != null && mode == CaptureMode.VIDEO) handler.post { applyRepeatingRequest() }
        return true
    }

    private fun capsForCurrentCamera(): CameraCapabilities? = cameraId?.let { capabilities(it) }

    fun setVideoResolution(size: SizeInfo): Boolean {
        if (size !in videoResolutionOptions()) return false
        preferredVideoSize = size
        if (preferredVideoFps !in videoFpsOptions(size)) {
            preferredVideoFps = videoFpsOptions(size).lastOrNull { it <= 60 } ?: 30
        }
        return true
    }

    /** Ratios this camera can actually shoot, per mode (no fake options in the UI). */
    fun supportedRatios(video: Boolean = false): List<AspectRatioOption> {
        val caps = cameraId?.let { capabilities(it) } ?: return emptyList()
        val options = AspectRatioOption.entries
        return if (video) {
            // Video is never cropped (that would mean re-encoding every frame), so only native ratios.
            RatioSizing.nativelySupported(caps.videoSizes, options)
        } else {
            options.filter { RatioSizing.plan(caps.jpegSizes.ifEmpty { caps.yuvSizes }, it) != null }
        }
    }

    private suspend fun openDeviceSuspend(id: String): Unit = suspendCancellableCoroutine { cont ->
        val callback = object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                device = camera
                if (cont.isActive) cont.resume(Unit)
            }

            override fun onDisconnected(camera: CameraDevice) {
                AiproLog.w(TAG, "camera $id disconnected")
                camera.close()
                device = null
                if (cont.isActive) cont.resumeWithException(IllegalStateException("camera disconnected"))
                _state.value = EngineState.Error("카메라 연결이 끊어졌습니다")
            }

            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                device = null
                if (cont.isActive) cont.resumeWithException(IllegalStateException("camera error $error"))
            }
        }
        try {
            manager.openCamera(id, callback, handler)
        } catch (security: SecurityException) {
            if (cont.isActive) cont.resumeWithException(security)
        } catch (illegal: IllegalArgumentException) {
            if (cont.isActive) cont.resumeWithException(illegal)
        }
    }

    /** Switches lens while keeping the preview surface alive. */
    suspend fun selectCamera(id: String) {
        if (id == cameraId && device != null) return
        openCamera(id)
    }

    fun setMode(newMode: CaptureMode) {
        if (mode == newMode) return
        mode = newMode
        _activeCamera.value = _activeCamera.value?.copy(mode = newMode)
        handler.post { recreateSession() }
    }

    fun updateManual(settings: ManualSettings) {
        val caps = cameraId?.let { capabilities(it) } ?: return
        manual = ManualSettings.normalize(
            requested = settings,
            support = caps.manual,
            isoRange = caps.isoRange,
            exposureRangeNs = caps.exposureTimeRangeNs,
            evRange = caps.exposureCompensationRange,
            evStep = caps.exposureCompensationStepEv,
            maxZoom = caps.maxDigitalZoom,
            minimumFocusDiopters = caps.minimumFocusDistanceDiopters,
        )
        _activeCamera.value = _activeCamera.value?.copy(manual = manual)
        handler.post { applyRepeatingRequest() }
    }

    // ------------------------------------------------------------------ session

    private fun createSessionIfReady() {
        val caps = cameraId?.let { capabilities(it) } ?: return
        val characteristics = characteristics ?: return
        if (device == null || previewSurface == null) return
        runCatching { ensureReaders(caps, characteristics) }
            .onFailure {
                _state.value = EngineState.Error("이미지 리더 생성 실패: ${it.message}", it)
                return
            }
        val surfaces = mutableListOf<Surface>()
        previewSurface?.let { surfaces += it }
        if (!maximumResolutionPhotoSelected) {
            jpegReader?.let { surfaces += it.surface }
        }
        analysisReader?.let { surfaces += it.surface }
        multiFrameReader?.let { surfaces += it.surface }
        if (surfaces.isEmpty()) return
        sessionSurfaces.clear()
        sessionSurfaces.addAll(surfaces)
        val generation = ++sessionGeneration
        @Suppress("DEPRECATION")
        device?.createCaptureSession(surfaces, sessionCallbackFor(generation), handler)
    }

    private fun ensureReaders(caps: CameraCapabilities, characteristics: CameraCharacteristics) {
        // The selected still ImageReader format and size define the actual HAL output stream.
        val outputImageFormat = imageFormatForStillFormat()
        val sameLens = readersCameraId == caps.cameraId &&
            jpegReader?.width == stillSize.width &&
            jpegReader?.height == stillSize.height &&
            stillReaderImageFormat == outputImageFormat &&
            analysisReader != null
        if (sameLens) {
            rawReader?.close()
            rawReader = createRawReader(caps, characteristics)
            return
        }
        jpegReader?.close()
        analysisReader?.close()
        jpegReader = android.media.ImageReader.newInstance(stillSize.width, stillSize.height, outputImageFormat, 2)
            .also { reader -> reader.setOnImageAvailableListener({ onStillJpegAvailable() }, handler) }
        stillReaderImageFormat = outputImageFormat

        val analysisSize = pickAnalysisSize(caps)
        analysisReader = android.media.ImageReader.newInstance(
            analysisSize.width, analysisSize.height, ImageFormat.YUV_420_888, 2,
        ).also { reader -> reader.setOnImageAvailableListener({ onAnalysisFrameAvailable() }, handler) }

        multiFrameReader?.close()
        multiFrameSize = chooseMultiFrameSize(caps)
        multiFrameReader = android.media.ImageReader.newInstance(
            multiFrameSize.width, multiFrameSize.height, ImageFormat.YUV_420_888, 2,
        ).also { reader -> reader.setOnImageAvailableListener({ onMultiFrameImageAvailable() }, handler) }

        rawReader?.close()
        rawReader = createRawReader(caps, characteristics)
        readersCameraId = caps.cameraId
    }

    private fun createRawReader(caps: CameraCapabilities, characteristics: CameraCharacteristics): android.media.ImageReader? {
        if (!caps.rawSupported) return null
        val rawSize = caps.rawSizes.maxByOrNull { it.width.toLong() * it.height } ?: return null
        return android.media.ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2)
            .also { reader -> reader.setOnImageAvailableListener({ onRawImageAvailable() }, handler) }
    }

    /**
     * Burst frames are merged in memory, so they are capped at 12 MP: a 50 MP YUV burst would need
     * hundreds of megabytes of heap and stall the capture.
     */
    private fun chooseMultiFrameSize(caps: CameraCapabilities): Size {
        val candidates = caps.yuvSizes.filter { size ->
            val pixels = size.width.toLong() * size.height
            pixels <= 12_000_000L && kotlin.math.abs(size.width.toDouble() / size.height - 4.0 / 3.0) < 0.03
        }
        val best = candidates.maxByOrNull { it.width.toLong() * it.height }
            ?: caps.yuvSizes.minByOrNull { it.width.toLong() * it.height }
            ?: SizeInfo(1920, 1440)
        return Size(best.width, best.height)
    }

    private fun pickAnalysisSize(caps: CameraCapabilities): Size {
        val candidates = caps.yuvSizes
        val target = 640
        val best = candidates.minByOrNull { kotlin.math.abs(it.width - target) + kotlin.math.abs(it.height - target * 9 / 16) }
        return Size(best?.width ?: 640, best?.height ?: 480)
    }

    /** Bumped for every createCaptureSession call; stale callbacks are ignored instead of reused. */
    private var sessionGeneration = 0

    private fun sessionCallbackFor(generation: Int) = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(newSession: CameraCaptureSession) {
            if (generation != sessionGeneration || closing.get()) {
                // A newer session (or shutdown) already replaced this one; closing it here is what
                // stops the "Session has been closed" spam and the black preview.
                runCatching { newSession.close() }
                AiproLog.i(TAG, "stale session ignored (gen=$generation, current=$sessionGeneration)")
                return
            }
            session = newSession
            applyRepeatingRequest()
            if (_state.value !is EngineState.Recording) {
                _state.value = EngineState.Previewing(cameraId ?: "")
            }
            AiproLog.i(TAG, "session ready gen=$generation preview=${previewSize.width}x${previewSize.height}")
        }

        override fun onConfigureFailed(failed: CameraCaptureSession) {
            if (generation != sessionGeneration) return
            session = null
            _state.value = EngineState.Error("캡처 세션 구성에 실패했습니다")
            AiproLog.e(TAG, "session configure failed gen=$generation")
        }

        override fun onClosed(closedSession: CameraCaptureSession) {
            // Another camera app can take the camera while this Activity is backgrounded.
            if (session === closedSession) {
                session = null
                repeatingRequest = null
                if (!closing.get() && device != null && previewSurface != null && _state.value !is EngineState.Recording) {
                    handler.post {
                        if (session == null && device != null && previewSurface != null && !closing.get()) {
                            createSessionIfReady()
                        }
                    }
                }
            }
        }
    }

    private fun recreateSession() {
        if (_state.value !is EngineState.Recording) {
            _state.value = EngineState.Opening(cameraId ?: "")
        }
        closeSession()
        createSessionIfReady()
    }

    /**
     * Session reconfiguration is asynchronous. Callers such as the shutter must wait for the new
     * configured session instead of immediately returning a misleading "preview session not ready".
     */
    private suspend fun awaitReadySession(timeoutMs: Long = 8_000L): CameraCaptureSession? =
        withTimeoutOrNull(timeoutMs) {
            while (!closing.get()) {
                val expectedFormat = imageFormatForStillFormat()
                val reader = jpegReader
                val activeSession = session
                if (
                    activeSession != null &&
                    reader != null &&
                    stillReaderImageFormat == expectedFormat &&
                    sessionSurfaces.contains(reader.surface)
                ) {
                    return@withTimeoutOrNull activeSession
                }
                delay(25)
            }
            null
        }

    private fun buildPreviewRequest(): CaptureRequest? {
        val device = device ?: return null
        val characteristics = characteristics ?: return null
        // TEMPLATE_RECORD is required for a stable Camera2 -> MediaRecorder pipeline.
        // TEMPLATE_PREVIEW can leave the encoder surface without the correct recording
        // intent/FPS behavior on some Samsung camera HAL versions.
        val template = if (mode == CaptureMode.VIDEO) {
            CameraDevice.TEMPLATE_RECORD
        } else {
            CameraDevice.TEMPLATE_PREVIEW
        }
        val builder = device.createCaptureRequest(template)
        previewSurface?.let { if (it in sessionSurfaces) builder.addTarget(it) }
        // Use the same cached Surface instance that was passed to createCaptureSession().
        recorderSurface?.let { if (it in sessionSurfaces) builder.addTarget(it) }
        analysisReader?.let { if (it.surface in sessionSurfaces) builder.addTarget(it.surface) }
        CaptureRequestApplier.apply(builder, manual, characteristics, flashMode, cropAspect = streamAspect)
        if (mode == CaptureMode.VIDEO && videoFlatLogEnabled &&
            requestedDynamicRangeProfile == DynamicRangeProfiles.STANDARD
        ) {
            applyFlatLogToneMap(builder, characteristics)
        }
        if (mode == CaptureMode.VIDEO) {
            applyVideoStabilization(builder, characteristics)
            if (recordingHighSpeed && recorderSize != null) {
                val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val ranges = runCatching {
                    map?.getHighSpeedVideoFpsRangesFor(recorderSize!!)
                }.getOrNull().orEmpty()
                val targetRange = ranges.firstOrNull { it.lower == recordingFps && it.upper == recordingFps }
                    ?: ranges.firstOrNull { it.lower <= recordingFps && it.upper >= recordingFps }
                if (targetRange != null) builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetRange)
            }
        }
        if (actionMode) {
            val eisAvailable = !recordingHighSpeed &&
                characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                    ?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true
            if (eisAvailable || recordingHighSpeed) {
                // EIS already tracks motion; keep only the fixed safety crop instead of
                // applying a second, competing sensor-driven crop.
                applyZoom(builder, manual.zoomRatio * actionCropZoom(), characteristics)
            } else {
                applyActionCrop(builder, characteristics)
            }
        }
        return builder.build()
    }

    private fun applyZoom(builder: CaptureRequest.Builder, zoom: Float, characteristics: CameraCharacteristics) {
        val maxZoom = characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        val active = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val ratio = zoom.coerceIn(1f, maxZoom)
        val aspect = streamAspect
        if (com.aipro.camera.capture.CropPlanner.isFullFrame(active.width(), active.height(), aspect, ratio)) return
        // Aspect-preserving crop: a crop with a different ratio than the streams makes the driver
        // stretch the image (this is what looked like a horizontally squeezed preview).
        val window = com.aipro.camera.capture.CropPlanner.centered(active.width(), active.height(), aspect, ratio)
        builder.set(
            CaptureRequest.SCALER_CROP_REGION,
            android.graphics.Rect(
                active.left + window.left,
                active.top + window.top,
                active.left + window.left + window.width,
                active.top + window.top + window.height,
            ),
        )
    }

    /** Fast shutter + high gain reduce rotational blur in horizon-lock stills. */
    private fun applyHorizonFreezeExposure(
        builder: CaptureRequest.Builder,
        characteristics: CameraCharacteristics,
    ) {
        val isoRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val exposureRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        if (isoRange == null || exposureRange == null) return
        val targetIso = 3200.coerceIn(isoRange.lower, isoRange.upper)
        val targetExposureNs = 1_000_000L.coerceIn(exposureRange.lower, exposureRange.upper)
        builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        builder.set(CaptureRequest.CONTROL_AE_LOCK, false)
        builder.set(CaptureRequest.SENSOR_SENSITIVITY, targetIso)
        builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetExposureNs)
        builder.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(targetExposureNs, 33_333_333L))
        AiproLog.i(TAG, "horizon freeze exposure ISO=$targetIso shutter=1/1000s (sensor range clamped)")
    }

    /**
     * Applies a gentle log-like highlight compression using Camera2's application-defined tone curve.
     * It is deliberately labelled flat/LOG-like in the UI: Camera2 does not provide a universal
     * vendor LOG profile, and this is not equivalent to Samsung's native LOG pipeline.
     */
    private fun applyFlatLogToneMap(builder: CaptureRequest.Builder, characteristics: CameraCharacteristics) {
        val modes = characteristics.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
        val maxPoints = characteristics.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0
        if (modes?.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE) != true || maxPoints < 8) return
        val count = minOf(maxPoints, 16).coerceAtLeast(8)
        val curve = FloatArray(count * 2)
        for (i in 0 until count) {
            val x = i.toFloat() / (count - 1).toFloat()
            // Normalized log curve: retain more highlight gradation than a typical display curve.
            val y = (kotlin.math.ln(1f + 9f * x) / kotlin.math.ln(10f)).coerceIn(0f, 1f)
            curve[i * 2] = x
            curve[i * 2 + 1] = y
        }
        runCatching {
            builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            builder.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
            builder.set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(curve, curve, curve))
        }.onFailure { AiproLog.w(TAG, "flat tone curve rejected by camera HAL", it) }
    }

    /** EIS is the default for video; use OIS only as a fallback to avoid stacking both systems. */
    private fun applyVideoStabilization(builder: CaptureRequest.Builder, characteristics: CameraCharacteristics) {
        val modes = characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
        val eisAvailable = !recordingHighSpeed &&
            modes?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true
        builder.set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            if (eisAvailable) CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
        )
        val ois = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        val oisAvailable = ois?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
        builder.set(
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            if (!eisAvailable && !recordingHighSpeed && oisAvailable) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
            else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
        )
    }

    /** A fixed 1.25x window moves within the sensor array; encoder output dimensions never change. */
    private fun applyActionCrop(builder: CaptureRequest.Builder, characteristics: CameraCharacteristics) {
        val active = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val base = com.aipro.camera.capture.CropPlanner.centered(active.width(), active.height(), streamAspect, actionCropZoom())
        val maxOffsetX = ((active.width() - base.width) / 2f).coerceAtLeast(0f)
        val maxOffsetY = ((active.height() - base.height) / 2f).coerceAtLeast(0f)
        val pitchDelta = actionPredictedPitch
        val yawDelta = actionPredictedYaw
        val offsetX = (-yawDelta / 18f).coerceIn(-1f, 1f) * maxOffsetX
        val offsetY = (pitchDelta / 18f).coerceIn(-1f, 1f) * maxOffsetY
        val left = (active.left + (active.width() - base.width) / 2f + offsetX)
            .toInt().coerceIn(active.left, active.right - base.width)
        val top = (active.top + (active.height() - base.height) / 2f + offsetY)
            .toInt().coerceIn(active.top, active.bottom - base.height)
        builder.set(CaptureRequest.SCALER_CROP_REGION,
            android.graphics.Rect(left, top, left + base.width, top + base.height))
    }

    private fun normalizeMotionDelta(value: Float): Float {
        var result = value % 360f
        if (result > 180f) result -= 360f
        if (result < -180f) result += 360f
        return result
    }

    private fun applyRepeatingRequest() {
        val session = session ?: return
        val request = buildPreviewRequest() ?: return
        repeatingRequest = request
        runCatching {
            @Suppress("DEPRECATION")
            session.setRepeatingRequest(request, repeatingCallback, handler)
        }.onFailure {
            AiproLog.e(TAG, "setRepeatingRequest failed", it)
            _state.value = EngineState.Error("프리뷰 요청 실패: ${it.message}", it)
        }
    }

    /**
     * Recording must not silently continue when Camera2 rejects the repeating request.
     * The previous path swallowed this exception and left MediaRecorder running with an
     * empty MP4, which only surfaced later as "stop failed".
     */
    private fun applyRecordingRepeatingRequest() {
        val activeSession = session ?: error("녹화 세션이 없습니다")
        val request = buildPreviewRequest() ?: error("녹화 요청을 만들 수 없습니다")
        val activeRecorderSurface = recorderSurface ?: error("MediaRecorder surface가 없습니다")
        // Verify the exact cached instance passed to createCaptureSession().
        check(activeRecorderSurface in sessionSurfaces) { "녹화 세션에 MediaRecorder surface가 없습니다" }
        repeatingRequest = request
        if (recordingHighSpeed) {
            val highSpeedSession = activeSession as? CameraConstrainedHighSpeedCaptureSession
                ?: error("고속 촬영 세션이 생성되지 않았습니다")
            val requests = highSpeedSession.createHighSpeedRequestList(request)
            highSpeedSession.setRepeatingBurst(requests, repeatingCallback, handler)
        } else {
            @Suppress("DEPRECATION")
            activeSession.setRepeatingRequest(request, repeatingCallback, handler)
        }
        AiproLog.i(TAG, "record repeating request accepted; recorderSurfaceInSession=true fps=$recordingFps highSpeed=$recordingHighSpeed")
    }

    private val repeatingCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            timestamp: Long,
            frameNumber: Long,
        ) {
            if (mode == CaptureMode.VIDEO) videoCaptureFrameCount++
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: android.hardware.camera2.CaptureFailure,
        ) {
            if (mode == CaptureMode.VIDEO) {
                AiproLog.e(TAG, "record capture failed frame=${failure.frameNumber} reason=${failure.reason}")
            }
        }

        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            lastResult = result
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
            val previous = _frameInfo.value
            _frameInfo.value = previous.copy(
                iso = iso,
                exposureTimeNs = exposure,
                focusDistanceDiopters = focus,
                awbMode = result.get(CaptureResult.CONTROL_AWB_MODE),
                afState = result.get(CaptureResult.CONTROL_AF_STATE),
                aeState = result.get(CaptureResult.CONTROL_AE_STATE),
                zoomRatio = manual.zoomRatio,
            )
        }
    }

    // -------------------------------------------------------------- still capture

    suspend fun captureStill(
        sink: MediaSink,
        request: StillCaptureRequest = StillCaptureRequest(),
    ): Result<CaptureOutcome> {
        val caps = cameraId?.let { capabilities(it) } ?: return Result.failure(IllegalStateException("카메라가 열려 있지 않습니다"))
        if (mode != CaptureMode.PHOTO) return Result.failure(IllegalStateException("사진 모드가 아닙니다"))
        if (request.format != selectedStillFormat) {
            return Result.failure(IllegalStateException("요청 포맷(${request.format})과 선택된 촬영 포맷(${selectedStillFormat})이 달라."))
        }
        val characteristics = characteristics ?: return Result.failure(IllegalStateException("카메라 특성 없음"))
        if (request.format == StillFormat.JPEG_R) {
            return Result.failure(UnsupportedOperationException("Ultra HDR JPEG_R 저장은 아직 지원하지 않아."))
        }
        if (request.format == StillFormat.HEIF) {
            if (caps.heifSizes.isEmpty()) {
                return Result.failure(UnsupportedOperationException("이 카메라가 HEIC 출력 스트림을 광고하지 않아."))
            }
            if (request.includeRaw) {
                return Result.failure(UnsupportedOperationException("HEIF와 RAW 동시 촬영은 아직 지원하지 않아. JPEG로 바꿔줘."))
            }
            if (maximumResolutionPhotoSelected) {
                return Result.failure(UnsupportedOperationException("최대 해상도 픽셀 모드는 JPEG 전용이야."))
            }
        }
        if (maximumResolutionPhotoSelected) {
            return captureMaximumResolutionStill(sink, request, caps, characteristics)
        }
        val session = awaitReadySession()
            ?: return Result.failure(IllegalStateException("카메라 세션 재구성 대기 시간 초과 · 프리뷰 상태를 확인해 주세요"))
        val startAt = System.currentTimeMillis()

        val heifCapture = request.format == StillFormat.HEIF
        val imageMime = if (heifCapture) "image/heic" else "image/jpeg"
        val imageExtension = if (heifCapture) "heic" else "jpg"
        val imageTarget = runCatching {
            sink.createImageTarget(imageMime, ORIGINAL_IMAGE_DIR, imageExtension)
        }.getOrElse { return Result.failure(it) }

        val rawTarget = if (!heifCapture && request.includeRaw && caps.rawSupported && rawReader != null) {
            runCatching { sink.createImageTarget("image/x-adobe-dng", ORIGINAL_IMAGE_DIR, "dng") }.getOrNull()
        } else {
            null
        }

        drainPendingFrames(jpegReader)
        _state.value = EngineState.Capturing(cameraId ?: "")
        val deferred = CompletableDeferred<Result<StillMeta>>()
        // Base the crop decision on the actual ImageReader output dimensions, not a separately
        // selected capability size. The reader may have been realigned to the preview stream;
        // using a different advertised size here could send an already-correct JPEG through an
        // unnecessary bitmap rotation/re-encode.
        val actualJpegSize = jpegReader?.let { SizeInfo(it.width, it.height) }
            ?: SizeInfo(stillSize.width, stillSize.height)
        // HEIC outputs are selected from matching-aspect advertised streams. Keep their encoded
        // bytes intact; the JPEG bitmap renderer cannot preserve HEIF and would silently transcode.
        val actualCrop = if (heifCapture) null else RatioSizing.centeredCrop(actualJpegSize, stillAspect.ratio)
        val jpegOrientation = PreviewTransform.jpegOrientation(
            caps.sensorOrientation,
            currentDisplayRotationDegrees(),
            caps.facing == Facing.FRONT,
        )
        pendingStill = PendingStill(
            target = imageTarget,
            rawTarget = rawTarget,
            deferred = deferred,
            crop = actualCrop,
            orientationDegrees = jpegOrientation,
            horizonRollDegrees = if (heifCapture) 0f else normalizeRoll(horizonRollDegrees),
            format = request.format,
        )

        try {
            // Reuse the live AF/AE solution for ordinary shots. A forced precapture cycle
            // can add 300–450 ms even when the preview is already usable. Only request a
            // fresh convergence pass when flash is enabled, where exposure timing matters.
            if (manual.focusSlider01 == null && flashMode != FlashMode.OFF && !isConverged()) {
                triggerPrecapture(session)
                awaitConvergence()
            }
            val builder = device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            jpegReader?.let { builder.addTarget(it.surface) }
            if (rawTarget != null) rawReader?.let { builder.addTarget(it.surface) }
            CaptureRequestApplier.apply(builder, manual, characteristics, flashMode, cropAspect = streamAspect)
            // Optical stabilization is the photo default when the active lens exposes OIS.
            // Do not send the video EIS key on still captures.
            val photoOisModes = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (photoOisModes?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true) {
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                } else {
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
                },
            )
            if (horizonLockEnabled && manual.iso == null && manual.exposureTimeNs == null) {
                applyHorizonFreezeExposure(builder, characteristics)
            }
            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
            builder.set(CaptureRequest.CONTROL_AF_MODE, afModeForCapture(characteristics))
            session.capture(builder.build(), stillCallback, handler)

            val meta = withTimeoutOrNull(CAPTURE_TIMEOUT_MS) { deferred.await() }
                ?: Result.failure(IllegalStateException("촬영 시간 초과"))

            // A failed request or timeout must not leave an empty/corrupt MediaStore entry behind.
            // Also detach the pending callback so a late ImageReader frame is discarded.
            if (meta.isFailure) {
                if (pendingStill?.deferred === deferred) pendingStill = null
                runCatching { imageTarget.close() }
                runCatching { sink.delete(imageTarget.uri) }
                rawTarget?.let {
                    runCatching { it.close() }
                    runCatching { sink.delete(it.uri) }
                }
                if (_state.value is EngineState.Capturing) {
                    _state.value = EngineState.Previewing(cameraId ?: "")
                }
                return Result.failure(
                    meta.exceptionOrNull() ?: IllegalStateException("사진 저장에 실패했습니다"),
                )
            }

            return meta.map { info ->
                CaptureOutcome(
                    primaryUri = imageTarget.uri,
                    primaryPath = imageTarget.relativePath,
                    rawUri = rawTarget?.uri,
                    width = info.width,
                    height = info.height,
                    iso = info.iso,
                    exposureTimeNs = info.exposureTimeNs,
                    processingMillis = System.currentTimeMillis() - startAt,
                    format = request.format.name,
                    lens = caps.lensType,
                    facing = caps.facing,
                    capturedFrames = if (rawTarget != null) 2 else 1,
                )
            }
        } catch (t: Throwable) {
            pendingStill = null
            runCatching { imageTarget.close() }
            runCatching { sink.delete(imageTarget.uri) }
            rawTarget?.let {
                runCatching { it.close() }
                runCatching { sink.delete(it.uri) }
            }
            _state.value = EngineState.Previewing(cameraId ?: "")
            return Result.failure(t)
        }
    }

    /**
     * Camera2 maximum-resolution mode is configured as a dedicated JPEG-only session.
     * The normal preview session is restored immediately after the still is written.
     */
    private suspend fun captureMaximumResolutionStill(
        sink: MediaSink,
        request: StillCaptureRequest,
        caps: CameraCapabilities,
        characteristics: CameraCharacteristics,
    ): Result<CaptureOutcome> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return Result.failure(UnsupportedOperationException("최대 해상도 모드는 Android 12 이상이 필요합니다"))
        }
        if (request.includeRaw) {
            return Result.failure(UnsupportedOperationException("최대 해상도 JPEG 촬영과 RAW 동시 저장은 아직 지원하지 않습니다"))
        }
        val selected = SizeInfo(stillSize.width, stillSize.height)
        if (selected !in caps.maximumResolutionJpegSizes) {
            return Result.failure(IllegalStateException("선택된 사진 크기가 최대 해상도 모드에서 지원되지 않습니다"))
        }
        val activeDevice = device ?: return Result.failure(IllegalStateException("카메라가 준비되지 않았습니다"))
        val startAt = System.currentTimeMillis()
        val imageTarget = runCatching {
            sink.createImageTarget("image/jpeg", ORIGINAL_IMAGE_DIR, "jpg")
        }.getOrElse { return Result.failure(it) }
        val deferred = CompletableDeferred<Result<StillMeta>>()
        val jpegOrientation = PreviewTransform.jpegOrientation(
            caps.sensorOrientation,
            currentDisplayRotationDegrees(),
            caps.facing == Facing.FRONT,
        )

        _state.value = EngineState.Capturing(cameraId ?: "")
        try {
            // Release default-mode output streams first. A MAXIMUM_RESOLUTION JPEG surface is
            // not a default-mode stream and must not be mixed into the preview session.
            closeSession()
            ensureReaders(caps, characteristics)
            val reader = jpegReader
                ?: throw IllegalStateException("최대 해상도 JPEG 리더를 만들 수 없습니다")
            check(reader.width == selected.width && reader.height == selected.height) {
                "최대 해상도 JPEG 리더 크기가 선택값과 다릅니다: ${reader.width}x${reader.height}"
            }
            drainPendingFrames(reader)
            pendingStill = PendingStill(
                target = imageTarget,
                rawTarget = null,
                deferred = deferred,
                crop = null,
                orientationDegrees = jpegOrientation,
                // A full 50 MP re-encode for partial-degree leveling can exhaust the app heap.
                // Preserve the sensor JPEG byte-for-byte in maximum-resolution mode.
                horizonRollDegrees = 0f,
            )

            val output = android.hardware.camera2.params.OutputConfiguration(reader.surface).apply {
                addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
            }
            val maxSession = withTimeoutOrNull(8_000L) {
                suspendCancellableCoroutine<CameraCaptureSession> { continuation ->
                    val callback = object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(configured: CameraCaptureSession) {
                            if (continuation.isActive) continuation.resume(configured)
                            else runCatching { configured.close() }
                        }

                        override fun onConfigureFailed(failed: CameraCaptureSession) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(
                                    IllegalStateException("최대 해상도 촬영 세션을 구성하지 못했습니다"),
                                )
                            }
                        }
                    }
                    try {
                        @Suppress("DEPRECATION")
                        activeDevice.createCaptureSessionByOutputConfigurations(
                            listOf(output),
                            callback,
                            handler,
                        )
                    } catch (error: Throwable) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                }
            } ?: throw IllegalStateException("최대 해상도 촬영 세션 구성 시간 초과")

            session = maxSession
            sessionSurfaces.clear()
            sessionSurfaces.add(reader.surface)

            val builder = activeDevice.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            builder.addTarget(reader.surface)
            CaptureRequestApplier.apply(builder, manual, characteristics, flashMode, cropAspect = streamAspect)
            builder.set(
                CaptureRequest.SENSOR_PIXEL_MODE,
                CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION,
            )
            val oisModes = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (oisModes?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true) {
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                } else {
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
                },
            )
            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
            builder.set(CaptureRequest.CONTROL_AF_MODE, afModeForCapture(characteristics))
            maxSession.capture(
                builder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        lastResult = result
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: android.hardware.camera2.CaptureFailure,
                    ) {
                        pendingStill?.deferred?.complete(
                            Result.failure(IllegalStateException("최대 해상도 촬영 실패 (reason=${failure.reason})")),
                        )
                    }
                },
                handler,
            )

            val meta = withTimeoutOrNull(CAPTURE_TIMEOUT_MS) { deferred.await() }
                ?: Result.failure(IllegalStateException("최대 해상도 사진 촬영 시간 초과"))
            if (meta.isFailure) {
                if (pendingStill?.deferred === deferred) pendingStill = null
                runCatching { imageTarget.close() }
                runCatching { sink.delete(imageTarget.uri) }
                return Result.failure(
                    meta.exceptionOrNull() ?: IllegalStateException("최대 해상도 사진 저장 실패"),
                )
            }
            val info = meta.getOrThrow()
            return Result.success(
                CaptureOutcome(
                    primaryUri = imageTarget.uri,
                    primaryPath = imageTarget.relativePath,
                    rawUri = null,
                    width = info.width,
                    height = info.height,
                    iso = info.iso,
                    exposureTimeNs = info.exposureTimeNs,
                    processingMillis = System.currentTimeMillis() - startAt,
                    format = "JPEG_MAXIMUM_RESOLUTION",
                    lens = caps.lensType,
                    facing = caps.facing,
                    capturedFrames = 1,
                ),
            )
        } catch (error: Throwable) {
            pendingStill = null
            runCatching { imageTarget.close() }
            runCatching { sink.delete(imageTarget.uri) }
            return Result.failure(error)
        } finally {
            pendingStill = null
            closeSession()
            sessionSurfaces.clear()
            if (!closing.get() && device != null && previewSurface != null) {
                _state.value = EngineState.Opening(cameraId ?: "")
                createSessionIfReady()
            } else if (!closing.get()) {
                _state.value = EngineState.Idle
            }
        }
    }

    private val stillCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            lastResult = result
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: android.hardware.camera2.CaptureFailure,
        ) {
            pendingStill?.deferred?.complete(Result.failure(IllegalStateException("촬영 요청 실패 (reason=${failure.reason})")))
            pendingStill = null
            if (!maximumResolutionPhotoSelected) {
                _state.value = EngineState.Previewing(cameraId ?: "")
            }
        }
    }

    private fun afModeForCapture(characteristics: CameraCharacteristics): Int {
        if (manual.focusSlider01 != null) return CameraMetadata.CONTROL_AF_MODE_OFF
        val modes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: return CameraMetadata.CONTROL_AF_MODE_AUTO
        return if (modes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        } else {
            CameraMetadata.CONTROL_AF_MODE_AUTO
        }
    }

    private suspend fun triggerPrecapture(session: CameraCaptureSession) {
        val device = device ?: return
        val characteristics = characteristics ?: return
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        previewSurface?.let { if (it in sessionSurfaces) builder.addTarget(it) }
        analysisReader?.let { if (it.surface in sessionSurfaces) builder.addTarget(it.surface) }
        CaptureRequestApplier.apply(builder, manual, characteristics, flashMode, cropAspect = streamAspect)
        if (manual.iso == null && manual.exposureTimeNs == null) {
            builder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
        }
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
        runCatching {
            @Suppress("DEPRECATION")
            session.setRepeatingRequest(builder.build(), repeatingCallback, handler)
        }
    }

    /** Skip a new AF/AE cycle when the live preview is already focused and exposed. */
    private fun isConverged(): Boolean {
        val result = lastResult ?: return false
        val af = result.get(CaptureResult.CONTROL_AF_STATE)
        val ae = result.get(CaptureResult.CONTROL_AE_STATE)
        val afReady = af == null ||
            af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
            af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED ||
            af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
            af == CaptureResult.CONTROL_AF_STATE_INACTIVE
        val aeReady = ae == null ||
            ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
            ae == CaptureResult.CONTROL_AE_STATE_LOCKED ||
            ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
        return afReady && aeReady
    }

    private suspend fun awaitConvergence() {
        withTimeoutOrNull(CONVERGENCE_TIMEOUT_MS) {
            while (!isConverged()) delay(25)
        }
    }

    /** Removes frames an aborted capture left in the buffer queue so they cannot shadow a new one. */
    private fun drainPendingFrames(reader: android.media.ImageReader?) {
        if (reader == null) return
        while (true) {
            val stale = runCatching { reader.acquireNextImage() }.getOrNull() ?: return
            runCatching { stale.close() }
        }
    }

    private fun onStillJpegAvailable() {
        val reader = jpegReader ?: return
        val image = runCatching { reader.acquireNextImage() }.getOrNull() ?: return
        val pending = pendingStill
        if (pending == null) {
            // A frame from an earlier (aborted) capture. Discard it, but never touch the state of a
            // request that is still in flight - doing so used to drop the deferred and time out.
            image.close()
            return
        }
        runCatching {
            val buffer = image.planes[0].buffer
            val rawBytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
            val crop = pending.crop
            // A normal single-frame photo is saved byte-for-byte as produced by Camera2. Re-encoding
            // solely to normalize EXIF adds seconds and can introduce visible JPEG artifacts. EXIF
            // remains intact for gallery apps. Only crop/level requests enter the bitmap renderer.
            val levelRoll = pending.horizonRollDegrees
            val bytes = if (
                pending.format == StillFormat.JPEG && (crop != null || levelRoll != 0f)
            ) {
                renderJpeg(
                    rawBytes,
                    stillAspect.ratio,
                    levelRoll,
                    pending.orientationDegrees,
                ) ?: rawBytes
            } else {
                // HEIC is already encoded by Camera2; preserve the container bytes. JPEG-only
                // crop/level rendering would destroy its format and metadata.
                rawBytes
            }
            pending?.target?.let { target ->
                target.outputStream.use { it.write(bytes) }
                target.close()
            }
            val result = lastResult
            val rendered = if (bytes !== rawBytes) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                bounds.outWidth to bounds.outHeight
            } else {
                image.width to image.height
            }
            AiproLog.i(
                TAG,
                "still ${pending.format} ${if (crop != null) "cropped" else "native"} ratio=${stillAspect.label} " +
                    "buffer=${image.width}x${image.height} out=${rendered.first}x${rendered.second} bytes=${bytes.size}",
            )
            val info = StillMeta(
                width = rendered.first,
                height = rendered.second,
                iso = result?.get(CaptureResult.SENSOR_SENSITIVITY),
                exposureTimeNs = result?.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                byteCount = bytes.size,
            )
            pending?.deferred?.complete(Result.success(info))
        }.onFailure { error ->
            AiproLog.e(TAG, "JPEG write failed", error)
            runCatching { pending?.target?.close() }
            pending?.deferred?.complete(Result.failure(error))
        }
        image.close()
        if (pendingStill === pending) pendingStill = null
        // In maximum-resolution mode the JPEG-only session is still active. The suspend
        // capture helper restores the preview session and publishes Previewing afterwards.
        if (_stateIsCapturing() && !maximumResolutionPhotoSelected) {
            _state.value = EngineState.Previewing(cameraId ?: "")
        }
    }

    private fun onRawImageAvailable() {
        val reader = rawReader ?: return
        val image = runCatching { reader.acquireNextImage() }.getOrNull() ?: return
        val target = pendingStill?.rawTarget
        val characteristics = characteristics
        val result = lastResult
        if (target == null || characteristics == null || result == null) {
            image.close()
            return
        }
        runCatching {
            val dng = DngCreator(characteristics, result)
            target.outputStream.use { stream -> dng.writeImage(stream, image) }
            target.close()
            dng.close()
            AiproLog.i(TAG, "RAW saved: ${target.uri}")
        }.onFailure {
            AiproLog.e(TAG, "RAW write failed", it)
            runCatching { target.close() }
        }
        image.close()
    }

    private fun onAnalysisFrameAvailable() {
        val reader = analysisReader ?: return
        val image = runCatching { reader.acquireNextImage() }.getOrNull() ?: return
        runCatching {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val histogram = NativeMath.lumaHistogram(buffer, image.width, image.height, plane.rowStride, plane.pixelStride)
            val mean = NativeMath.meanLuma(buffer, image.width, image.height, plane.rowStride, plane.pixelStride)
            if (histogram != null) {
                _frameInfo.value = _frameInfo.value.copy(histogram = histogram, meanLuma = mean)
            }

            // Run visual horizon analysis at up to 10 Hz, independently of the UI histogram.
            // Image timestamps are in the camera/sensor monotonic time domain.
            val timestamp = image.timestamp
            if (timestamp <= 0L || lastVisualHorizonAnalysisNanos == 0L ||
                timestamp - lastVisualHorizonAnalysisNanos >= 100_000_000L
            ) {
                lastVisualHorizonAnalysisNanos = timestamp
                val estimate = horizonEstimator.estimate(
                    buffer = plane.buffer,
                    width = image.width,
                    height = image.height,
                    rowStride = plane.rowStride,
                    pixelStride = plane.pixelStride,
                    timestampNanos = timestamp,
                )
                _visualHorizon.value = estimate

                // Copy only at a low rate; inference runs on the app's dedicated worker, not
                // the Camera2 callback thread. The Image plane becomes invalid after close().
                if (horizonAiEnabled && horizonLockEnabled && timestamp > 0L && timestamp - lastAiHorizonFrameNanos >= 200_000_000L) {
                    val callback = onHorizonLumaFrame
                    if (callback != null) {
                        lastAiHorizonFrameNanos = timestamp
                        val copyBuffer = plane.buffer.duplicate().apply { rewind() }
                        val bytes = ByteArray(copyBuffer.remaining())
                        copyBuffer.get(bytes)
                        runCatching {
                            callback(bytes, image.width, image.height, plane.rowStride, plane.pixelStride, timestamp)
                        }.onFailure { AiproLog.w(TAG, "AI horizon frame dispatch failed", it) }
                    }
                }
            }
        }
        image.close()
    }

    private fun _stateIsCapturing(): Boolean = _state.value is EngineState.Capturing

    // ------------------------------------------------------- multi-frame capture

    /**
     * Burst capture for night mode / HDR (stage 4).
     *
     * Frames are captured as YUV_420_888, aligned with a coarse block-matching search and merged on
     * the luma plane. The chroma planes are averaged, then the result is encoded to JPEG. Alignment
     * plus motion weighting means a moving subject is never averaged into a ghost.
     */
    suspend fun captureMultiFrame(
        frames: Int = 5,
        mergeMode: MultiFrameMode = MultiFrameMode.NIGHT_STACK,
        exposureBracketEv: Float = 2.0f,
    ): Result<MultiFrameCapture> {
        val caps = cameraId?.let { capabilities(it) } ?: return Result.failure(IllegalStateException("카메라가 열려 있지 않습니다"))
        val characteristics = characteristics ?: return Result.failure(IllegalStateException("카메라 특성 없음"))
        if (mode != CaptureMode.PHOTO) return Result.failure(IllegalStateException("사진 모드가 아닙니다"))
        val session = awaitReadySession()
            ?: return Result.failure(IllegalStateException("카메라 세션 재구성 대기 시간 초과 · 프리뷰 상태를 확인해 주세요"))
        if (multiFrameReader == null) {
            return Result.failure(IllegalStateException("멀티프레임 리더가 준비되지 않았습니다"))
        }
        if (!NativeMultiFrame.isAvailable) return Result.failure(IllegalStateException("네이티브 병합 모듈을 사용할 수 없습니다"))

        val frameCount = frames.coerceIn(2, 9)
        val capturedY = ArrayList<ByteArray>(frameCount)
        var capturedU = ByteArray(0)
        var capturedV = ByteArray(0)
        var chromaWidth = 0
        var chromaHeight = 0
        var yStride = 0
        var uStride = 0
        var vStride = 0
        var uPixelStride = 1
        var vPixelStride = 1
        var width = multiFrameSize.width
        var height = multiFrameSize.height
        averagedChromaSamples = 1

        _state.value = EngineState.Capturing(cameraId ?: "")
        try {
            if (manual.focusSlider01 == null) {
                triggerPrecapture(session)
                awaitConvergence()
            }
            for (index in 0 until frameCount) {
                val deferred = kotlinx.coroutines.CompletableDeferred<YuvFrame>()
                pendingYuvFrame = deferred
                val builder = device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                multiFrameReader?.let { builder.addTarget(it.surface) }
                CaptureRequestApplier.apply(builder, manual, characteristics, flashMode, cropAspect = streamAspect)
                if (mergeMode == MultiFrameMode.HDR_FUSION && manual.iso == null && manual.exposureTimeNs == null) {
                    // Bracketing needs AE in charge; alternate under/over exposure around the metered value.
                    val compensationSteps = intArrayOf(
                        -Math.round(exposureBracketEv), 0, Math.round(exposureBracketEv),
                    )
                    val ev = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                    val step = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
                    val stepValue = if (step == null || step.denominator == 0) 0.1f
                    else step.numerator.toFloat() / step.denominator
                    val desiredEv = exposureBracketEv * (if (index % 3 == 0) -1f else if (index % 3 == 1) 0f else 1f)
                    val steps = if (stepValue > 0f) Math.round(desiredEv / stepValue) else compensationSteps[0]
                    if (ev != null) {
                        builder.set(
                            CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                            steps.coerceIn(ev.lower, ev.upper),
                        )
                    }
                }
                session.capture(builder.build(), null, handler)
                val frame = withTimeoutOrNull(4_000L) { deferred.await() }
                    ?: return Result.failure(IllegalStateException("프레임 ${index + 1} 캡처 시간 초과"))
                width = frame.width
                height = frame.height
                yStride = frame.yRowStride
                uStride = frame.uRowStride
                vStride = frame.vRowStride
                uPixelStride = frame.uPixelStride
                vPixelStride = frame.vPixelStride
                chromaWidth = frame.chromaWidth
                chromaHeight = frame.chromaHeight
                capturedY += frame.y
                if (capturedU.isEmpty()) {
                    capturedU = frame.u
                    capturedV = frame.v
                } else {
                    averageInto(capturedU, frame.u)
                    averageInto(capturedV, frame.v)
                }
                if (mergeMode == MultiFrameMode.HDR_FUSION) kotlinx.coroutines.delay(180)
            }

            val mergeStart = System.currentTimeMillis()
            val mergedY = ByteArray(capturedY[0].size)
            val nativeMode = if (mergeMode == MultiFrameMode.HDR_FUSION) NativeMultiFrame.Mode.EXPOSURE_FUSION
            else NativeMultiFrame.Mode.NIGHT_STACK
            val stats = NativeMultiFrame.mergeFrames(
                frames = capturedY.toTypedArray(),
                width = width,
                height = height,
                stride = yStride,
                out = mergedY,
                mode = nativeMode,
                motionThreshold = if (mergeMode == MultiFrameMode.HDR_FUSION) 26f else 18f,
                maxFrames = frameCount,
            ) ?: return Result.failure(IllegalStateException("프레임 병합에 실패했습니다"))

            val nv21Size = width * height * 3 / 2
            val nv21 = ByteArray(nv21Size)
            val converted = NativeMultiFrame.yuv420ToNv21(
                y = mergedY, u = capturedU, v = capturedV,
                width = width, height = height,
                yStride = yStride, uStride = uStride, vStride = vStride,
                uPixelStride = uPixelStride, vPixelStride = vPixelStride,
                out = nv21,
            )
            if (!converted) return Result.failure(IllegalStateException("NV21 변환에 실패했습니다"))

            val jpegOut = ByteArrayOutputStream()
            val yuvImage = YuvImage(nv21, ImageFormat.NV21, width, height, null)
            val compressed = yuvImage.compressToJpeg(android.graphics.Rect(0, 0, width, height), 98, jpegOut)
            if (!compressed) return Result.failure(IllegalStateException("JPEG 인코딩에 실패했습니다"))

            // Same framing rule as single shots: crop to the selected ratio when the sensor has no
            // native size for it (multi-frame always merges a 4:3 YUV stream).
            val mergedCrop = RatioSizing.centeredCrop(SizeInfo(width, height), stillAspect.ratio)
            val mergedRoll = normalizeRoll(horizonRollDegrees)
            val mergedBytes = if (mergedCrop != null || mergedRoll != 0f) {
                // Multi-frame JPEG is encoded directly from the sensor-oriented YUV buffer and receives
                // its display rotation as EXIF in CameraViewModel.writeJpegWithOrientation(). Keep this
                // render in sensor coordinates; the later EXIF tag rotates it exactly once.
                renderJpeg(
                    jpegOut.toByteArray(),
                    stillAspect.ratio,
                    mergedRoll,
                    fallbackOrientationDegrees = 0,
                ) ?: jpegOut.toByteArray()
            } else {
                jpegOut.toByteArray()
            }

            AiproLog.i(TAG, "multi-frame ${stats.framesUsed}f mode=$mergeMode noiseRatio=${"%.2f".format(stats.noiseRatio)} chroma=${chromaWidth}x$chromaHeight")
            return Result.success(
                MultiFrameCapture(
                    jpegBytes = mergedBytes,
                    width = mergedCrop?.width ?: width,
                    height = mergedCrop?.height ?: height,
                    framesRequested = frameCount,
                    framesUsed = stats.framesUsed,
                    mode = mergeMode,
                    motionRatio = stats.motionRatio,
                    noiseRatio = stats.noiseRatio,
                    meanShiftPx = stats.meanShiftPx,
                    mergeMillis = System.currentTimeMillis() - mergeStart,
                    orientationDegrees = PreviewTransform.jpegOrientation(
                        caps.sensorOrientation,
                        currentDisplayRotationDegrees(),
                        caps.facing == Facing.FRONT,
                    ),
                ),
            )
        } catch (t: Throwable) {
            AiproLog.e(TAG, "multi-frame capture failed", t)
            return Result.failure(t)
        } finally {
            pendingYuvFrame = null
            if (_state.value is EngineState.Capturing) _state.value = EngineState.Previewing(cameraId ?: "")
        }
    }

    /** Running average so averaged chroma never accumulates rounding drift. */
    private fun averageInto(target: ByteArray, incoming: ByteArray) {
        // Frame-averaging in-place would lose precision across many frames, so a simple running
        // mean on the stored buffer is used (each call adds one sample).
        averagedChromaSamples += 1
        val n = averagedChromaSamples
        val limit = minOf(target.size, incoming.size)
        for (i in 0 until limit) {
            val current = target[i].toInt() and 0xFF
            val next = incoming[i].toInt() and 0xFF
            target[i] = (((current * (n - 1)) + next) / n).toByte()
        }
    }

    private var averagedChromaSamples = 1

    private fun onMultiFrameImageAvailable() {
        val reader = multiFrameReader ?: return
        val image = runCatching { reader.acquireNextImage() }.getOrNull() ?: return
        val pending = pendingYuvFrame
        if (pending == null) {
            image.close()
            return
        }
        runCatching {
            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]
            val y = ByteArray(yPlane.buffer.remaining()).also { yPlane.buffer.get(it) }
            val u = ByteArray(uPlane.buffer.remaining()).also { uPlane.buffer.get(it) }
            val v = ByteArray(vPlane.buffer.remaining()).also { vPlane.buffer.get(it) }
            pending.complete(
                YuvFrame(
                    y = y, u = u, v = v,
                    width = image.width, height = image.height,
                    yRowStride = yPlane.rowStride, uRowStride = uPlane.rowStride, vRowStride = vPlane.rowStride,
                    uPixelStride = uPlane.pixelStride, vPixelStride = vPlane.pixelStride,
                    chromaWidth = image.width / 2, chromaHeight = image.height / 2,
                ),
            )
        }.onFailure { pending.completeExceptionally(it) }
        image.close()
    }

    private data class YuvFrame(
        val y: ByteArray,
        val u: ByteArray,
        val v: ByteArray,
        val width: Int,
        val height: Int,
        val yRowStride: Int,
        val uRowStride: Int,
        val vRowStride: Int,
        val uPixelStride: Int,
        val vPixelStride: Int,
        val chromaWidth: Int,
        val chromaHeight: Int,
    )

    // --------------------------------------------------------------------- video

    suspend fun startRecording(sink: MediaSink, withAudio: Boolean): Result<Long> {
        val caps = cameraId?.let { capabilities(it) } ?: return Result.failure(IllegalStateException("카메라가 열려 있지 않습니다"))
        val characteristics = characteristics ?: return Result.failure(IllegalStateException("카메라 특성 없음"))
        if (device == null) return Result.failure(IllegalStateException("카메라가 준비되지 않았습니다"))
        val availableVideoSizes = videoResolutionOptions()
        val requestedVideoSize = selectedVideoResolution()?.takeIf { it in availableVideoSizes }
        val requestedFps = selectedVideoFps()
        val selection = requestedVideoSize?.let { VideoProfileSelector.Selection(it, requestedFps) }
            ?: VideoProfileSelector.select(caps.videoSizes, targetFps = requestedFps, aspect = stillAspect)
            ?: return Result.failure(IllegalStateException("이 카메라는 MediaRecorder 출력 크기를 보고하지 않습니다"))
        if (selection.fps !in videoFpsOptions(selection.size)) {
            return Result.failure(IllegalStateException("${selection.size.width}×${selection.size.height}에서 ${selection.fps}fps를 지원하지 않습니다"))
        }
        if (selection.fps >= 120 && selection.size !in caps.highSpeedVideoSizes) {
            return Result.failure(IllegalStateException("고속 녹화 세션에서 이 해상도를 지원하지 않습니다"))
        }
        val highSpeedRequested = selection.fps >= 120
        val requestedRange = requestedDynamicRangeProfile
        if (requestedRange != DynamicRangeProfiles.STANDARD && highSpeedRequested) {
            return Result.failure(IllegalStateException("HDR10+는 일반 프레임률에서만 사용할 수 있습니다"))
        }
        val codecProfile = when (requestedRange) {
            DynamicRangeProfiles.HDR10_PLUS -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
            DynamicRangeProfiles.HDR10 -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
            DynamicRangeProfiles.HLG10 -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
            else -> null
        }
        val profileLevel = codecProfile?.let { findHevcProfileLevel(selection.size, selection.fps, it) }
        if (codecProfile != null && profileLevel == null) {
            return Result.failure(IllegalStateException("선택된 HDR 프로파일을 이 해상도·FPS의 HEVC 인코더가 지원하지 않습니다"))
        }
        val videoEncoder = if (codecProfile != null) MediaRecorder.VideoEncoder.HEVC
            else preferredVideoEncoder(selection.size, selection.fps)
        recordingCodecLabel = when (requestedRange) {
            DynamicRangeProfiles.HDR10_PLUS -> "HEVC Main10 HDR10+"
            DynamicRangeProfiles.HDR10 -> "HEVC Main10 HDR10"
            DynamicRangeProfiles.HLG10 -> "HEVC Main10 HLG"
            else -> if (videoEncoder == MediaRecorder.VideoEncoder.HEVC) "HEVC" else "H.264"
        }

        val target = runCatching { sink.createVideoTarget("video/mp4", ORIGINAL_VIDEO_DIR, "mp4") }
            .getOrElse { return Result.failure(it) }
        recordingFps = selection.fps
        recordingHighSpeed = highSpeedRequested
        recordingDynamicRangeProfile = requestedRange

        // MediaRecorder is a strict state machine:
        // sources -> output format -> output file -> codecs -> prepare().
        // Calling setAudioEncoder() before setOutputFormat() throws
        // "setAudioEncoder called in an invalid state(2)" and no file is ever written.
        val prepared = runCatching {
            val mediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(appContext) else @Suppress("DEPRECATION") MediaRecorder()
            mediaRecorder.setOnErrorListener { _, what, extra ->
                AiproLog.e(TAG, "MediaRecorder runtime error what=$what extra=$extra")
            }
            mediaRecorder.setOnInfoListener { _, what, extra ->
                AiproLog.i(TAG, "MediaRecorder info what=$what extra=$extra")
            }
            if (withAudio) mediaRecorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            mediaRecorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            mediaRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mediaRecorder.setOutputFile(target.fileDescriptor)
            mediaRecorder.setVideoSize(selection.size.width, selection.size.height)
            mediaRecorder.setVideoFrameRate(selection.fps)
            mediaRecorder.setVideoEncodingBitRate(VideoProfileSelector.estimateBitrate(selection.size, selection.fps))
            mediaRecorder.setVideoEncoder(videoEncoder)
            if (profileLevel != null) {
                mediaRecorder.setVideoEncodingProfileLevel(profileLevel.profile, profileLevel.level)
            }
            if (withAudio) {
                mediaRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                mediaRecorder.setAudioEncodingBitRate(192_000)
                mediaRecorder.setAudioSamplingRate(48_000)
                mediaRecorder.setAudioChannels(2)
            }
            mediaRecorder.setOrientationHint(
                PreviewTransform.jpegOrientation(caps.sensorOrientation, currentDisplayRotationDegrees(), caps.facing == Facing.FRONT),
            )
            mediaRecorder.prepare()
            mediaRecorder
        }
        prepared.onFailure { error ->
            recordingHighSpeed = false
            recordingFps = 30
            recordingDynamicRangeProfile = DynamicRangeProfiles.STANDARD
            runCatching { target.close() }
            runCatching { sink.delete(target.uri) }
            AiproLog.e(TAG, "recorder prepare failed size=${selection.size.width}x${selection.size.height} audio=$withAudio", error)
            return Result.failure(
                IllegalStateException("녹화 준비 실패: ${error.javaClass.simpleName}: ${error.message ?: "원인 미상"}", error),
            )
        }
        recorder = prepared.getOrThrow()
        recorderSurface = runCatching { recorder?.surface }.getOrNull()
            ?: run {
                releaseRecorder(deleteFile = true)
                runCatching { target.close() }
                runCatching { sink.delete(target.uri) }
                mode = CaptureMode.PHOTO
                recordingHighSpeed = false
                recordingFps = 30
                recordingDynamicRangeProfile = DynamicRangeProfiles.STANDARD
                recreateSession()
                return Result.failure(IllegalStateException("MediaRecorder surface 생성 실패"))
            }
        recorderTarget = target
        recorderSize = Size(selection.size.width, selection.size.height)
        mode = CaptureMode.VIDEO
        try {
            // A constrained-high-speed session requires EVERY output surface, including the
            // TextureView preview, to use a size advertised in the high-speed size list.
            // Keep the preview and encoder surfaces at the same supported FHD/HD size.
            if (highSpeedRequested) configureHighSpeedPreviewSize(recorderSize!!)
            val configured = withTimeoutOrNull(8_000L) {
                recreateSessionForRecording()
                true
            } ?: false
            check(configured) { "녹화 세션 구성 시간 초과" }
            val started = withContext(Dispatchers.Main.immediate) {
                runCatching {
                    recorder?.start() ?: error("MediaRecorder가 준비되지 않았습니다")
                    applyRecordingRepeatingRequest()
                    videoCaptureFrameCount = 0L
                    recordStartedAt = System.currentTimeMillis()
                    _state.value = EngineState.Recording(cameraId ?: "", recordStartedAt)
                    recordStartedAt
                }
            }
            started.onFailure { error ->
                AiproLog.e(TAG, "recorder start failed", error)
                closeSession()
                releaseRecorder(deleteFile = true)
                runCatching { sink.delete(target.uri) }
                recordStartedAt = 0L
                mode = CaptureMode.PHOTO
                recordingHighSpeed = false
                recordingFps = 30
                recordingDynamicRangeProfile = DynamicRangeProfiles.STANDARD
                restorePreviewSizeAfterHighSpeed()
                recreateSession()
                _state.value = EngineState.Error("녹화 시작 실패", error)
            }
            return started
        } catch (error: Throwable) {
            AiproLog.e(TAG, "recording session setup failed", error)
            closeSession()
            releaseRecorder(deleteFile = true)
            runCatching { sink.delete(target.uri) }
            recordStartedAt = 0L
            mode = CaptureMode.PHOTO
            recordingHighSpeed = false
            recordingFps = 30
            recordingDynamicRangeProfile = DynamicRangeProfiles.STANDARD
            restorePreviewSizeAfterHighSpeed()
            recreateSession()
            _state.value = EngineState.Error("녹화 세션 구성 실패", error)
            return Result.failure(error)
        }
    }

    private suspend fun recreateSessionForRecording() {
        closeSession()
        val surfaces = mutableListOf<Surface>()
        previewSurface?.let { surfaces += it }
        recorderSurface?.let { surfaces += it }
        val device = device ?: return
        require(surfaces.size == 2) { "녹화 세션은 프리뷰와 인코더 두 출력만 사용해야 합니다" }
        sessionSurfaces.clear()
        sessionSurfaces.addAll(surfaces)
        suspendCancellableCoroutine<Unit> { cont ->
            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(newSession: CameraCaptureSession) {
                    session = newSession
                    if (recorder == null) applyRepeatingRequest()
                    if (cont.isActive) cont.resume(Unit)
                }

                override fun onConfigureFailed(failedSession: CameraCaptureSession) {
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("녹화 세션 구성 실패"))
                }
            }
            try {
                @Suppress("DEPRECATION")
                if (recordingHighSpeed) {
                    device.createConstrainedHighSpeedCaptureSession(surfaces, callback, handler)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                    recordingDynamicRangeProfile != DynamicRangeProfiles.STANDARD
                ) {
                    val colorSpace = supportedRecordingColorSpace(recordingDynamicRangeProfile)
                        ?: error("이 HDR 프로파일과 호환되는 PRIVATE 출력 색공간이 없습니다")
                    val outputs = surfaces.map { surface ->
                        OutputConfiguration(surface).apply {
                            setDynamicRangeProfile(recordingDynamicRangeProfile)
                        }
                    }
                    val executor = Executor { command -> handler.post(command) }
                    val configuration = SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR,
                        outputs,
                        executor,
                        callback,
                    ).apply { setColorSpace(colorSpace) }
                    device.createCaptureSession(configuration)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    recordingDynamicRangeProfile != DynamicRangeProfiles.STANDARD
                ) {
                    val outputs = surfaces.map { surface ->
                        OutputConfiguration(surface).apply {
                            setDynamicRangeProfile(recordingDynamicRangeProfile)
                        }
                    }
                    device.createCaptureSessionByOutputConfigurations(outputs, callback, handler)
                } else {
                    device.createCaptureSession(surfaces, callback, handler)
                }
            } catch (error: Throwable) {
                if (cont.isActive) cont.resumeWithException(error)
            }
        }
    }

    suspend fun stopRecording(sink: MediaSink): Result<VideoOutcome> {
        val target = recorderTarget ?: return Result.failure(IllegalStateException("녹화 중이 아닙니다"))
        val size = recorderSize ?: Size(1920, 1080)
        val completedDynamicRangeProfile = recordingDynamicRangeProfile
        val completedFlatLogStyle = videoFlatLogEnabled &&
            completedDynamicRangeProfile == DynamicRangeProfiles.STANDARD
        val completedCodecLabel = recordingCodecLabel
        // MediaRecorder.stop() throws "stop failed" when the encoder has not produced a
        // complete MP4 sample/keyframe yet. Samsung's camera/HEVC pipeline can take longer
        // to emit its first decodable sample, so keep the recorder running for at least 1.2 s.
        val elapsed = if (recordStartedAt > 0L) System.currentTimeMillis() - recordStartedAt else 0L
        if (recordStartedAt > 0L && elapsed < MIN_RECORDING_READY_MS) {
            delay(MIN_RECORDING_READY_MS - elapsed)
        }
        val duration = if (recordStartedAt > 0) System.currentTimeMillis() - recordStartedAt else 0L
        AiproLog.i(TAG, "stopping recording durationMs=$duration cameraFrames=$videoCaptureFrameCount")
        runCatching { session?.stopRepeating() }
        // Do not insert an arbitrary post-stop delay: stop() must finalize the muxer while the
        // MediaRecorder still owns its surface and file descriptor.
        val stopResult = runCatching { recorder?.stop() ?: error("MediaRecorder가 사라졌습니다") }
        releaseRecorder(deleteFile = false)
        recordStartedAt = 0L
        mode = CaptureMode.PHOTO
        recordingHighSpeed = false
        recordingFps = 30
        recordingDynamicRangeProfile = DynamicRangeProfiles.STANDARD
        restorePreviewSizeAfterHighSpeed()
        recreateSession()
        stopResult.onFailure { error ->
            AiproLog.e(TAG, "recorder stop failed", error)
            runCatching { sink.delete(target.uri) }
            _state.value = EngineState.Error("녹화 종료 실패: ${error.message}", error)
            return Result.failure(error)
        }
        _state.value = EngineState.Previewing(cameraId ?: "")
        return Result.success(
            VideoOutcome(
                uri = target.uri,
                path = target.relativePath,
                durationMs = duration,
                sizeBytes = runCatching { sink.fileSize(target.uri) }.getOrDefault(0L),
                width = size.width,
                height = size.height,
                codec = completedCodecLabel,
                dynamicRangeProfile = dynamicRangeProfileName(completedDynamicRangeProfile),
                flatLogStyle = completedFlatLogStyle,
            ),
        )
    }

    private fun dynamicRangeProfileName(profile: Long): String = when (profile) {
        DynamicRangeProfiles.HLG10 -> "HLG10"
        DynamicRangeProfiles.HDR10 -> "HDR10"
        DynamicRangeProfiles.HDR10_PLUS -> "HDR10_PLUS"
        else -> "SDR"
    }

    private fun configureHighSpeedPreviewSize(size: Size) {
        if (previewSizeBeforeHighSpeed == null) previewSizeBeforeHighSpeed = previewSize
        previewSize = size
        previewTexture?.setDefaultBufferSize(size.width, size.height)
        capsForCurrentCamera()?.let { caps ->
            updateGeometry(caps)
            publishActiveCamera(caps)
        }
    }

    private fun restorePreviewSizeAfterHighSpeed() {
        val previous = previewSizeBeforeHighSpeed ?: return
        previewSizeBeforeHighSpeed = null
        previewSize = previous
        previewTexture?.setDefaultBufferSize(previous.width, previous.height)
        capsForCurrentCamera()?.let { caps ->
            updateGeometry(caps)
            publishActiveCamera(caps)
        }
    }

    private fun releaseRecorder(deleteFile: Boolean) {
        runCatching { recorder?.reset() }
        runCatching { recorder?.release() }
        recorder = null
        recorderSurface = null
        recorderSize = null
        // The MediaStore entry is closed either way; the caller deletes it when the take failed.
        recorderTarget?.let { runCatching { it.close() } }
        recorderTarget = null
        if (deleteFile) AiproLog.w(TAG, "recording discarded")
    }

    /** Prefer HEVC only when an actual encoder advertises this exact size/rate pair. */
    private fun findHevcProfileLevel(
        size: SizeInfo,
        fps: Int,
        requiredProfile: Int? = null,
    ): MediaCodecInfo.CodecProfileLevel? = runCatching {
        MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .asSequence()
            .filter { info -> info.isEncoder && info.supportedTypes.any { it.equals("video/hevc", ignoreCase = true) } }
            .mapNotNull { info ->
                runCatching {
                    val caps = info.getCapabilitiesForType("video/hevc")
                    if (caps.videoCapabilities?.areSizeAndRateSupported(size.width, size.height, fps.toDouble()) != true) {
                        return@runCatching null
                    }
                    caps.profileLevels.firstOrNull { level ->
                        requiredProfile == null || level.profile == requiredProfile
                    }
                }.getOrNull()
            }
            .firstOrNull()
    }.getOrNull()

    private fun preferredVideoEncoder(size: SizeInfo, fps: Int): Int =
        if (findHevcProfileLevel(size, fps) != null) MediaRecorder.VideoEncoder.HEVC
        else MediaRecorder.VideoEncoder.H264

    // -------------------------------------------------------------------- teardown

    private fun closeSession() {
        sessionSurfaces.clear()
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        session = null
        repeatingRequest = null
    }

    private fun closeDevice() {
        runCatching { device?.close() }
        device = null
        jpegReader?.close(); jpegReader = null
        rawReader?.close(); rawReader = null
        analysisReader?.close(); analysisReader = null
        multiFrameReader?.close(); multiFrameReader = null
    }

    suspend fun shutdown() {
        if (!closing.compareAndSet(false, true)) return
        withContext(Dispatchers.Main.immediate) {
            closeSession()
            releaseRecorder(deleteFile = false)
            closeDevice()
            detachPreviewTexture()
            _state.value = EngineState.Closed
            thread.quitSafely()
        }
    }

    private fun publishActiveCamera(caps: CameraCapabilities) {
        _activeCamera.value = ActiveCamera(
            descriptor = CapabilityProbe.descriptor(caps),
            capabilities = caps,
            previewSize = SizeInfo(previewSize.width, previewSize.height),
            stillSize = SizeInfo(stillSize.width, stillSize.height),
            mode = mode,
            manual = manual,
        )
    }

    fun setDisplayRotationDegrees(degrees: Int) {
        displayRotationDegrees = ((degrees % 360) + 360) % 360
        _activeCamera.value?.let { active ->
            _previewGeometry.value = PreviewTransform.compute(
                bufferWidth = previewSize.width,
                bufferHeight = previewSize.height,
                viewWidth = viewSize.width,
                viewHeight = viewSize.height,
                sensorOrientation = active.capabilities.sensorOrientation,
                displayRotationDegrees = displayRotationDegrees,
                facingFront = active.capabilities.facing == Facing.FRONT,
            )
        }
    }

    private fun currentDisplayRotationDegrees(): Int = displayRotationDegrees

    private data class PendingStill(
        val target: SinkTarget,
        val rawTarget: SinkTarget?,
        val deferred: CompletableDeferred<Result<StillMeta>>,
        val crop: CropRect? = null,
        val orientationDegrees: Int = 0,
        val horizonRollDegrees: Float = 0f,
        val format: StillFormat = StillFormat.JPEG,
    )

    /** Rolls below this are sensor noise, not a real tilt; re-encoding for them would be wasteful. */
    private fun normalizeRoll(degrees: Float): Float {
        if (degrees.isNaN()) return 0f
        val value = ((degrees % 360f) + 360f) % 360f
        val signed = if (value > 180f) value - 360f else value
        return if (abs(signed) < 0.75f) 0f else signed
    }

    /** EXIF orientation of a JPEG held in memory (0 if absent/unreadable). */
    private fun exifOrientation(bytes: ByteArray): Int = runCatching {
        android.media.ExifInterface(java.io.ByteArrayInputStream(bytes)).getAttributeInt(
            android.media.ExifInterface.TAG_ORIENTATION,
            android.media.ExifInterface.ORIENTATION_NORMAL,
        )
    }.getOrDefault(android.media.ExifInterface.ORIENTATION_NORMAL)

    /**
     * Rotation the HAL stored *only as an EXIF tag* instead of rotating the pixels. Samsung leaves
     * the buffer in sensor orientation, so this is almost always 90 on the Z Flip 6.
     */
    private fun exifRotationDegrees(orientation: Int): Int = when (orientation) {
        android.media.ExifInterface.ORIENTATION_ROTATE_90,
        android.media.ExifInterface.ORIENTATION_TRANSPOSE,
        -> 90
        android.media.ExifInterface.ORIENTATION_ROTATE_180,
        android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL,
        -> 180
        android.media.ExifInterface.ORIENTATION_ROTATE_270,
        android.media.ExifInterface.ORIENTATION_TRANSVERSE,
        -> 270
        else -> 0
    }

    /**
     * Crops the captured JPEG to [aspect] (landscape-defined) and/or levels it by [rollDegrees],
     * then re-encodes at quality 98 — one decode and one encode for both operations.
     *
     * Two things matter here:
     *  * The HAL usually writes sensor-orientation pixels plus an EXIF rotation tag. `BitmapFactory`
     *    ignores EXIF, so re-encoding without handling it produced a landscape file with no tag at
     *    all — the "portrait phone, 90° rotated photo" bug. The rotation is therefore baked into the
     *    pixels and the output carries no orientation tag.
     *  * Leveling rotates the pixels, so the empty corners are removed by keeping the largest
     *    inscribed rectangle of the requested aspect (see [PreviewMath]) — the same maths the preview
     *    uses, so what is framed is what is saved.
     *
     * Returns null on failure so the caller can fall back to the untouched bytes instead of writing
     * a broken file.
     */
    private fun renderJpeg(
        bytes: ByteArray,
        aspect: Float,
        rollDegrees: Float,
        fallbackOrientationDegrees: Int,
        quality: Int = 98,
    ): ByteArray? = runCatching {
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options()) ?: return null
        val exifRotation = exifRotationDegrees(exifOrientation(bytes))
        val sourcePortrait = source.height > source.width
        val expectedPortrait = fallbackOrientationDegrees % 180 != 0
        val axesMismatch = source.width != source.height && sourcePortrait != expectedPortrait

        // Prefer the camera request's orientation when the decoded pixels have the wrong axes.
        // If the pixels already have the expected portrait/landscape shape, strip a redundant
        // quarter-turn EXIF tag instead of applying it a second time. A 180° EXIF tag still matters.
        val orientationRotation = when {
            axesMismatch && fallbackOrientationDegrees % 180 != 0 ->
                ((fallbackOrientationDegrees % 360) + 360) % 360
            axesMismatch && exifRotation % 180 != 0 -> exifRotation
            axesMismatch -> 90
            exifRotation % 180 == 0 -> exifRotation
            else -> 0
        }
        val totalRotation = orientationRotation - rollDegrees
        // Output framing follows the requested camera/display orientation, not the current roll.
        // Otherwise crossing 45° while levelling would suddenly flip a portrait JPEG to landscape.
        val outputAspect = if (expectedPortrait) 1f / aspect else aspect
        val (outWidth, outHeight) = PreviewMath.largestInscribedAspectRect(
            source.width,
            source.height,
            outputAspect,
            totalRotation,
        )
        val output = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
        try {
            val canvas = android.graphics.Canvas(output)
            val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
            // Use the post-rotation output bounds. Passing the pre-rotation crop dimensions here
            // left unused pixels/cropping at 90° and made horizon-locked photos look corrupted.
            val fill = PreviewMath.levelFillScale(
                source.width,
                source.height,
                outWidth,
                outHeight,
                totalRotation,
            )
            val matrix = Matrix()
            matrix.postTranslate(-source.width / 2f, -source.height / 2f)
            matrix.postScale(fill, fill)
            matrix.postRotate(totalRotation)
            matrix.postTranslate(outWidth / 2f, outHeight / 2f)
            canvas.drawBitmap(source, matrix, paint)
            val out = java.io.ByteArrayOutputStream()
            if (!output.compress(Bitmap.CompressFormat.JPEG, quality, out)) return null
            AiproLog.i(
                TAG,
                "render ${source.width}x${source.height} → ${outWidth}x${outHeight} " +
                    "(ratio=$aspect exif=${exifRotation}° applied=${orientationRotation}° roll=${"%.1f".format(rollDegrees)}°)",
            )
            out.toByteArray()
        } finally {
            source.recycle()
            output.recycle()
        }
    }.onFailure { AiproLog.e(TAG, "ratio/level render failed", it) }.getOrNull()

    private data class StillMeta(
        val width: Int,
        val height: Int,
        val iso: Int?,
        val exposureTimeNs: Long?,
        val byteCount: Int,
    )
}
