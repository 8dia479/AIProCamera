package com.aipro.app

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Build
import com.aipro.camera.discovery.CameraCapabilities
import com.aipro.camera.discovery.SizeInfo
import com.aipro.camera.discovery.CameraDescriptor
import com.aipro.camera.discovery.CapabilityProbe
import com.aipro.camera.engine.CameraController
import com.aipro.camera.engine.CaptureOutcome
import com.aipro.camera.engine.EngineState
import com.aipro.camera.engine.FrameInfo
import com.aipro.camera.capture.AspectRatioOption
import com.aipro.camera.engine.MultiFrameCapture
import com.aipro.camera.engine.MultiFrameMode
import com.aipro.camera.engine.StillCaptureRequest
import com.aipro.camera.engine.StillFormat
import com.aipro.camera.engine.VideoOutcome
import com.aipro.camera.video.LivePreviewProcessor
import com.aipro.camera.video.VideoJob
import com.aipro.camera.video.HorizonSample
import com.aipro.camera.video.VideoPostProcessor
import com.aipro.camera.video.VideoTone
import com.aipro.camera.video.CubeLutParser
import com.aipro.camera.stabilizer.HorizonLockController
import com.aipro.camera.stabilizer.HorizonFusion
import com.aipro.app.video.VideoEnhanceScheduler
import android.view.Surface
import com.aipro.camera.manual.FlashMode
import com.aipro.camera.manual.ManualSettings
import com.aipro.camera.preview.PreviewGeometry
import com.aipro.camera.preview.PreviewTransform
import com.aipro.common.AiproLog
import com.aipro.common.CaptureMode
import com.aipro.common.Facing
import com.aipro.common.LensType
import com.aipro.common.CaptureRecord
import com.aipro.common.DeviceProfile
import com.aipro.common.ProcessingStatus
import com.aipro.common.ShootingPurpose
import com.aipro.ai.backend.BackendReport
import com.aipro.ai.backend.BackendProbe
import com.aipro.ai.model.ModelManager
import com.aipro.ai.model.ModelManifest
import com.aipro.ai.model.ModelTask
import com.aipro.ai.performance.PerformanceGovernor
import com.aipro.ai.pipeline.EnhanceQueue
import com.aipro.ai.pipeline.PhotoEnhancer
import com.aipro.ai.pipeline.QueueState
import com.aipro.ai.scene.SceneAnalyzer
import com.aipro.ai.scene.HorizonModelAnalyzer
import com.aipro.app.ai.MediaStoreCaptureSource
import com.aipro.app.ai.MediaStoreEnhancedDestination
import com.aipro.app.ai.SidecarJobStore
import com.aipro.app.ui.CameraUiStyle
import com.aipro.app.ui.SettingsStore
import com.aipro.storage.MediaStoreSink
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.content.ContentUris
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import java.io.File

enum class GalleryMediaType { PHOTO, VIDEO }

data class EraseMaskPoint(val x: Float, val y: Float)
data class EraseMaskStroke(val points: List<EraseMaskPoint>)

data class VideoLutOption(
    val displayName: String,
    val path: String,
)

data class GalleryItem(
    val uri: String,
    val type: GalleryMediaType,
    val displayName: String,
    val dateAddedSeconds: Long,
    val width: Int,
    val height: Int,
    val relativePath: String,
    val codec: String = "",
    val dynamicRangeProfile: String = "SDR",
    val flatLogStyle: Boolean = false,
    val hdrSource: Boolean = false,
)

data class CameraUiState(
    val cameras: List<CameraDescriptor> = emptyList(),
    val selectedCameraId: String? = null,
    val capabilities: CameraCapabilities? = null,
    val engineState: EngineState = EngineState.Idle,
    val frame: FrameInfo = FrameInfo(),
    val geometry: PreviewGeometry? = null,
    val mode: CaptureMode = CaptureMode.PHOTO,
    val purpose: ShootingPurpose = ShootingPurpose.AUTO,
    val nightMode: Boolean = false,
    val manual: ManualSettings = ManualSettings(),
    val captureRaw: Boolean = false,
    val showProPanel: Boolean = false,
    val message: String? = null,
    val lastPhotoUri: String? = null,
    val lastVideo: VideoOutcome? = null,
    val capabilityJson: String? = null,
    val recordingStartedAt: Long? = null,
    val deviceProfile: DeviceProfile = DeviceProfile(),
    val uiStyle: CameraUiStyle = CameraUiStyle.GALAXY,
    val showGrid: Boolean = true,
    // --- AI (stage 3) ---
    val aiBackend: BackendReport = BackendReport.UNKNOWN,
    val aiQueue: QueueState = QueueState(),
    val installedModels: List<ModelManifest> = emptyList(),
    val aiAutoEnhance: Boolean = false,
    val hdrEnabled: Boolean = false,
    val multiFrameSummary: String? = null,
    val realtimeProcessing: Boolean = false,
    val focusPeaking: Boolean = false,
    val videoJobs: List<VideoJob> = emptyList(),
    val horizonLock: Boolean = false,
    val horizonRollDegrees: Float = 0f,
    val horizonSupported: Boolean = false,
    val horizonStatus: String = "꺼짐",
    val horizonAiAngleDegrees: Float? = null,
    val horizonAiConfidence: Float = 0f,
    val horizonAiAvailable: Boolean = false,
    val thermalLevel: String = "FULL",
    val thermalLabel: String = "정상",
    val aspectRatio: AspectRatioOption = AspectRatioOption.RATIO_4_3,
    val supportedRatios: List<AspectRatioOption> = AspectRatioOption.entries,
    val videoResolution: SizeInfo? = null,
    val videoFps: Int = 60,
    val videoHdr10PlusSupported: Boolean = false,
    val videoHdr10PlusEnabled: Boolean = false,
    val videoFlatLogSupported: Boolean = false,
    val videoFlatLogEnabled: Boolean = false,
    val photoResolution: SizeInfo? = null,
    val stillFormat: StillFormat = StillFormat.JPEG,
    val showRatioSheet: Boolean = false,
    val flashMode: FlashMode = FlashMode.OFF,
    val flashAvailable: Boolean = false,
    val actionMode: Boolean = false,
    val displayRotationDegrees: Int = 0,
    /** "AUTO" or an absolute degree value as text; default 0°. */
    val previewRotationMode: String = "0",
    val aiMaxUpscale: Int = 1,
    val showAiSheet: Boolean = false,
    val showGallery: Boolean = false,
    val galleryItems: List<GalleryItem> = emptyList(),
    val selectedGalleryItem: GalleryItem? = null,
    val coverFillPreview: Boolean = true,
    val installedVideoLuts: List<VideoLutOption> = emptyList(),
    val selectedVideoLutPath: String? = null,
)

class CameraViewModel(app: Application) : AndroidViewModel(app) {

    private val controller = CameraController(app)
    private val sink = MediaStoreSink(app)
    private val settings = SettingsStore(app)

    // ---------------------------------------------------------------- AI layer
    private val modelManager = ModelManager(app)
    private val governor = PerformanceGovernor(app)
    private val sceneAnalyzer = SceneAnalyzer(modelManager)
    private val horizonModelAnalyzer = HorizonModelAnalyzer(modelManager)
    private val horizonAiBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var latestAiHorizonEstimate: HorizonFusion.VisionEstimate? = null
    private val enhancer = PhotoEnhancer(modelManager, sceneAnalyzer)
    private val captureSource = MediaStoreCaptureSource(app)
    private val enhancedDestination = MediaStoreEnhancedDestination(sink, app)
    private val enhanceQueue = EnhanceQueue(
        enhancer = enhancer,
        sceneAnalyzer = sceneAnalyzer,
        governor = governor,
        store = SidecarJobStore(sink.sidecarStore()),
        source = captureSource,
        destination = enhancedDestination,
        scope = viewModelScope,
        maxUpscale = 1,
    )

    private val videoScheduler = VideoEnhanceScheduler(app)

    private val horizonController = HorizonLockController(app)
    private val _horizonRollFlow = MutableStateFlow(0f)
    @Volatile private var lastPreviewRollPublishNanos = 0L
    private var actionModeOwnsHorizonLock = false
    private val recordingHorizonSamples = mutableListOf<HorizonSample>()
    private var lastHorizonSampleUs = 0L
    @Volatile private var recordingSensorStartNanos = 0L

    private var liveProcessor: LivePreviewProcessor? = null
    private var previewTextureRef: android.graphics.SurfaceTexture? = null
    private var previewViewSize: Pair<Int, Int> = 1080 to 1920

    private val _ui = MutableStateFlow(CameraUiState())
    val ui: StateFlow<CameraUiState> = _ui.asStateFlow()

    init {
        controller.horizonAiEnabled = modelManager.modelFor(ModelTask.HORIZON_ESTIMATION) != null
        val style = settings.uiStyle
        val rotationMode = settings.previewRotationMode
        settings.lastAspectRatio
            ?.let { name -> runCatching { AspectRatioOption.valueOf(name) }.getOrNull() }
            ?.let { controller.setAspectRatio(it) }
        refreshVideoLuts()
        _ui.update {
            it.copy(
                uiStyle = style,
                previewRotationMode = rotationMode,
                showGrid = settings.showGrid,
                // The pro design keeps the exposure panel open by default; the Galaxy design does not.
                showProPanel = style == CameraUiStyle.PRO,
            )
        }
        val cameras = controller.discoverCameras()
        // Start on the main 1x rear camera rather than the first enumerated ultra-wide module.
        val defaultCamera = cameras.firstOrNull { it.facing == Facing.BACK && it.lensType == LensType.WIDE }
            ?: cameras.firstOrNull { it.facing == Facing.BACK }
            ?: cameras.firstOrNull()
        _ui.update { it.copy(cameras = cameras, selectedCameraId = defaultCamera?.cameraId) }
        viewModelScope.launch { controller.state.collect { state -> _ui.update { it.copy(engineState = state) } } }
        viewModelScope.launch { controller.frameInfo.collect { frame -> _ui.update { it.copy(frame = frame) } } }
        viewModelScope.launch { controller.previewGeometry.collect { geo -> _ui.update { it.copy(geometry = geo) } } }
        viewModelScope.launch {
            controller.activeCamera.collect { active ->
                if (active != null) {
                    _ui.update {
                        it.copy(
                            capabilities = active.capabilities,
                            manual = active.manual,
                            mode = active.mode,
                            flashAvailable = active.capabilities.flashAvailable,
                            // Video can only use ratios the encoder really supports (no cropping).
                            supportedRatios = controller.supportedRatios(video = active.mode == CaptureMode.VIDEO),
                            videoResolution = controller.selectedVideoResolution(),
                            videoFps = controller.selectedVideoFps(),
                            videoHdr10PlusSupported = controller.isVideoHdr10PlusSupported(),
                            videoHdr10PlusEnabled = controller.isVideoHdr10PlusEnabled(),
                            videoFlatLogSupported = controller.isVideoFlatLogSupported(),
                            videoFlatLogEnabled = controller.isVideoFlatLogEnabled(),
                            photoResolution = controller.selectedPhotoResolution(),
                            stillFormat = controller.selectedStillFormat(),
                        )
                    }
                    ensureGeometry()
                }
            }
        }
        syncRecordingState()
        setupAi()
        _ui.update {
            it.copy(
                aspectRatio = controller.aspectRatio,
                supportedRatios = controller.supportedRatios(video = false),
            )
        }
        // Jobs recorded before a restart still owe their enhanced output; resume them all.
        videoScheduler.resumeOutstanding()
        refreshVideoJobs()
        _ui.update {
            it.copy(
                horizonSupported = horizonController.isSupported,
                thermalLabel = governor.thermalLabel(),
                thermalLevel = governor.level().name,
            )
        }
        // Optional learned horizon estimate runs on a single background coroutine. A busy
        // inference drops the newest frame rather than queueing stale frames behind the camera.
        controller.onHorizonLumaFrame = { bytes, width, height, rowStride, pixelStride, timestamp ->
            val model = modelManager.modelFor(ModelTask.HORIZON_ESTIMATION)
            if (model != null && _ui.value.horizonLock && horizonAiBusy.compareAndSet(false, true)) {
                viewModelScope.launch(Dispatchers.Default) {
                    try {
                        val estimate = horizonModelAnalyzer.analyze(
                            bytes, width, height, rowStride, pixelStride, timestamp,
                        )
                        if (estimate != null) {
                            latestAiHorizonEstimate = HorizonFusion.VisionEstimate(
                                angleDegrees = estimate.angleDegrees,
                                confidence = estimate.confidence,
                                timestampNanos = estimate.timestampNanos,
                            )
                            _ui.update {
                                it.copy(
                                    horizonAiAngleDegrees = estimate.angleDegrees.takeIf { estimate.isUsable },
                                    horizonAiConfidence = estimate.confidence,
                                    horizonAiAvailable = true,
                                )
                            }
                        }
                    } finally {
                        horizonAiBusy.set(false)
                    }
                }
            }
        }

        // Capture the fused sensor stream directly at sensor cadence for video. The UI
        // StateFlow is intentionally not used for this: it can conflate fast samples.
        horizonController.onSample = { timestampNanos, roll ->
            // Update the still-capture angle directly on the sensor thread; waiting for the
            // conflated StateFlow/UI collector can leave a stale angle during a fast turn.
            val lockEnabled = _ui.value.horizonLock && horizonController.isSupported
            val fusedRoll = if (lockEnabled) fusedHorizonRoll(roll, timestampNanos) else 0f
            controller.setHorizonRoll(fusedRoll)
            if (lastPreviewRollPublishNanos == 0L || timestampNanos - lastPreviewRollPublishNanos >= 8_333_333L) {
                _horizonRollFlow.value = fusedRoll
                lastPreviewRollPublishNanos = timestampNanos
            }
            val startedAt = recordingSensorStartNanos
            if (startedAt > 0L) {
                val timeUs = ((timestampNanos - startedAt).coerceAtLeast(0L)) / 1_000L
                val recordedRoll = fusedRoll
                synchronized(recordingHorizonSamples) {
                    if (timeUs > lastHorizonSampleUs) {
                        recordingHorizonSamples += HorizonSample(timeUs, recordedRoll)
                        lastHorizonSampleUs = timeUs
                    }
                }
            }
        }

        horizonController.onMotionSample = { timestampNanos, pitchDegrees, yawDegrees, rollDegrees ->
            // The action crop tracks full 3-axis pose at sensor cadence; camera requests
            // throttle updates to 60 Hz and clamp the window to the active sensor array.
            if (_ui.value.actionMode && _ui.value.mode == CaptureMode.VIDEO) {
                controller.setActionMotion(pitchDegrees, yawDegrees, timestampNanos)
            }
            controller.setHorizonRoll(
                if (_ui.value.horizonLock && horizonController.isSupported) {
                    fusedHorizonRoll(rollDegrees, timestampNanos)
                } else 0f,
            )
        }

        // Sensor roll feeds the live preview and photo capture. Video samples are captured
        // separately above so they retain the full sensor timestamp cadence.
        viewModelScope.launch {
            // The sensor controller publishes a smooth 120 Hz roll flow; the status text below
            // is independently throttled so high-rate sensor callbacks never flood Compose.
            var lastUiUpdateNanos = 0L
            horizonController.rollDegrees.collect { roll ->
                // The preview matrix (TextureView.setTransform) applies the leveling, so the GL tone
                // chain must NOT rotate as well or the frame would be leveled twice.
                // The sensor flow may still emit while the feature is disabled (for example,
                // during start/stop transitions). Never pass raw device roll into still capture
                // unless the user explicitly enabled horizon lock.
                val lockEnabled = _ui.value.horizonLock && horizonController.isSupported
                // The high-rate sensor callback already forwards the fused value to the preview
                // and capture path. Use the same fusion for the lower-rate status display.
                val now = System.nanoTime()
                val displayedRoll = if (lockEnabled) fusedHorizonRoll(roll, now) else 0f
                if (now - lastUiUpdateNanos > 200_000_000L) {
                    lastUiUpdateNanos = now
                    _ui.update {
                        if (it.horizonLock && horizonController.isSupported) {
                            it.copy(
                                horizonRollDegrees = displayedRoll,
                                horizonStatus = horizonController.statusLabel(),
                            )
                        } else {
                            it.copy(horizonRollDegrees = 0f, horizonStatus = "꺼짐")
                        }
                    }
                }
            }
        }
    }

    private fun setupAi() {
        viewModelScope.launch {
            enhanceQueue.state.collect { queue -> _ui.update { it.copy(aiQueue = queue) } }
        }
        viewModelScope.launch {
            // Select the verified runtime before resuming any persisted enhancement jobs.
            val report = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                BackendProbe.probe(getApplication())
            }
            enhanceQueue.setBackend(report.selected)
            _ui.update { it.copy(aiBackend = report) }
            val models = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                modelManager.installed()
            }
            _ui.update { it.copy(installedModels = models) }
            enhanceQueue.start()
        }
    }

    private fun syncRecordingState() {
        viewModelScope.launch {
            controller.state.collect { state ->
                val startedAt = (state as? EngineState.Recording)?.startedAtMs
                _ui.update { it.copy(recordingStartedAt = startedAt) }
            }
        }
    }

    // ------------------------------------------------------------------ preview

    fun attachPreview(texture: SurfaceTexture, width: Int, height: Int) {
        previewTextureRef = texture
        previewViewSize = width to height
        if (_ui.value.realtimeProcessing || _ui.value.focusPeaking) {
            startLiveProcessor(texture, width, height)
        } else {
            controller.attachPreviewTexture(texture, width, height)
        }
        ensureGeometry()
        val cameraId = _ui.value.selectedCameraId ?: return
        viewModelScope.launch {
            runCatching { controller.openCamera(cameraId) }
                .onFailure { error ->
                    AiproLog.e("ViewModel", "openCamera failed", error)
                    _ui.update { it.copy(message = "카메라를 열 수 없습니다: ${error.message}") }
                }
        }
    }

    fun detachPreview() {
        stopLiveProcessor()
        controller.detachPreviewTexture()
        previewTextureRef = null
    }

    /** Rebind the surviving TextureView and reopen Camera2 after returning from another app. */
    fun onHostResume() {
        val texture = previewTextureRef ?: return // TextureView will call attachPreview when recreated.
        val (width, height) = previewViewSize
        if (_ui.value.realtimeProcessing || _ui.value.focusPeaking) {
            if (liveProcessor == null) startLiveProcessor(texture, width, height)
        } else {
            controller.attachPreviewTexture(texture, width, height)
        }
        ensureGeometry()
        val id = _ui.value.selectedCameraId ?: return
        viewModelScope.launch {
            runCatching { controller.openCamera(id) }
                .onFailure { error ->
                    AiproLog.e("ViewModel", "resume camera failed", error)
                    _ui.update { it.copy(message = "카메라 복구 실패: ${error.message}") }
                }
        }
    }

    // ------------------------------------------------------------- real-time video

    /**
     * Switches the preview to the GL tone chain (stage 5). The chain reads camera frames and writes
     * them to the view surface, so the MediaRecorder's own surface keeps recording the untouched
     * original no matter what happens here; a GL failure falls back to the plain preview.
     */
    fun toggleRealtimeProcessing() {
        if (_ui.value.recordingStartedAt != null ||
            _ui.value.engineState is EngineState.Capturing ||
            _ui.value.engineState is EngineState.Opening
        ) {
            _ui.update { it.copy(message = "촬영/녹화 중에는 프리뷰 처리 경로를 바꿀 수 없어.") }
            return
        }
        val enable = !_ui.value.realtimeProcessing
        _ui.update { it.copy(realtimeProcessing = enable) }
        val texture = previewTextureRef ?: return
        val (width, height) = previewViewSize
        if (enable) {
            startLiveProcessor(texture, width, height)
        } else if (_ui.value.focusPeaking) {
            liveProcessor?.setTone(neutralPreviewTone())
            _ui.update { it.copy(message = "실시간 색보정 꺼짐 · 초점 피킹 오버레이는 유지") }
        } else {
            stopLiveProcessor()
            controller.attachPreviewTexture(texture, width, height)
            _ui.update { it.copy(message = "실시간 프리뷰 효과 꺼짐 · 기본 미리보기") }
        }
    }

    /** Preview-only red edge overlay. Recording and saved frames are never modified. */
    fun toggleFocusPeaking() {
        if (_ui.value.recordingStartedAt != null ||
            _ui.value.engineState is EngineState.Capturing ||
            _ui.value.engineState is EngineState.Opening
        ) {
            _ui.update { it.copy(message = "촬영/녹화 중에는 초점 피킹을 켜거나 끌 수 없어.") }
            return
        }
        val enable = !_ui.value.focusPeaking
        _ui.update { it.copy(focusPeaking = enable) }
        val texture = previewTextureRef ?: return
        val (width, height) = previewViewSize
        if (enable) {
            if (liveProcessor == null) startLiveProcessor(texture, width, height)
            liveProcessor?.setFocusPeaking(true)
        } else if (_ui.value.realtimeProcessing) {
            liveProcessor?.setFocusPeaking(false)
        } else {
            stopLiveProcessor()
            controller.attachPreviewTexture(texture, width, height)
            _ui.update { it.copy(message = "초점 피킹 꺼짐 · 기본 미리보기") }
        }
    }

    private fun neutralPreviewTone() = VideoTone(
        stretchLow = 0,
        stretchHigh = 255,
        contrast = 1f,
        saturation = 1f,
        sharpen = 0f,
        denoise = 0f,
        brightness = 0f,
        temperature = 0f,
        tint = 0f,
        shadows = 0f,
        highlights = 0f,
        gamma = 1f,
    )

    private fun startLiveProcessor(texture: android.graphics.SurfaceTexture, width: Int, height: Int) {
        stopLiveProcessor()
        val state = _ui.value
        val tone = if (state.realtimeProcessing) {
            VideoPostProcessor.toneFor(state.purpose.name, state.nightMode)
        } else neutralPreviewTone()
        val buffer = controller.activeCamera.value?.previewSize
        val processor = LivePreviewProcessor(
            viewSurface = Surface(texture),
            viewWidth = width.coerceAtLeast(1),
            viewHeight = height.coerceAtLeast(1),
            bufferWidth = buffer?.width ?: width.coerceAtLeast(1),
            bufferHeight = buffer?.height ?: height.coerceAtLeast(1),
            initialTone = tone,
        )
        val input = if (processor.start()) processor.cameraInputSurface else null
        if (input == null) {
            processor.stop()
            controller.attachPreviewTexture(texture, width, height)
            _ui.update {
                it.copy(
                    realtimeProcessing = false,
                    focusPeaking = false,
                    message = "실시간 GL 프리뷰 시작 실패 · 기본 미리보기 사용",
                )
            }
            return
        }
        liveProcessor = processor
        processor.setFocusPeaking(state.focusPeaking)
        controller.attachPreviewSurface(input, width, height)
        _ui.update {
            it.copy(
                message = if (state.realtimeProcessing) {
                    "실시간 프리뷰 색보정 켜짐 · 녹화 원본에는 미적용"
                } else if (state.focusPeaking) {
                    "초점 피킹 켜짐 · 초점이 맞은 고주파 윤곽을 빨간색으로 표시 · 프리뷰 전용"
                } else {
                    "프리뷰 GL 처리 켜짐"
                },
            )
        }
    }

    private fun stopLiveProcessor() {
        liveProcessor?.let { processor ->
            controller.detachPreviewSurface()
            processor.stop()
        }
        liveProcessor = null
    }

    private fun refreshLiveTone() {
        val state = _ui.value
        liveProcessor?.setTone(
            if (state.realtimeProcessing) VideoPostProcessor.toneFor(state.purpose.name, state.nightMode)
            else neutralPreviewTone(),
        )
    }

    // --------------------------------------------------------------- video jobs

    fun refreshVideoJobs() {
        _ui.update { it.copy(videoJobs = videoScheduler.jobs()) }
    }

    fun resumeVideoJobs() {
        val count = videoScheduler.resumeOutstanding()
        refreshVideoJobs()
        _ui.update { it.copy(message = "동영상 후처리 ${count}건 재개") }
    }

    // ------------------------------------------------------------ horizon lock

    /**
     * Experimental horizon lock. Sensor failures are contained here so an unavailable or busy
     * sensor service cannot terminate the camera Activity.
     */
    fun toggleHorizonLock() {
        if (!horizonController.isSupported) {
            _ui.update { it.copy(message = "이 기기에서 수평 잠금을 사용할 수 없습니다: ${horizonController.unsupportedReason}") }
            return
        }
        val enable = !_ui.value.horizonLock
        if (enable) {
            val startResult = runCatching { horizonController.start() }
            startResult.exceptionOrNull()?.let {
                AiproLog.e("ViewModel", "horizon lock start failed", it)
            }
            val started = startResult.getOrDefault(false)
            val initialRoll = if (started) fusedHorizonRoll(horizonController.rollDegrees.value, System.nanoTime()) else 0f
            controller.setHorizonRoll(initialRoll)
            _horizonRollFlow.value = initialRoll
            controller.setHorizonLockEnabled(started)
            if (started) lockedDisplayRotation = _ui.value.displayRotationDegrees
            _ui.update {
                it.copy(
                    horizonLock = started,
                    horizonStatus = horizonController.statusLabel(),
                    message = when {
                        started -> "수평 잠금 켜짐 · 최대 센서 속도 · 사진 1/1000초·ISO 3200 우선 · 동영상 후처리 보정"
                        startResult.isFailure -> "수평 잠금 시작 실패: ${startResult.exceptionOrNull()?.message ?: "센서 오류"}"
                        else -> "센서 등록 실패로 수평 잠금을 켤 수 없습니다"
                    },
                )
            }
        } else {
            // Close the video stabilization curve at the exact time the user disables the lock.
            // Without this zero sample, the post-processor would hold the last non-zero roll until
            // the end of the clip even though the feature had been switched off.
            val recordingStart = recordingSensorStartNanos
            if (recordingStart > 0L) {
                val timeUs = ((System.nanoTime() - recordingStart).coerceAtLeast(0L)) / 1_000L
                synchronized(recordingHorizonSamples) {
                    if (timeUs > lastHorizonSampleUs) {
                        recordingHorizonSamples += HorizonSample(timeUs, 0f)
                        lastHorizonSampleUs = timeUs
                    }
                }
            }
            runCatching { horizonController.stop() }
                .onFailure { AiproLog.e("ViewModel", "horizon lock stop failed", it) }
            // Disable the state before clearing the engine value so any final in-flight sensor
            // callback also observes the disabled flag and writes zero.
            _ui.update { it.copy(horizonLock = false, horizonStatus = "꺼짐", horizonRollDegrees = 0f) }
            _horizonRollFlow.value = 0f
            latestAiHorizonEstimate = null
            controller.setHorizonRoll(0f)
            controller.setHorizonLockEnabled(false)
            actionModeOwnsHorizonLock = false
        }
    }

    /**
     * Builds the preview geometry in the ViewModel itself when the engine has not published one yet.
     * The preview must never depend on the order in which engine events arrive: a null geometry means
     * no rotation and no aspect correction at all (the camera looked 90° sideways).
     */
    private fun ensureGeometry() {
        if (_ui.value.geometry != null) return
        val active = controller.activeCamera.value ?: return
        val (viewWidth, viewHeight) = previewViewSize
        if (viewWidth <= 0 || viewHeight <= 0) return
        val geometry = PreviewTransform.compute(
            bufferWidth = active.previewSize.width,
            bufferHeight = active.previewSize.height,
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            sensorOrientation = active.capabilities.sensorOrientation,
            displayRotationDegrees = _ui.value.displayRotationDegrees,
            facingFront = active.capabilities.facing == Facing.FRONT,
        )
        _ui.update { it.copy(geometry = geometry) }
    }

    /** Live roll for the preview transform; collected off the recomposition path. */
    val horizonRollFlow: StateFlow<Float> = _horizonRollFlow.asStateFlow()

    private fun fusedHorizonRoll(imuRollDegrees: Float, timestampNanos: Long): Float {
        val camera = controller.activeCamera.value
        val mirrored = camera?.capabilities?.facing == Facing.FRONT
        return HorizonFusion.fuse(
            imuRollDegrees = imuRollDegrees,
            visual = controller.visualHorizon.value,
            neural = latestAiHorizonEstimate,
            timestampNanos = timestampNanos,
            mirrored = mirrored,
        )
    }

    private fun currentHorizonRoll(): Float =
        if (_ui.value.horizonLock && horizonController.isSupported) {
            fusedHorizonRoll(horizonController.rollDegrees.value, System.nanoTime())
        } else 0f

    fun refreshThermalState() {
        _ui.update { it.copy(thermalLabel = governor.thermalLabel(), thermalLevel = governor.level().name) }
    }

    fun cancelVideoJob(id: String) {
        videoScheduler.cancel(id)
        refreshVideoJobs()
    }

    fun retryVideoJob(id: String) {
        videoScheduler.retry(id)
        refreshVideoJobs()
    }

    fun setDisplayRotation(degrees: Int) {
        _ui.update { it.copy(displayRotationDegrees = degrees) }
        ensureGeometry()
        // While the horizon lock is on the image is levelled against the device roll, so the UI must
        // stay in the orientation it was locked in — otherwise the window itself rotates and the
        // gimbal effect cancels out (this is how Samsung's 360° horizon lock behaves).
        if (_ui.value.horizonLock && degrees != lockedDisplayRotation) return
        lockedDisplayRotation = degrees
        controller.setDisplayRotationDegrees(degrees)
    }

    private var lockedDisplayRotation = 0

    // ------------------------------------------------------- framing ratio / flash

    /** 화질/비율 설정(1:1 · 4:3 · 16:9 · 22:9). Ratios the sensor cannot serve are never shown. */
    fun setAspectRatio(option: AspectRatioOption) {
        if (_ui.value.recordingStartedAt != null) return
        val applied = controller.setAspectRatio(option)
        settings.lastAspectRatio = option.name
        _ui.update {
            it.copy(
                aspectRatio = controller.aspectRatio,
                supportedRatios = controller.supportedRatios(video = _ui.value.mode == CaptureMode.VIDEO),
                photoResolution = controller.selectedPhotoResolution(),
                videoResolution = controller.selectedVideoResolution(),
                showRatioSheet = false,
                message = if (applied) "비율 ${option.label} (가로 기준 · 세로에서는 ${option.label.split(":").reversed().joinToString(":")})" else it.message,
            )
        }
    }

    fun setVideoResolution(size: SizeInfo) {
        if (_ui.value.recordingStartedAt != null) return
        if (!controller.setVideoResolution(size)) return
        _ui.update {
            it.copy(
                videoResolution = controller.selectedVideoResolution(),
                videoFps = controller.selectedVideoFps(),
                videoHdr10PlusSupported = controller.isVideoHdr10PlusSupported(),
                videoHdr10PlusEnabled = controller.isVideoHdr10PlusEnabled(),
                videoFlatLogSupported = controller.isVideoFlatLogSupported(),
                videoFlatLogEnabled = controller.isVideoFlatLogEnabled(),
                message = "동영상 해상도 ${size.width}×${size.height}",
            )
        }
    }

    fun videoResolutionOptions(): List<SizeInfo> = controller.videoResolutionOptions()

    fun videoFpsOptions(): List<Int> = controller.videoFpsOptions(_ui.value.videoResolution)

    fun setVideoFps(fps: Int) {
        if (_ui.value.recordingStartedAt != null) return
        if (fps >= 120 && _ui.value.actionMode) {
            _ui.update { it.copy(message = "120/240fps 고속 촬영에서는 센서 추적 액션 크롭이 제한돼. 액션 모드를 끄고 선택해.") }
            return
        }
        if (!controller.setVideoFps(fps)) return
        if (fps >= 120 && controller.isVideoHdr10PlusEnabled()) {
            controller.setVideoHdr10PlusEnabled(false)
        }
        _ui.update {
            it.copy(
                videoFps = controller.selectedVideoFps(),
                videoHdr10PlusEnabled = controller.isVideoHdr10PlusEnabled(),
                videoHdr10PlusSupported = controller.isVideoHdr10PlusSupported(),
                message = if (fps >= 120) "고속 촬영 ${fps}fps · HDR10+ 및 일부 안정화 기능 비활성화 · 화질/화각 저하 가능" else "동영상 ${fps}fps",
            )
        }
    }

    fun setVideoHdr10PlusEnabled(enabled: Boolean) {
        if (_ui.value.recordingStartedAt != null) return
        if (enabled && _ui.value.videoFps >= 120) {
            _ui.update { it.copy(message = "HDR10+는 120/240fps 고속 촬영과 동시에 사용할 수 없어.") }
            return
        }
        if (!controller.setVideoHdr10PlusEnabled(enabled)) {
            _ui.update { it.copy(message = "이 카메라/해상도/FPS 조합에서 HDR10+ HEVC Main10을 사용할 수 없어.") }
            return
        }
        if (enabled) controller.setVideoFlatLogEnabled(false)
        _ui.update {
            it.copy(
                videoHdr10PlusEnabled = controller.isVideoHdr10PlusEnabled(),
                videoFlatLogEnabled = controller.isVideoFlatLogEnabled(),
                message = if (enabled) "HDR10+ HEVC Main10 촬영 준비됨" else "HDR10+ 꺼짐 · SDR 촬영",
            )
        }
    }

    fun setVideoFlatLogEnabled(enabled: Boolean) {
        if (_ui.value.recordingStartedAt != null) return
        if (!controller.setVideoFlatLogEnabled(enabled)) {
            _ui.update { it.copy(message = "카메라가 사용자 정의 톤맵 커브를 지원하지 않아.") }
            return
        }
        if (enabled) controller.setVideoHdr10PlusEnabled(false)
        _ui.update {
            it.copy(
                videoFlatLogEnabled = controller.isVideoFlatLogEnabled(),
                videoHdr10PlusEnabled = controller.isVideoHdr10PlusEnabled(),
                message = if (enabled) "Flat 톤 켜짐 · Samsung Log 네이티브 녹화가 아닌 커스텀 톤맵" else "Flat 톤 꺼짐",
            )
        }
    }

    fun setStillFormat(format: StillFormat) {
        if (_ui.value.recordingStartedAt != null) return
        if (format == StillFormat.HEIF && _ui.value.capabilities?.heifSupported != true) {
            _ui.update { it.copy(message = "이 카메라가 HEIC 출력 스트림을 지원하지 않아.") }
            return
        }
        if (!controller.setStillFormat(format)) {
            _ui.update { it.copy(message = "선택한 사진 포맷을 이 카메라에서 사용할 수 없어.") }
            return
        }
        _ui.update {
            it.copy(
                stillFormat = controller.selectedStillFormat(),
                photoResolution = controller.selectedPhotoResolution(),
                captureRaw = if (format == StillFormat.HEIF) false else it.captureRaw,
                nightMode = if (format == StillFormat.HEIF) false else it.nightMode,
                hdrEnabled = if (format == StillFormat.HEIF) false else it.hdrEnabled,
                message = if (format == StillFormat.HEIF) {
                    "HEIF(HEIC) 촬영 · HEIC 원본 바이트 저장 · RAW/야간/HDR 병합은 비활성화"
                } else {
                    "JPEG 촬영으로 전환"
                },
            )
        }
    }

    fun setPhotoResolution(size: SizeInfo) {
        if (_ui.value.recordingStartedAt != null) return
        if (!controller.setPhotoResolution(size)) return
        val maximum = size in _ui.value.capabilities?.maximumResolutionJpegSizes.orEmpty()
        _ui.update {
            it.copy(
                photoResolution = controller.selectedPhotoResolution(),
                message = if (maximum) {
                    "최대 해상도 ${size.width}×${size.height} 선택 · 촬영 중 프리뷰가 잠시 멈춤 · JPEG 전용"
                } else {
                    "사진 해상도 ${size.width}×${size.height}"
                },
            )
        }
    }

    fun photoResolutionOptions(): List<SizeInfo> = controller.photoResolutionOptions()

    fun setRatioSheetVisible(visible: Boolean) = _ui.update { it.copy(showRatioSheet = visible) }

    fun toggleCoverFillPreview() {
        _ui.update { it.copy(coverFillPreview = !it.coverFillPreview) }
    }

    /** Opens the app's own MediaStore album, including items from previous launches. */
    fun openGallery() {
        _ui.update { it.copy(showGallery = true, selectedGalleryItem = null) }
        viewModelScope.launch {
            val items = withContext(Dispatchers.IO) { queryAppGallery() }
            _ui.update { it.copy(galleryItems = items) }
        }
    }

    fun closeGallery() = _ui.update { it.copy(showGallery = false, selectedGalleryItem = null) }

    fun selectGalleryItem(item: GalleryItem?) = _ui.update { it.copy(selectedGalleryItem = item) }

    private fun videoLutDirectory(): File =
        File(getApplication<Application>().filesDir, "video-luts").apply { mkdirs() }

    /** Reload installed LUT files and restore the selected file path across app restarts. */
    fun refreshVideoLuts() {
        viewModelScope.launch(Dispatchers.IO) {
            val installed = runCatching {
                videoLutDirectory().listFiles()
                    .orEmpty()
                    .filter { it.isFile && it.extension.equals("cube", ignoreCase = true) }
                    .sortedBy { it.name.lowercase() }
                    .map { file -> VideoLutOption(file.name, file.absolutePath) }
            }.getOrDefault(emptyList())
            val preferences = getApplication<Application>()
                .getSharedPreferences("video-lut-settings", android.content.Context.MODE_PRIVATE)
            val remembered = preferences.getString("selected_path", null)
            val selected = remembered?.takeIf { path -> installed.any { it.path == path } }
            withContext(Dispatchers.Main) {
                _ui.update {
                    it.copy(
                        installedVideoLuts = installed,
                        selectedVideoLutPath = selected,
                    )
                }
            }
        }
    }

    fun selectVideoLut(path: String?) {
        val state = _ui.value
        if (path != null && state.installedVideoLuts.none { it.path == path }) return
        getApplication<Application>()
            .getSharedPreferences("video-lut-settings", android.content.Context.MODE_PRIVATE)
            .edit()
            .putString("selected_path", path)
            .apply()
        _ui.update { it.copy(selectedVideoLutPath = path) }
    }

    /** Imports and validates a standard 3D .cube LUT into app-private persistent storage. */
    fun importVideoLut(uri: Uri) {
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val context = getApplication<Application>()
                    val displayName = context.contentResolver.query(
                        uri,
                        arrayOf(OpenableColumns.DISPLAY_NAME),
                        null,
                        null,
                        null,
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    } ?: "Imported.cube"
                    require(displayName.endsWith(".cube", ignoreCase = true)) {
                        "3D LUT .cube 파일만 가져올 수 있어."
                    }
                    val safeName = displayName
                        .replace(Regex("[^A-Za-z0-9._-]"), "_")
                        .take(80)
                        .ifBlank { "Imported.cube" }
                    val destination = File(
                        videoLutDirectory(),
                        "${System.currentTimeMillis()}_$safeName",
                    )
                    try {
                        val input = context.contentResolver.openInputStream(uri)
                            ?: error("선택한 LUT 파일을 열 수 없어.")
                        input.use { source ->
                            destination.outputStream().use { output ->
                                val buffer = ByteArray(64 * 1024)
                                var total = 0L
                                while (true) {
                                    val count = source.read(buffer)
                                    if (count < 0) break
                                    total += count
                                    require(total <= 16L * 1024L * 1024L) { "LUT 파일은 16MB 이하만 지원해." }
                                    output.write(buffer, 0, count)
                                }
                            }
                        }
                        val parsed = CubeLutParser.parse(destination)
                        VideoLutOption(
                            displayName = "$safeName · ${parsed.size}³",
                            path = destination.absolutePath,
                        )
                    } catch (error: Throwable) {
                        destination.delete()
                        throw error
                    }
                }
            }.onSuccess { option ->
                val installed = _ui.value.installedVideoLuts + option
                getApplication<Application>()
                    .getSharedPreferences("video-lut-settings", android.content.Context.MODE_PRIVATE)
                    .edit()
                    .putString("selected_path", option.path)
                    .apply()
                _ui.update {
                    it.copy(
                        installedVideoLuts = installed,
                        selectedVideoLutPath = option.path,
                        message = "3D LUT 가져오기 완료 · ${option.displayName}",
                    )
                }
            }.onFailure { error ->
                AiproLog.e("Gallery", "video LUT import failed", error)
                _ui.update { it.copy(message = "LUT 가져오기 실패: ${error.message}") }
            }
        }
    }

    private fun queryAppGallery(): List<GalleryItem> {
        val resolver = getApplication<Application>().contentResolver
        val result = mutableListOf<GalleryItem>()
        fun read(collection: Uri, type: GalleryMediaType) {
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.DATE_ADDED,
                MediaStore.MediaColumns.WIDTH,
                MediaStore.MediaColumns.HEIGHT,
                MediaStore.MediaColumns.RELATIVE_PATH,
            )
            resolver.query(
                collection,
                projection,
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf("%AIProCamera%"),
                "${MediaStore.MediaColumns.DATE_ADDED} DESC",
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val dateColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                val widthColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.WIDTH)
                val heightColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.HEIGHT)
                val pathColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
                val sidecarsByUri = if (type == GalleryMediaType.VIDEO) {
                    runCatching { sink.sidecarStore().list(limit = 1_000).associateBy { it.originalUri } }
                        .getOrDefault(emptyMap())
                } else emptyMap()
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idColumn)
                    val itemUri = ContentUris.withAppendedId(collection, id).toString()
                    val captureMetadata = sidecarsByUri[itemUri]
                    val dynamicRange = captureMetadata?.dynamicRangeProfile ?: "SDR"
                    val flatLogStyle = captureMetadata?.flatLogStyle == true
                    val hdrSource = type == GalleryMediaType.VIDEO &&
                        (dynamicRange in setOf("HDR10", "HDR10_PLUS", "HLG10") ||
                            runCatching { videoScheduler.isHdrSource(itemUri) }.getOrDefault(false))
                    result += GalleryItem(
                        uri = itemUri,
                        type = type,
                        displayName = cursor.getString(nameColumn) ?: "",
                        dateAddedSeconds = cursor.getLong(dateColumn),
                        width = cursor.getInt(widthColumn),
                        height = cursor.getInt(heightColumn),
                        relativePath = cursor.getString(pathColumn) ?: "",
                        codec = captureMetadata?.videoCodec.orEmpty(),
                        dynamicRangeProfile = dynamicRange,
                        flatLogStyle = flatLogStyle,
                        hdrSource = hdrSource,
                    )
                }
            }
        }
        runCatching { read(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), GalleryMediaType.PHOTO) }
        runCatching { read(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), GalleryMediaType.VIDEO) }
        return result.sortedByDescending { it.dateAddedSeconds }
    }

    fun isLocalObjectRemovalReady(): Boolean {
        val model = modelManager.modelFor(ModelTask.OBJECT_REMOVAL) ?: return false
        return model.inputShapes.size == 2 &&
            model.inputShapes[0].size >= 4 &&
            model.inputShapes[0][3] == 3 &&
            model.inputShapes[1].size >= 4 &&
            model.inputShapes[1][3] == 1 &&
            model.outputShape.getOrNull(3)?.let { it >= 3 } == true
    }

    /**
     * Builds a full-resolution mask from the user's brush strokes and invokes an installed local
     * two-input inpainting model. White mask = region to replace; black = preserve.
     */
    fun eraseGalleryItem(
        item: GalleryItem,
        strokes: List<EraseMaskStroke>,
        viewportWidth: Float,
        viewportHeight: Float,
        brushWidthPx: Float = 42f,
    ) {
        if (item.type != GalleryMediaType.PHOTO) return
        if (!isLocalObjectRemovalReady()) {
            _ui.update {
                it.copy(message = "AI 지우개 모델이 필요해. AI 처리에서 OBJECT_REMOVAL용 이미지+마스크 2입력 모델을 설치해.")
            }
            return
        }
        if (strokes.isEmpty() || viewportWidth <= 0f || viewportHeight <= 0f) {
            _ui.update { it.copy(message = "지울 부분을 브러시로 먼저 칠해줘.") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val source = captureSource.loadBitmap(item.uri, maxDimension = 4096)
            if (source == null) {
                withContext(Dispatchers.Main) { _ui.update { it.copy(message = "원본 사진을 읽을 수 없어.") } }
                return@launch
            }
            var mask: android.graphics.Bitmap? = null
            var output: android.graphics.Bitmap? = null
            try {
                mask = createEraseMask(
                    source = source,
                    strokes = strokes,
                    viewportWidth = viewportWidth,
                    viewportHeight = viewportHeight,
                    brushWidthPx = brushWidthPx,
                )
                output = withContext(Dispatchers.Default) {
                    enhancer.eraseObjects(
                        source = source,
                        mask = mask!!,
                        threads = governor.recommendedThreads(),
                        backend = _ui.value.aiBackend.selected,
                    )
                } ?: error("AI 지우개 추론 실패 · 모델 입력 형식과 가속기 지원을 확인해줘.")
                val target = sink.createImageTarget("image/jpeg", CameraController.ENHANCED_IMAGE_DIR, "jpg")
                try {
                    target.outputStream.use { stream ->
                        check(output!!.compress(android.graphics.Bitmap.CompressFormat.JPEG, 98, stream)) {
                            "AI 지우개 결과 JPEG 저장 실패"
                        }
                    }
                    target.close()
                } catch (error: Throwable) {
                    runCatching { target.close() }
                    runCatching { sink.delete(target.uri) }
                    throw error
                }
                val updatedGallery = queryAppGallery()
                withContext(Dispatchers.Main) {
                    _ui.update {
                        it.copy(
                            galleryItems = updatedGallery,
                            message = "로컬 AI 지우개 완료 · 원본 보존 · ${output!!.width}×${output!!.height}",
                        )
                    }
                }
            } catch (error: Throwable) {
                AiproLog.e("Gallery", "local object removal failed", error)
                withContext(Dispatchers.Main) {
                    _ui.update { it.copy(message = "AI 지우개 실패: ${error.message}") }
                }
            } finally {
                source.recycle()
                mask?.recycle()
                output?.recycle()
            }
        }
    }

    private fun createEraseMask(
        source: android.graphics.Bitmap,
        strokes: List<EraseMaskStroke>,
        viewportWidth: Float,
        viewportHeight: Float,
        brushWidthPx: Float,
    ): android.graphics.Bitmap {
        val mask = android.graphics.Bitmap.createBitmap(
            source.width, source.height, android.graphics.Bitmap.Config.ARGB_8888,
        )
        val canvas = android.graphics.Canvas(mask)
        canvas.drawColor(android.graphics.Color.BLACK)
        val scale = minOf(
            viewportWidth / source.width.toFloat(),
            viewportHeight / source.height.toFloat(),
        ).coerceAtLeast(0.0001f)
        val renderedWidth = source.width * scale
        val renderedHeight = source.height * scale
        val offsetX = (viewportWidth - renderedWidth) / 2f
        val offsetY = (viewportHeight - renderedHeight) / 2f
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            style = android.graphics.Paint.Style.STROKE
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
            strokeWidth = (brushWidthPx / scale).coerceIn(2f, minOf(source.width, source.height) * 0.2f)
        }
        fun map(point: EraseMaskPoint): android.graphics.PointF? {
            val x = (point.x - offsetX) / scale
            val y = (point.y - offsetY) / scale
            if (x < 0f || y < 0f || x >= source.width || y >= source.height) return null
            return android.graphics.PointF(x, y)
        }
        for (stroke in strokes) {
            val points = stroke.points.mapNotNull(::map)
            if (points.size == 1) {
                canvas.drawCircle(points[0].x, points[0].y, paint.strokeWidth / 2f, paint.apply {
                    style = android.graphics.Paint.Style.FILL
                })
                paint.style = android.graphics.Paint.Style.STROKE
            } else if (points.size > 1) {
                val path = android.graphics.Path().apply {
                    moveTo(points.first().x, points.first().y)
                    points.drop(1).forEach { lineTo(it.x, it.y) }
                }
                canvas.drawPath(path, paint)
            }
        }
        return mask
    }

    /** Manual SDR photo grade; saves a separate copy and leaves the original untouched. */
    fun saveManualPhotoColor(
        item: GalleryItem,
        brightness: Float,
        contrast: Float,
        saturation: Float,
        temperature: Float,
    ) {
        if (item.type != GalleryMediaType.PHOTO) return
        viewModelScope.launch(Dispatchers.IO) {
            val source = captureSource.loadBitmap(item.uri, maxDimension = 4096)
            if (source == null) {
                withContext(Dispatchers.Main) { _ui.update { it.copy(message = "사진을 읽을 수 없습니다") } }
                return@launch
            }
            var output: android.graphics.Bitmap? = null
            try {
                output = android.graphics.Bitmap.createBitmap(
                    source.width, source.height, android.graphics.Bitmap.Config.ARGB_8888,
                )
                val matrix = android.graphics.ColorMatrix().apply {
                    setSaturation(saturation.coerceIn(0f, 2f))
                    postConcat(
                        android.graphics.ColorMatrix(
                            floatArrayOf(
                                contrast, 0f, 0f, 0f, brightness * 255f,
                                0f, contrast, 0f, 0f, brightness * 255f,
                                0f, 0f, contrast, 0f, brightness * 255f,
                                0f, 0f, 0f, 1f, 0f,
                            ),
                        ),
                    )
                    val warm = temperature.coerceIn(-1f, 1f) * 0.12f
                    postConcat(
                        android.graphics.ColorMatrix(
                            floatArrayOf(
                                1f + warm, 0f, 0f, 0f, 0f,
                                0f, 1f, 0f, 0f, 0f,
                                0f, 0f, 1f - warm, 0f, 0f,
                                0f, 0f, 0f, 1f, 0f,
                            ),
                        ),
                    )
                }
                val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    colorFilter = android.graphics.ColorMatrixColorFilter(matrix)
                }
                android.graphics.Canvas(output!!).drawBitmap(source, 0f, 0f, paint)
                val target = sink.createImageTarget("image/jpeg", CameraController.ENHANCED_IMAGE_DIR, "jpg")
                target.outputStream.use { stream ->
                    check(output!!.compress(android.graphics.Bitmap.CompressFormat.JPEG, 97, stream)) {
                        "JPEG 인코딩 실패"
                    }
                }
                target.close()
                val updatedGallery = queryAppGallery()
                withContext(Dispatchers.Main) {
                    _ui.update { it.copy(message = "수동 색상 보정 저장 완료 · 원본 보존", galleryItems = updatedGallery) }
                }
            } catch (error: Throwable) {
                AiproLog.e("Gallery", "manual photo color correction failed", error)
                withContext(Dispatchers.Main) {
                    _ui.update { it.copy(message = "사진 보정 실패: ${error.message}") }
                }
            } finally {
                source.recycle()
                output?.recycle()
            }
        }
    }

    /** Existing on-device photo pipeline; the original gallery item is never modified. */
    fun isFrameInterpolationReady(): Boolean {
        val model = modelManager.modelFor(ModelTask.FRAME_INTERPOLATION) ?: return false
        val shapes = model.inputShapes
        val output = model.outputShape
        val isMidpointNhwc = shapes.size == 2 &&
            shapes[0].size >= 4 && shapes[1].size >= 4 &&
            shapes[0][3] == 3 && shapes[1][3] == 3 &&
            output.size >= 4 && output[3] >= 3
        val isRifeNchw = shapes.size == 3 &&
            shapes[0].size == 4 && shapes[1].size == 4 &&
            shapes[0][0] == 1 && shapes[1][0] == 1 &&
            shapes[0][1] == 3 && shapes[1][1] == 3 &&
            shapes[0][2] > 0 && shapes[0][3] > 0 &&
            shapes[1][2] == shapes[0][2] && shapes[1][3] == shapes[0][3] &&
            shapes[2].fold(1L) { acc, dim -> acc * dim } == 1L &&
            output.size == 4 && output[0] == 1 && output[1] == 3 &&
            output[2] > 0 && output[3] > 0 &&
            model.dataType.uppercase().contains("FLOAT")
        return isMidpointNhwc || isRifeNchw
    }

    fun isVideoDeblurReady(): Boolean {
        val model = modelManager.modelFor(ModelTask.DEBLUR) ?: return false
        return model.inputShape.size >= 4 &&
            model.outputShape.size >= 4 &&
            model.inputShape[1] > 0 && model.inputShape[2] > 0 &&
            model.inputShape[3] in 3..4 &&
            model.outputShape[1] > 0 && model.outputShape[2] > 0 &&
            model.outputShape[3] >= 3
    }

    fun isVideoUpscaleReady(): Boolean {
        val model = modelManager.modelFor(ModelTask.SUPER_RESOLUTION) ?: return false
        if (model.inputShape.size < 4 || model.outputShape.size < 4) return false
        val inputNchw = model.inputShape[1] in 1..4 && model.inputShape[3] > 4
        val outputNchw = model.outputShape[1] in 1..4 && model.outputShape[3] > 4
        val inHeight = if (inputNchw) model.inputShape[2] else model.inputShape[1]
        val inWidth = if (inputNchw) model.inputShape[3] else model.inputShape[2]
        val outHeight = if (outputNchw) model.outputShape[2] else model.outputShape[1]
        val outWidth = if (outputNchw) model.outputShape[3] else model.outputShape[2]
        val outChannels = if (outputNchw) model.outputShape[1] else model.outputShape[3]
        return outWidth >= inWidth * 2 && outHeight >= inHeight * 2 && outChannels >= 3
    }

    fun enhanceGalleryItem(
        item: GalleryItem,
        videoTone: VideoTone? = null,
        slowMotionSpeed: Float = 1.0f,
        aiUpscale2x: Boolean = false,
        aiDeblur: Boolean = false,
        aiAutoTone: Boolean = false,
        photoPurpose: ShootingPurpose? = null,
        isProGrade: Boolean = false,
    ) {
        when (item.type) {
            GalleryMediaType.PHOTO -> {
                val record = CaptureRecord(
                    id = UUID.randomUUID().toString(),
                    createdAtEpochMs = item.dateAddedSeconds * 1_000L,
                    mode = CaptureMode.PHOTO.name,
                    shootingPurpose = (photoPurpose ?: _ui.value.purpose).name,
                    nightMode = false,
                    lens = "UNKNOWN",
                    facing = "BACK",
                    cameraId = "",
                    originalUri = item.uri,
                    originalPath = item.relativePath,
                    mimeType = "image/jpeg",
                    width = item.width,
                    height = item.height,
                    iso = null,
                    exposureTimeNs = null,
                    focalLengthMm = null,
                    fNumber = null,
                    whiteBalanceMode = "AUTO",
                    exposureCompensationEv = null,
                    focusDistanceDiopters = null,
                    processingStatus = ProcessingStatus.ORIGINAL_ONLY.name,
                )
                enhanceQueue.enqueue(record)
                _ui.update { it.copy(message = "사진 보정 대기열에 추가됨 · 원본 보존") }
            }
            GalleryMediaType.VIDEO -> {
                if (item.flatLogStyle && !isProGrade) {
                    _ui.update { it.copy(message = "Flat/LOG 스타일 원본은 Pro 색상 보정만 허용돼. 원본은 그대로 보존돼.") }
                    return
                }
                if (item.flatLogStyle && (slowMotionSpeed < 0.999f || aiUpscale2x || aiDeblur || aiAutoTone)) {
                    _ui.update { it.copy(message = "Flat/LOG 스타일 영상은 Pro 색상 보정 이외의 SDR 변환 기능을 사용할 수 없어.") }
                    return
                }
                if (slowMotionSpeed < 0.999f && !isFrameInterpolationReady()) {
                    _ui.update { it.copy(message = "AI 프레임 보간 모델이 없어. AI 처리 메뉴에서 FRAME_INTERPOLATION 2입력 모델을 설치해.") }
                    return
                }
                if (aiUpscale2x && !isVideoUpscaleReady()) {
                    _ui.update { it.copy(message = "AI 동영상 업스케일 모델이 없어. AI 처리에서 2x SUPER_RESOLUTION 모델을 설치해.") }
                    return
                }
                if (aiUpscale2x && slowMotionSpeed < 0.999f) {
                    _ui.update { it.copy(message = "현재 AI 동영상 업스케일과 AI 슬로모션은 각각 별도 작업으로 실행해줘.") }
                    return
                }
                if (aiDeblur && !isVideoDeblurReady()) {
                    _ui.update { it.copy(message = "동영상 DEBLUR 모델이 없어. AI 처리에서 호환되는 단일 입력 DEBLUR 모델을 설치해.") }
                    return
                }
                if (aiDeblur && item.width.toLong() * item.height > 2_073_600L) {
                    _ui.update { it.copy(message = "AI 동영상 뭉개짐 보정은 FHD 이하 영상에서만 지원해.") }
                    return
                }
                if (videoScheduler.isHdrSource(item.uri)) {
                    _ui.update { it.copy(message = "HDR10/HLG 영상 감지 · 현재 SDR 후처리 경로는 건너뛰고 HDR 원본을 보존했어.") }
                    return
                }
                videoScheduler.enqueue(
                    sourceUri = item.uri,
                    purpose = _ui.value.purpose.name,
                    nightMode = false,
                    tone = videoTone ?: VideoPostProcessor.toneFor(_ui.value.purpose.name, false),
                    slowMotionSpeed = slowMotionSpeed,
                    aiUpscale2x = aiUpscale2x,
                    aiDeblur = aiDeblur,
                    aiAutoTone = aiAutoTone,
                )
                refreshVideoJobs()
                _ui.update { it.copy(message = "동영상 색상·선명도 후처리 대기열에 추가됨 · 원본 보존") }
            }
        }
    }

    /** Cycles OFF → AUTO → ON. Hidden entirely when the camera has no flash. */
    fun cycleFlash() {
        if (!_ui.value.flashAvailable) return
        val next = _ui.value.flashMode.next()
        controller.setFlashMode(next)
        _ui.update { it.copy(flashMode = next, message = "플래시 ${next.label}") }
    }

    /** Front/back toggle used by the Galaxy-style shutter row. */
    fun switchCamera() {
        if (_ui.value.recordingStartedAt != null) return
        val cameras = _ui.value.cameras
        if (cameras.isEmpty()) return
        val current = cameras.firstOrNull { it.cameraId == _ui.value.selectedCameraId }
        val target = if (current?.facing == Facing.FRONT) {
            cameras.filter { it.facing == Facing.BACK }
                .maxByOrNull { it.equivalentFocalLength35mm ?: 0.0 }
        } else {
            cameras.filter { it.facing == Facing.FRONT }.minByOrNull { it.equivalentFocalLength35mm ?: 0.0 }
        } ?: return
        selectCamera(target.cameraId)
    }

    /** 액션 모드: 플랫폼 EIS/OIS + 디지털 크롭으로 흔들림을 줄인다 (동영상 전용). */
    fun toggleActionMode() {
        // Changing Action Mode rebuilds the Camera2 request/session and must be done before REC.
        if (_ui.value.recordingStartedAt != null) return
        val enable = !_ui.value.actionMode
        if (enable && _ui.value.videoFps >= 120) {
            _ui.update { it.copy(message = "센서 추적 액션 모드는 60fps 이하에서 사용할 수 있어. 120/240fps는 일반 고속 촬영으로 전환해.") }
            return
        }
        controller.setActionMode(enable)
        if (enable && _ui.value.mode == CaptureMode.VIDEO && !_ui.value.horizonLock && horizonController.isSupported) {
            val started = runCatching { horizonController.start() }.getOrDefault(false)
            if (started) {
                actionModeOwnsHorizonLock = true
                lockedDisplayRotation = _ui.value.displayRotationDegrees
                controller.setHorizonLockEnabled(true)
                val initialRoll = fusedHorizonRoll(horizonController.rollDegrees.value, System.nanoTime())
                controller.setHorizonRoll(initialRoll)
                _horizonRollFlow.value = initialRoll
                _ui.update { it.copy(horizonLock = true, horizonSupported = true, horizonStatus = horizonController.statusLabel()) }
            }
        } else if (!enable && actionModeOwnsHorizonLock) {
            actionModeOwnsHorizonLock = false
            runCatching { horizonController.stop() }
            controller.setHorizonLockEnabled(false)
            controller.setHorizonRoll(0f)
            _horizonRollFlow.value = 0f
            latestAiHorizonEstimate = null
            _ui.update { it.copy(horizonLock = false, horizonRollDegrees = 0f, horizonStatus = "꺼짐") }
        }
        _ui.update {
            it.copy(
                actionMode = enable,
                message = if (enable) {
                    if (it.horizonLock) "액션 모드 켜짐 · EIS 우선 + 3축 센서 추적 크롭 + 수평 보정"
                    else "액션 모드 켜짐 · EIS 우선 + 3축 센서 추적 크롭"
                } else {
                    "액션 모드 꺼짐"
                },
            )
        }
    }

    /**
     * 줌 알약: 초광각은 0.6배, 광각(메인)은 1배로 표기한다. 그 외 렌즈는 35 mm 환산 배율로 계산하며,
     * 렌즈 정보가 없으면 표시하지 않는다(없는 배율을 만들어내지 않음).
     */
    fun zoomPills(): List<Pair<String, String>> {
        val back = _ui.value.cameras.filter { it.facing == Facing.BACK }
        val wide = back.firstOrNull { it.lensType == LensType.WIDE }
        val wideEquivalent = wide?.equivalentFocalLength35mm
        return back.mapNotNull { camera ->
            val label = when (camera.lensType) {
                LensType.ULTRA_WIDE -> "0.6×"
                LensType.WIDE -> "1×"
                else -> {
                    val equivalent = camera.equivalentFocalLength35mm
                    if (equivalent != null && wideEquivalent != null && wideEquivalent > 0.0) {
                        val factor = equivalent / wideEquivalent
                        if (factor > 1.05) "${"%.1f".format(factor)}×" else null
                    } else {
                        null
                    }
                }
            } ?: return@mapNotNull null
            camera.cameraId to label
        }.sortedBy { if (it.second.startsWith("0.")) 0 else 1 }
    }

    fun selectCamera(cameraId: String) {
        if (_ui.value.recordingStartedAt != null) return
        _ui.update { it.copy(selectedCameraId = cameraId) }
        viewModelScope.launch { runCatching { controller.selectCamera(cameraId) } }
    }

    fun setMode(mode: CaptureMode) {
        if (_ui.value.recordingStartedAt != null) return
        controller.setMode(mode)
        _ui.update { it.copy(mode = mode) }
    }

    fun setPurpose(purpose: ShootingPurpose) {
        settings.lastPurpose = purpose.name
        _ui.update { it.copy(purpose = purpose) }
        refreshLiveTone()
    }

    fun setUiStyle(style: CameraUiStyle) {
        settings.uiStyle = style
        _ui.update { it.copy(uiStyle = style, showProPanel = style == CameraUiStyle.PRO || it.showProPanel) }
    }

    /**
     * 프리뷰 회전 보정: "0"(기본, 센서 방향 그대로) / "90" / "180" / "270" 은 센서 회전에 더해지는
     * 오프셋입니다. "AUTO" 는 엔진이 계산한 센서·디스플레이 조합을 그대로 사용합니다(오프셋 0과 동일).
     */
    fun setPreviewRotationMode(mode: String) {
        settings.previewRotationMode = mode
        _ui.update { it.copy(previewRotationMode = mode) }
    }

    fun setShowGrid(show: Boolean) {
        settings.showGrid = show
        _ui.update { it.copy(showGrid = show) }
    }

    fun toggleNightMode() {
        if (_ui.value.stillFormat == StillFormat.HEIF) {
            _ui.update { it.copy(message = "HEIF 단일 프레임 촬영은 현재 야간 멀티프레임 병합을 지원하지 않아. JPEG로 바꿔줘.") }
            return
        }
        _ui.update { it.copy(nightMode = !it.nightMode) }
        refreshLiveTone()
    }

    fun toggleHdr() {
        if (_ui.value.stillFormat == StillFormat.HEIF) {
            _ui.update { it.copy(message = "HEIF 단일 프레임 촬영은 현재 HDR 다중 프레임 병합을 지원하지 않아. JPEG로 바꿔줘.") }
            return
        }
        _ui.update { it.copy(hdrEnabled = !it.hdrEnabled) }
    }

    fun toggleProPanel() = _ui.update { it.copy(showProPanel = !it.showProPanel) }

    fun toggleRaw() {
        if (_ui.value.stillFormat == StillFormat.HEIF) {
            _ui.update { it.copy(message = "HEIF와 RAW 동시 저장은 아직 지원하지 않아. JPEG로 바꿔줘.") }
            return
        }
        _ui.update { it.copy(captureRaw = !it.captureRaw && (it.capabilities?.manual?.raw == true)) }
    }

    fun updateManual(transform: (ManualSettings) -> ManualSettings) {
        val updated = transform(_ui.value.manual)
        controller.updateManual(updated)
        _ui.update { it.copy(manual = updated) }
    }

    // ------------------------------------------------------------------ capture

    fun capture() {
        val state = _ui.value
        if (state.engineState is EngineState.Capturing) return
        val maximumResolution = state.stillFormat == StillFormat.JPEG && state.photoResolution?.let {
            it in state.capabilities?.maximumResolutionJpegSizes.orEmpty()
        } == true
        if (maximumResolution) {
            if (state.captureRaw) {
                _ui.update { it.copy(message = "최대 해상도 JPEG 모드에서는 RAW 동시 촬영이 아직 지원되지 않아. RAW를 끄고 촬영해.") }
                return
            }
            if (state.nightMode || state.hdrEnabled) {
                _ui.update { it.copy(message = "최대 해상도 모드는 단일 JPEG 촬영이야. 야간/HDR 병합을 끄고 촬영해.") }
                return
            }
        }
        if (state.nightMode || state.hdrEnabled) {
            captureMultiFrame(state)
        } else {
            captureSingle(state)
        }
    }

    private fun captureSingle(state: CameraUiState) {
        viewModelScope.launch {
            val request = StillCaptureRequest(
                purpose = state.purpose,
                nightMode = state.nightMode,
                format = state.stillFormat,
                includeRaw = state.captureRaw,
            )
            controller.captureStill(sink, request)
                .onSuccess { outcome -> onCaptureSaved(outcome, state) }
                .onFailure { error ->
                    AiproLog.e("ViewModel", "capture failed", error)
                    _ui.update { it.copy(message = "촬영 실패: ${error.message}") }
                }
        }
    }

    private fun captureMultiFrame(state: CameraUiState) {
        viewModelScope.launch {
            val mergeMode = if (state.hdrEnabled) MultiFrameMode.HDR_FUSION else MultiFrameMode.NIGHT_STACK
            // Thermal/battery policy (spec section 13): fewer frames instead of a hot, dropped burst.
            refreshThermalState()
            val level = governor.level()
            val baseFrames = if (state.hdrEnabled) 3 else 6
            val frameCount = when (level) {
                PerformanceGovernor.Level.FULL -> baseFrames
                PerformanceGovernor.Level.REDUCED -> (baseFrames - 2).coerceAtLeast(2)
                PerformanceGovernor.Level.PAUSED -> (baseFrames - 3).coerceAtLeast(2)
            }
            if (level != PerformanceGovernor.Level.FULL) {
                _ui.update { it.copy(message = "발열/배터리 보호: ${frameCount}프레임으로 축소 촬영") }
            }
            _ui.update { it.copy(message = "다중 프레임 촬영 중… (${frameCount}프레임)") }
            controller.captureMultiFrame(frames = frameCount, mergeMode = mergeMode)
                .onSuccess { capture -> saveMultiFrame(capture, state) }
                .onFailure { error ->
                    AiproLog.e("ViewModel", "multi-frame capture failed", error)
                    _ui.update { it.copy(message = "다중 프레임 촬영 실패: ${error.message}") }
                }
        }
    }

    private fun saveMultiFrame(capture: MultiFrameCapture, state: CameraUiState) {
        viewModelScope.launch {
            val written = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                writeJpegWithOrientation(capture)
            }
            if (written == null) {
                _ui.update { it.copy(message = "저장 실패") }
                return@launch
            }
            val record = CaptureRecord(
                id = UUID.randomUUID().toString(),
                createdAtEpochMs = System.currentTimeMillis(),
                mode = CaptureMode.PHOTO.name,
                shootingPurpose = state.purpose.name,
                nightMode = state.nightMode || !state.hdrEnabled,
                lens = state.capabilities?.lensType?.name ?: "UNKNOWN",
                facing = state.capabilities?.facing?.name ?: "BACK",
                cameraId = state.selectedCameraId ?: "",
                originalUri = written,
                originalPath = CameraController.ORIGINAL_IMAGE_DIR,
                mimeType = "image/jpeg",
                width = capture.width,
                height = capture.height,
                iso = _ui.value.frame.iso,
                exposureTimeNs = _ui.value.frame.exposureTimeNs,
                focalLengthMm = state.capabilities?.focalLengthsMm?.firstOrNull(),
                fNumber = state.capabilities?.apertureFNumbers?.firstOrNull(),
                whiteBalanceMode = state.manual.whiteBalanceKelvin?.let { "MANUAL_${it}K" } ?: "AUTO",
                exposureCompensationEv = state.manual.exposureCompensationEv,
                focusDistanceDiopters = state.manual.focusDiopters(
                    state.capabilities?.minimumFocusDistanceDiopters ?: 0f,
                ),
                isManualIso = state.manual.isManualIso,
                isManualShutter = state.manual.isManualShutter,
                isManualFocus = state.manual.isManualFocus,
                isManualWhiteBalance = state.manual.isManualWhiteBalance,
                processingStatus = ProcessingStatus.ORIGINAL_ONLY.name,
                multiFrameMode = capture.mode.name,
                framesUsed = capture.framesUsed,
                motionRatio = capture.motionRatio,
                noiseRatio = capture.noiseRatio,
                alignmentShiftPx = capture.meanShiftPx,
                horizonRollDegrees = currentHorizonRoll(),
                aspectRatio = state.aspectRatio.label,
            )
            sink.writeSidecar(record)
            if (_ui.value.aiAutoEnhance) enhanceQueue.enqueue(record)
            _ui.update {
                it.copy(
                    lastPhotoUri = written,
                    multiFrameSummary = capture.summary,
                    message = "저장 완료 · ${capture.width}×${capture.height} · ${capture.summary}",
                )
            }
        }
    }

    /** Writes the merged JPEG to MediaStore with the rotation tag applied through a temp file. */
    private fun writeJpegWithOrientation(capture: MultiFrameCapture): String? = runCatching {
        val temp = java.io.File(
            getApplication<Application>().cacheDir,
            "merged_${System.currentTimeMillis()}.jpg",
        )
        temp.outputStream().use { it.write(capture.jpegBytes) }
        runCatching {
            androidx.exifinterface.media.ExifInterface(temp.absolutePath).apply {
                setAttribute(
                    androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION,
                    orientationTagFor(capture.orientationDegrees).toString(),
                )
                saveAttributes()
            }
        }
        val target = sink.createImageTarget("image/jpeg", CameraController.ORIGINAL_IMAGE_DIR, "jpg")
        temp.inputStream().use { input -> target.outputStream.use { output -> input.copyTo(output) } }
        target.close()
        temp.delete()
        target.uri
    }.onFailure { AiproLog.e("ViewModel", "merged save failed", it) }.getOrNull()

    private fun orientationTagFor(degrees: Int): Int = when (((degrees % 360) + 360) % 360) {
        90 -> androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90
        180 -> androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180
        270 -> androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270
        else -> androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL
    }

    private fun onCaptureSaved(outcome: CaptureOutcome, state: CameraUiState) {
        val record = CaptureRecord(
            id = UUID.randomUUID().toString(),
            createdAtEpochMs = System.currentTimeMillis(),
            mode = CaptureMode.PHOTO.name,
            shootingPurpose = state.purpose.name,
            nightMode = state.nightMode,
            lens = outcome.lens.name,
            facing = outcome.facing.name,
            cameraId = state.selectedCameraId ?: "",
            originalUri = outcome.primaryUri,
            originalPath = outcome.primaryPath,
            rawUri = outcome.rawUri,
            mimeType = if (outcome.format == StillFormat.HEIF.name) "image/heic" else "image/jpeg",
            width = outcome.width,
            height = outcome.height,
            iso = outcome.iso,
            exposureTimeNs = outcome.exposureTimeNs,
            focalLengthMm = state.capabilities?.focalLengthsMm?.firstOrNull(),
            fNumber = state.capabilities?.apertureFNumbers?.firstOrNull(),
            whiteBalanceMode = state.manual.whiteBalanceKelvin?.let { "MANUAL_${it}K" } ?: "AUTO",
            exposureCompensationEv = state.manual.exposureCompensationEv,
            focusDistanceDiopters = state.manual.focusDiopters(state.capabilities?.minimumFocusDistanceDiopters ?: 0f),
            isManualIso = state.manual.isManualIso,
            isManualShutter = state.manual.isManualShutter,
            isManualFocus = state.manual.isManualFocus,
            isManualWhiteBalance = state.manual.isManualWhiteBalance,
            processingStatus = ProcessingStatus.ORIGINAL_ONLY.name,
        )
        sink.writeSidecar(record)
        val maximumResolution = outcome.format == "JPEG_MAXIMUM_RESOLUTION"
        if (_ui.value.aiAutoEnhance) {
            // Maximum-resolution JPEGs are processed by the region/tile path; the original is never
            // downscaled to the normal 4096 px decode limit. 2x SR is intentionally skipped there.
            enhanceQueue.enqueue(record)
        }
        _ui.update {
            it.copy(
                lastPhotoUri = outcome.primaryUri,
                message = "저장 완료 · ${outcome.width}×${outcome.height} · ${outcome.processingMillis}ms" +
                    (if (outcome.rawUri != null) " · RAW 함께 저장" else "") +
                    (if (maximumResolution) " · 최대 해상도 JPEG(프리뷰 복구 완료)" +
                        if (state.horizonLock) " · 최대 해상도에서는 수평 픽셀 보정 생략" else "" else "") +
                    (if (maximumResolution && state.aiAutoEnhance) " · 전체 해상도 타일 AI 보정 대기(2x 초해상도 제외)" else ""),
            )
        }
    }

    fun toggleRecording() {
        val state = _ui.value
        if (state.recordingStartedAt != null) {
            val sensorStart = recordingSensorStartNanos
            recordingSensorStartNanos = 0L
            val recordedRoll = synchronized(recordingHorizonSamples) {
                if (sensorStart > 0L) {
                    val endUs = ((System.nanoTime() - sensorStart).coerceAtLeast(0L)) / 1_000L
                    val finalRoll = if (_ui.value.horizonLock && horizonController.isSupported) {
                        horizonController.rollDegrees.value
                    } else 0f
                    recordingHorizonSamples += HorizonSample(endUs, finalRoll)
                }
                recordingHorizonSamples.toList().also {
                    recordingHorizonSamples.clear()
                    lastHorizonSampleUs = 0L
                }
            }
            viewModelScope.launch {
                controller.stopRecording(sink)
                    .onSuccess { outcome ->
                        val state = _ui.value
                        // The current GL post processor is SDR-only. Preserve HDR/Flat masters rather
                        // than silently converting them through an SDR shader and losing metadata.
                        sink.writeSidecar(
                            CaptureRecord(
                                id = UUID.randomUUID().toString(),
                                createdAtEpochMs = System.currentTimeMillis(),
                                mode = CaptureMode.VIDEO.name,
                                shootingPurpose = state.purpose.name,
                                nightMode = state.nightMode,
                                lens = state.capabilities?.lensType?.name ?: "UNKNOWN",
                                facing = state.capabilities?.facing?.name ?: "BACK",
                                cameraId = state.selectedCameraId.orEmpty(),
                                originalUri = outcome.uri,
                                originalPath = outcome.path,
                                mimeType = "video/mp4",
                                width = outcome.width,
                                height = outcome.height,
                                iso = null,
                                exposureTimeNs = null,
                                focalLengthMm = null,
                                fNumber = null,
                                whiteBalanceMode = null,
                                exposureCompensationEv = null,
                                focusDistanceDiopters = null,
                                processingStatus = ProcessingStatus.ORIGINAL_ONLY.name,
                                videoCodec = outcome.codec,
                                dynamicRangeProfile = outcome.dynamicRangeProfile,
                                flatLogStyle = outcome.flatLogStyle,
                            ),
                        )
                        val preserveMaster = outcome.dynamicRangeProfile != "SDR" ||
                            outcome.flatLogStyle || outcome.codec.contains("HDR", ignoreCase = true)
                        val job = if (preserveMaster) null else videoScheduler.enqueue(
                            sourceUri = outcome.uri,
                            purpose = state.purpose.name,
                            nightMode = state.nightMode,
                            tone = VideoPostProcessor.toneFor(state.purpose.name, state.nightMode),
                            horizonRollDegrees = currentHorizonRoll(),
                            horizonSamples = recordedRoll,
                        )
                        refreshVideoJobs()
                        _ui.update {
                            it.copy(
                                lastVideo = outcome,
                                message = if (job == null) {
                                    "동영상 원본 보존 · ${outcome.width}×${outcome.height} ${outcome.codec} · " +
                                        "${outcome.durationMs / 1000}s · HDR/LOG 마스터의 SDR 후처리는 건너뜀"
                                } else {
                                    "동영상 저장 · ${outcome.width}×${outcome.height} ${outcome.codec} · " +
                                        "${outcome.durationMs / 1000}s · 후처리 대기(${job.id.take(6)})"
                                },
                            )
                        }
                    }
                    .onFailure { error -> _ui.update { it.copy(message = "녹화 종료 실패: ${error.message}") } }
            }
        } else {
            synchronized(recordingHorizonSamples) {
                recordingHorizonSamples.clear()
                lastHorizonSampleUs = 0L
            }
            viewModelScope.launch {
                val withAudio = getApplication<Application>().let {
                    androidx.core.content.ContextCompat.checkSelfPermission(it, Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED
                }
                controller.startRecording(sink, withAudio = withAudio)
                    .onSuccess {
                        synchronized(recordingHorizonSamples) {
                            recordingHorizonSamples.clear()
                            recordingHorizonSamples += HorizonSample(0L, currentHorizonRoll())
                            lastHorizonSampleUs = 0L
                            recordingSensorStartNanos = System.nanoTime()
                        }
                    }
                    .onFailure { error -> _ui.update { it.copy(message = "녹화 시작 실패: ${error.message}") } }
            }
        }
    }

    // ------------------------------------------------------------------ reports

    fun exportCapabilityReport() {
        val json = runCatching { CapabilityProbe.reportJson(controller.allCapabilities()) }.getOrNull() ?: return
        val path = sink.sidecarStore().writeTextArtifact("capabilities_${Build.MODEL}.json", json)
        _ui.update {
            it.copy(
                capabilityJson = json,
                message = path?.let { p -> "카메라 지원 정보 저장: $p" } ?: "저장 실패",
            )
        }
    }

    // ------------------------------------------------------------------- AI API

    fun toggleAutoEnhance() = _ui.update { it.copy(aiAutoEnhance = !it.aiAutoEnhance) }

    fun setMaxUpscale(factor: Int) {
        _ui.update { it.copy(aiMaxUpscale = factor.coerceIn(1, 2)) }
        enhanceQueue.setMaxUpscale(factor.coerceIn(1, 2))
    }

    fun setAiSheetVisible(visible: Boolean) = _ui.update { it.copy(showAiSheet = visible) }

    fun pauseAi() = enhanceQueue.pause()

    fun resumeAi() = enhanceQueue.resume()

    fun cancelAiJob(id: String) = enhanceQueue.cancel(id)

    fun retryAiJob(id: String) = enhanceQueue.retry(id)

    fun installModel(uri: Uri, task: ModelTask, displayName: String) {
        viewModelScope.launch {
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                modelManager.install(uri, task, displayName)
            }
            result.onSuccess { manifest ->
                controller.horizonAiEnabled = modelManager.modelFor(ModelTask.HORIZON_ESTIMATION) != null
                val models = modelManager.installed()
                _ui.update {
                    it.copy(
                        installedModels = models,
                        message = "모델 설치됨: ${manifest.displayName} (검증 ${if (manifest.verified) "성공" else "실패"})",
                    )
                }
            }.onFailure { error ->
                _ui.update { it.copy(message = "모델 설치 실패: ${error.message}") }
            }
        }
    }

    fun removeModel(id: String) {
        viewModelScope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { modelManager.remove(id) }
            controller.horizonAiEnabled = modelManager.modelFor(ModelTask.HORIZON_ESTIMATION) != null
            _ui.update { it.copy(installedModels = modelManager.installed()) }
        }
    }

    fun refreshAiReport() {
        viewModelScope.launch {
            val report = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                BackendProbe.probe(getApplication())
            }
            enhanceQueue.setBackend(report.selected)
            _ui.update { it.copy(aiBackend = report, installedModels = modelManager.installed()) }
        }
    }

    fun consumeMessage() = _ui.update { it.copy(message = null) }

    override fun onCleared() {
        controller.horizonAiEnabled = false
        controller.onHorizonLumaFrame = null
        horizonModelAnalyzer.close()
        // Release the sensor HandlerThread as well as camera/AI resources; otherwise recreating the
        // Activity leaves an orphaned horizon-sensor thread behind.
        runCatching { horizonController.close() }
            .onFailure { AiproLog.e("ViewModel", "horizon sensor shutdown failed", it) }
        super.onCleared()
        enhanceQueue.shutdown()
        viewModelScope.launch { controller.shutdown() }
    }
}
