package com.aipro.camera.video

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.view.Surface
import com.aipro.camera.stabilizer.HorizonFilter
import com.aipro.common.AiproLog
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Encodes one segment of a source video through the GL tone chain:
 *
 * `MediaExtractor -> MediaCodec decoder -> SurfaceTexture -> tone shader -> encoder input surface
 * -> MediaMuxer`
 *
 * A fresh decoder/encoder/muxer per segment is intentional: an MP4 cannot be appended to, so a
 * resumable job must produce independent segment files that a cheap remux joins at the end.
 * Audio is copied from a second extractor without decoding, so the original sound is preserved.
 */
internal class VideoSegmentEncoder(
    private val context: Context,
    private val sourceUri: Uri,
    private val tone: VideoTone,
    private val rotationDegrees: Int,
    private val sourceWidth: Int,
    private val sourceHeight: Int,
    private val horizonRollDegrees: Float = 0f,
    private val horizonSamples: List<HorizonSample> = emptyList(),
    private val frameRate: Int = 30,
    private val slowMotionSpeed: Float = 1.0f,
    private val frameInterpolator: ((previous: android.graphics.Bitmap, next: android.graphics.Bitmap, fractions: List<Float>) -> List<android.graphics.Bitmap>?)? = null,
    private val frameUpscaler: ((source: android.graphics.Bitmap) -> android.graphics.Bitmap?)? = null,
    private val frameDeblurrer: ((source: android.graphics.Bitmap) -> android.graphics.Bitmap?)? = null,
    private val upscaleFactor: Int = 1,
) {

    data class SegmentResult(
        val frames: Int,
        val startUs: Long,
        val endUs: Long,
        val usedGl: Boolean,
        val audioCopied: Boolean,
    )

    fun encode(startUs: Long, endUs: Long, output: File): SegmentResult {
        output.parentFile?.mkdirs()
        if (output.exists()) output.delete()

        val videoExtractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var outputSurface: DecoderOutputSurface? = null
        var egl: EglCore? = null
        var eglSurface: android.opengl.EGLSurface? = null
        var program: ToneShaderProgram? = null
        var audioExtractor: MediaExtractor? = null
        var audioTrackIndex = -1
        var audioMuxerTrack = -1

        return try {
            videoExtractor.setDataSource(context, sourceUri, null)
            val videoTrack = findTrack(videoExtractor, "video/")
                ?: throw IllegalStateException("소스에 비디오 트랙이 없습니다")
            videoExtractor.selectTrack(videoTrack)
            videoExtractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val videoFormat = videoExtractor.getTrackFormat(videoTrack)
            val mime = videoFormat.getString(MediaFormat.KEY_MIME) ?: MediaFormat.MIMETYPE_VIDEO_AVC
            val width = videoFormat.getInteger(MediaFormat.KEY_WIDTH)
            val height = videoFormat.getInteger(MediaFormat.KEY_HEIGHT)

            decoder = MediaCodec.createDecoderByType(mime)
            val eglCore = EglCore()
            egl = eglCore
            if (!eglCore.init()) throw IllegalStateException("EGL 컨텍스트 생성 실패")

            val textureId = createExternalTexture()
            val outputSurfaceHolder = DecoderOutputSurface(textureId)
            outputSurface = outputSurfaceHolder
            decoder.configure(videoFormat, outputSurfaceHolder.surface, null, 0)
            decoder.start()

            val encoderMime = MediaFormat.MIMETYPE_VIDEO_AVC
            encoder = MediaCodec.createEncoderByType(encoderMime)
            val outputWidth = width * upscaleFactor
            val outputHeight = height * upscaleFactor
            encoder.configure(
                encoderFormat(encoderMime, outputWidth, outputHeight),
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
            val encoderSurface = encoder.createInputSurface()
            encoder.start()

            eglSurface = eglCore.createWindowSurface(encoderSurface)
            if (eglSurface == android.opengl.EGL14.EGL_NO_SURFACE) throw IllegalStateException("EGL 서피스 생성 실패")
            if (!eglCore.makeCurrent(eglSurface)) throw IllegalStateException("EGL makeCurrent 실패")

            val shader = ToneShaderProgram()
            program = shader
            if (!shader.compile()) throw IllegalStateException("톤 셰이더 컴파일 실패")
            if (!shader.loadCubeLut(tone.lutFilePath)) {
                throw IllegalStateException("3D LUT를 GPU 텍스처로 불러오지 못했습니다")
            }

            require(slowMotionSpeed >= 0.999f || frameInterpolator != null) {
                "AI 프레임 보간 모델이 없어 슬로모션을 처리할 수 없습니다"
            }
            require(upscaleFactor == 1 || (upscaleFactor == 2 && frameUpscaler != null)) {
                "AI 2x 업스케일 모델이 준비되지 않았습니다"
            }
            if (slowMotionSpeed < 0.999f && width.toLong() * height > MAX_AI_SLOW_MOTION_PIXELS) {
                throw IllegalStateException("AI 슬로모션은 현재 FHD 이하 영상만 지원합니다")
            }
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(((rotationDegrees % 360) + 360) % 360)

            // MediaMuxer requires all tracks to be added before start(). Register audio before
            // transcode starts the muxer; slow-motion output is intentionally silent to avoid
            // stretching the original audio into a pitch-shifted track.
            if (slowMotionSpeed >= 0.999f) {
                audioExtractor = MediaExtractor().also { extractor ->
                    extractor.setDataSource(context, sourceUri, null)
                    audioTrackIndex = findTrack(extractor, "audio/") ?: -1
                    if (audioTrackIndex >= 0) {
                        audioMuxerTrack = muxer.addTrack(extractor.getTrackFormat(audioTrackIndex))
                        extractor.selectTrack(audioTrackIndex)
                        extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    }
                }
            }

            val stats = transcode(
                videoExtractor = videoExtractor,
                decoder = decoder,
                encoder = encoder,
                muxer = muxer,
                egl = eglCore,
                eglSurface = eglSurface,
                shader = shader,
                outputSurface = outputSurfaceHolder,
                width = width,
                height = height,
                startUs = startUs,
                endUs = endUs,
            )

            val audioCopied = if (audioExtractor != null && audioTrackIndex >= 0 && audioMuxerTrack >= 0) {
                copyAudio(audioExtractor!!, audioTrackIndex, audioMuxerTrack, startUs, endUs, muxer)
            } else false
            muxer.stop()
            stats.copy(audioCopied = audioCopied)
        } finally {
            runCatching { muxer?.release() }
            runCatching { egl?.releaseSurface(eglSurface) }
            runCatching { egl?.release() }
            runCatching { program?.release() }
            runCatching { outputSurface?.release() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { audioExtractor?.release() }
            runCatching { videoExtractor.release() }
        }
    }

    private fun transcode(
        videoExtractor: MediaExtractor,
        decoder: MediaCodec,
        encoder: MediaCodec,
        muxer: MediaMuxer,
        egl: EglCore,
        eglSurface: android.opengl.EGLSurface,
        shader: ToneShaderProgram,
        outputSurface: DecoderOutputSurface,
        width: Int,
        height: Int,
        startUs: Long,
        endUs: Long,
    ): SegmentResult {
        val bufferInfo = MediaCodec.BufferInfo()
        val texMatrix = FloatArray(16)
        Matrix.setIdentityM(texMatrix, 0)
        var videoTrack = -1
        var frames = 0
        var inputDone = false
        var decoderDone = false
        var encoderDone = false
        var previousSourceFrame: android.graphics.Bitmap? = null
        var previousSourceTimeUs = startUs
        val filter = HorizonFilter()
        val frameAspect = width.toFloat() / height.coerceAtLeast(1)
        val outputWidth = width * upscaleFactor
        val outputHeight = height * upscaleFactor
        val sourceTexelX = 1f / width.toFloat()
        val sourceTexelY = 1f / height.toFloat()
        val outputTexelX = 1f / outputWidth.toFloat()
        val outputTexelY = 1f / outputHeight.toFloat()

        fun drainEncoderOutput() {
            while (true) {
                val outputIndex = encoder.dequeueOutputBuffer(bufferInfo, 0)
                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        videoTrack = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                    }
                    outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                    outputIndex >= 0 -> {
                        val encoded: ByteBuffer = encoder.getOutputBuffer(outputIndex) ?: ByteBuffer.allocate(0)
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            bufferInfo.size = 0
                        }
                        if (bufferInfo.size > 0 && videoTrack >= 0) {
                            encoded.position(bufferInfo.offset)
                            encoded.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(videoTrack, encoded, bufferInfo)
                        }
                        encoder.releaseOutputBuffer(outputIndex, false)
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            encoderDone = true
                            return
                        }
                    }
                    else -> return
                }
            }
        }

        try {
            while (!encoderDone) {
                if (!inputDone) {
                val inIndex = decoder.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    val buffer: ByteBuffer = decoder.getInputBuffer(inIndex) ?: ByteBuffer.allocate(0)
                    val sampleSize = videoExtractor.readSampleData(buffer, 0)
                    if (sampleSize < 0) {
                        decoder.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        decoder.queueInputBuffer(inIndex, 0, sampleSize, videoExtractor.sampleTime, 0)
                        videoExtractor.advance()
                    }
                }
            }

            if (!decoderDone) {
                val outIndex = decoder.dequeueOutputBuffer(bufferInfo, 10_000)
                if (outIndex >= 0) {
                    val eos = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    val ptsUs = bufferInfo.presentationTimeUs
                    val render = ptsUs >= startUs && ptsUs < endUs && bufferInfo.size > 0
                    decoder.releaseOutputBuffer(outIndex, render)
                    if (render) {
                        if (!outputSurface.awaitFrame()) {
                            AiproLog.e(TAG, "frame $ptsUs 대기 시간 초과, 세그먼트 중단")
                            break
                        }
                        outputSurface.updateTexImage()
                        outputSurface.getTransformMatrix(texMatrix)
                        GLES20.glViewport(0, 0, width, height)
                        GLES20.glClearColor(0f, 0f, 0f, 1f)
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                        if (slowMotionSpeed >= 0.999f) {
                            // Normal-speed SDR transcode: one output frame per source frame.
                            if (upscaleFactor > 1 || frameDeblurrer != null) {
                                val original = readSourceFrame(
                                    shader = shader,
                                    textureId = outputSurface.textureId,
                                    texMatrix = texMatrix,
                                    width = width,
                                    height = height,
                                    aspect = frameAspect,
                                    texelWidth = sourceTexelX,
                                    texelHeight = sourceTexelY,
                                )
                                val restored = if (frameDeblurrer == null) {
                                    original
                                } else {
                                    frameDeblurrer.invoke(original).also { if (it == null) original.recycle() }
                                        ?: throw IllegalStateException("AI 동영상 DEBLUR 추론 실패")
                                }
                                if (restored !== original) original.recycle()
                                try {
                                    val outputFrame = if (upscaleFactor > 1) {
                                        frameUpscaler?.invoke(restored)
                                            ?: throw IllegalStateException("AI 동영상 업스케일 추론 실패")
                                    } else restored
                                    try {
                                        drawSlowMotionOutputFrame(
                                            bitmap = outputFrame,
                                            sourceTimeUs = ptsUs,
                                            startUs = startUs,
                                            speed = 1f,
                                            shader = shader,
                                            egl = egl,
                                            eglSurface = eglSurface,
                                            filter = filter,
                                            frameAspect = frameAspect,
                                            texelX = outputTexelX,
                                            texelY = outputTexelY,
                                        )
                                    } finally {
                                        if (outputFrame !== restored) outputFrame.recycle()
                                    }
                                } finally {
                                    restored.recycle()
                                }
                            } else {
                                val rollRadians = Math.toRadians(rollAt(ptsUs).toDouble()).toFloat()
                                val fillZoom = filter.fillZoom(rollRadians, frameAspect)
                                shader.draw(
                                    textureId = outputSurface.textureId,
                                    texMatrix = texMatrix,
                                    tone = tone,
                                    rollRadians = rollRadians,
                                    zoom = fillZoom,
                                    texelWidth = outputTexelX,
                                    texelHeight = outputTexelY,
                                    aspect = frameAspect,
                                )
                                egl.setPresentationTime(eglSurface, (ptsUs - startUs) * 1_000L)
                                if (!egl.swapBuffers(eglSurface)) {
                                    AiproLog.e(TAG, "swapBuffers 실패")
                                    break
                                }
                            }
                            ++frames
                        } else {
                            // Read an untone-mapped source frame from the GL surface, then generate
                            // temporal midpoints with the installed two-frame local AI model.
                            val rawSourceFrame = readSourceFrame(
                                shader = shader,
                                textureId = outputSurface.textureId,
                                texMatrix = texMatrix,
                                width = width,
                                height = height,
                                aspect = frameAspect,
                                texelWidth = sourceTexelX,
                                texelHeight = sourceTexelY,
                            )
                            val sourceFrame = if (frameDeblurrer == null) {
                                rawSourceFrame
                            } else {
                                frameDeblurrer.invoke(rawSourceFrame).also { if (it == null) rawSourceFrame.recycle() }
                                    ?: throw IllegalStateException("AI 슬로모션 원본 프레임 DEBLUR 실패")
                            }
                            if (sourceFrame !== rawSourceFrame) rawSourceFrame.recycle()
                            val previous = previousSourceFrame
                            if (previous == null) {
                                drawSlowMotionOutputFrame(
                                    bitmap = sourceFrame,
                                    sourceTimeUs = ptsUs,
                                    startUs = startUs,
                                    speed = slowMotionSpeed,
                                    shader = shader,
                                    egl = egl,
                                    eglSurface = eglSurface,
                                    filter = filter,
                                    frameAspect = frameAspect,
                                    texelX = outputTexelX,
                                    texelY = outputTexelY,
                                )
                                ++frames
                            } else {
                                val intervalSteps = (1f / slowMotionSpeed).roundToInt().coerceIn(2, 20)
                                val sourceSpanUs = (ptsUs - previousSourceTimeUs).coerceAtLeast(1L)
                                val intermediateFractions = (1 until intervalSteps).map {
                                    it.toFloat() / intervalSteps.toFloat()
                                }
                                val intermediateFrames = frameInterpolator?.invoke(
                                    previous,
                                    sourceFrame,
                                    intermediateFractions,
                                ) ?: throw IllegalStateException("AI 프레임 보간 모델 추론 실패")
                                check(intermediateFrames.size == intermediateFractions.size) {
                                    "AI 보간 모델이 요청한 수만큼 프레임을 생성하지 못했습니다"
                                }
                                for (index in intermediateFrames.indices) {
                                    val fraction = intermediateFractions[index]
                                    val sampleTimeUs = previousSourceTimeUs + (sourceSpanUs * fraction).toLong()
                                    val frame = intermediateFrames[index]
                                    val restoredFrame = if (frameDeblurrer == null) frame else {
                                        frameDeblurrer.invoke(frame).also { if (it == null) frame.recycle() }
                                            ?: throw IllegalStateException("AI 보간 프레임 DEBLUR 실패")
                                    }
                                    try {
                                    drawSlowMotionOutputFrame(
                                        bitmap = restoredFrame,
                                        sourceTimeUs = sampleTimeUs,
                                        startUs = startUs,
                                        speed = slowMotionSpeed,
                                        shader = shader,
                                        egl = egl,
                                        eglSurface = eglSurface,
                                        filter = filter,
                                        frameAspect = frameAspect,
                                        texelX = outputTexelX,
                                        texelY = outputTexelY,
                                    )
                                    ++frames
                                    } finally {
                                        if (restoredFrame !== frame) restoredFrame.recycle()
                                        frame.recycle()
                                    }
                                }
                                drawSlowMotionOutputFrame(
                                    bitmap = sourceFrame,
                                    sourceTimeUs = ptsUs,
                                    startUs = startUs,
                                    speed = slowMotionSpeed,
                                    shader = shader,
                                    egl = egl,
                                    eglSurface = eglSurface,
                                    filter = filter,
                                    frameAspect = frameAspect,
                                    texelX = outputTexelX,
                                    texelY = outputTexelY,
                                )
                                ++frames
                                previous.recycle()
                            }
                            previousSourceFrame = sourceFrame
                            previousSourceTimeUs = ptsUs
                        }
                    }
                    if (eos) decoderDone = true
                    if (ptsUs >= endUs && bufferInfo.size > 0) decoderDone = true
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // Decoder format change is normal; the GL path does not need it.
                }
            }

            // Drain every encoded output, including the multiple AI-inserted frames per source frame.
            drainEncoderOutput()

            if (decoderDone && !encoderDone) {
                val signal = encoder.dequeueInputBuffer(0)
                if (signal >= 0) {
                    encoder.queueInputBuffer(signal, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                }
            }
            }
        } finally {
            previousSourceFrame?.recycle()
        }
        return SegmentResult(frames = frames, startUs = startUs, endUs = endUs, usedGl = true, audioCopied = false)
    }

    /** Copies the pre-registered audio track sample-for-sample; no track may be added after muxer.start(). */
    private fun copyAudio(
        extractor: MediaExtractor,
        audioTrackIndex: Int,
        outputTrack: Int,
        startUs: Long,
        endUs: Long,
        muxer: MediaMuxer,
    ): Boolean = runCatching {
        val info = MediaCodec.BufferInfo()
        val buffer = ByteBuffer.allocate(256 * 1024)
        while (true) {
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            buffer.position(0)
            buffer.limit(size)
            val pts = extractor.sampleTime
            if (pts >= endUs) break
            if (pts >= startUs) {
                info.set(0, size, (pts - startUs).coerceAtLeast(0L), extractor.sampleFlags)
                muxer.writeSampleData(outputTrack, buffer, info)
            }
            extractor.advance()
        }
        true
    }.onFailure { AiproLog.e(TAG, "오디오 복사 실패", it) }.getOrDefault(false)

    private fun encoderFormat(mime: String, width: Int, height: Int): MediaFormat {
        val format = MediaFormat.createVideoFormat(mime, width, height)
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
        )
        // ~0.12 bit per pixel per frame is a safe "high quality but not absurd" default for 1080p/4K.
        format.setInteger(MediaFormat.KEY_BIT_RATE, (width * height * frameRate * 0.12).toInt().coerceAtLeast(4_000_000))
        format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        return format
    }

    private fun findTrack(extractor: MediaExtractor, prefix: String): Int? {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(prefix)) return i
        }
        return null
    }

    private fun createExternalTexture(): Int {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textures[0])
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE,
        )
        return textures[0]
    }


    /** Read the just-rendered neutral source frame from the encoder EGL surface (GL is bottom-up). */
    private fun readSourceFrame(
        shader: ToneShaderProgram,
        textureId: Int,
        texMatrix: FloatArray,
        width: Int,
        height: Int,
        aspect: Float,
        texelWidth: Float,
        texelHeight: Float,
    ): Bitmap {
        shader.draw(
            textureId = textureId,
            texMatrix = texMatrix,
            tone = VideoTone(
                stretchLow = 0,
                stretchHigh = 255,
                contrast = 1f,
                saturation = 1f,
                sharpen = 0f,
                brightness = 0f,
                temperature = 0f,
                tint = 0f,
                shadows = 0f,
                highlights = 0f,
                gamma = 1f,
            ),
            rollRadians = 0f,
            zoom = 1f,
            texelWidth = texelWidth,
            texelHeight = texelHeight,
            aspect = aspect,
        )
        val bytes = ByteBuffer.allocateDirect(width * height * 4)
            .order(java.nio.ByteOrder.nativeOrder())
        GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bytes)
        bytes.position(0)
        val pixels = IntArray(width * height)
        for (glY in 0 until height) {
            val bitmapY = height - 1 - glY
            for (x in 0 until width) {
                val red = bytes.get().toInt() and 0xFF
                val green = bytes.get().toInt() and 0xFF
                val blue = bytes.get().toInt() and 0xFF
                val alpha = bytes.get().toInt() and 0xFF
                pixels[bitmapY * width + x] =
                    (alpha shl 24) or (red shl 16) or (green shl 8) or blue
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    /** Draw one AI-created or original frame at its retimed PTS; the output raster never changes size. */
    private fun drawSlowMotionOutputFrame(
        bitmap: Bitmap,
        sourceTimeUs: Long,
        startUs: Long,
        speed: Float,
        shader: ToneShaderProgram,
        egl: EglCore,
        eglSurface: android.opengl.EGLSurface,
        filter: HorizonFilter,
        frameAspect: Float,
        texelX: Float,
        texelY: Float,
    ) {
        val rollRadians = Math.toRadians(rollAt(sourceTimeUs).toDouble()).toFloat()
        val fillZoom = filter.fillZoom(rollRadians, frameAspect)
        GLES20.glViewport(0, 0, bitmap.width, bitmap.height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        check(
            shader.drawBitmap(
                bitmap = bitmap,
                tone = tone,
                rollRadians = rollRadians,
                zoom = fillZoom,
                texelWidth = texelX,
                texelHeight = texelY,
                aspect = frameAspect,
            ),
        ) { "AI 보간 프레임을 GL 인코더에 업로드하지 못했습니다" }
        val outputTimeUs = ((sourceTimeUs - startUs).coerceAtLeast(0L) / speed).toLong()
        egl.setPresentationTime(eglSurface, outputTimeUs * 1_000L)
        check(egl.swapBuffers(eglSurface)) { "슬로모션 프레임 인코딩 실패" }
    }

    /** Shortest-path interpolation between sensor samples; falls back to the legacy fixed roll. */
    private fun rollAt(timeUs: Long): Float {
        if (horizonSamples.isEmpty()) return horizonRollDegrees
        val first = horizonSamples.first()
        val last = horizonSamples.last()
        if (timeUs <= first.timeUs) return first.rollDegrees
        if (timeUs >= last.timeUs) return last.rollDegrees
        val rightIndex = horizonSamples.binarySearch { it.timeUs.compareTo(timeUs) }
            .let { if (it >= 0) it else -it - 1 }
        val right = horizonSamples[rightIndex]
        val left = horizonSamples[rightIndex - 1]
        val span = (right.timeUs - left.timeUs).coerceAtLeast(1L)
        val fraction = ((timeUs - left.timeUs).toFloat() / span).coerceIn(0f, 1f)
        var delta = (right.rollDegrees - left.rollDegrees) % 360f
        if (delta > 180f) delta -= 360f
        if (delta < -180f) delta += 360f
        return left.rollDegrees + delta * fraction
    }

    companion object {
        private const val TAG = "VideoSegment"
        private const val MAX_AI_SLOW_MOTION_PIXELS = 2_073_600L

        /** Reads the video geometry/rotation/duration without decoding anything. */
        fun probe(context: Context, uri: Uri): SourceInfo? = runCatching {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, uri, null)
                var videoTrack = -1
                for (i in 0 until extractor.trackCount) {
                    val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/")) {
                        videoTrack = i
                        break
                    }
                }
                if (videoTrack < 0) return null
                val format = extractor.getTrackFormat(videoTrack)
                val width = format.getInteger(MediaFormat.KEY_WIDTH)
                val height = format.getInteger(MediaFormat.KEY_HEIGHT)
                val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                    format.getInteger(MediaFormat.KEY_ROTATION)
                } else {
                    0
                }
                val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    format.getLong(MediaFormat.KEY_DURATION)
                } else {
                    0L
                }
                val transfer = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                    format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                } else {
                    MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                }
                val profile = if (format.containsKey(MediaFormat.KEY_PROFILE)) {
                    format.getInteger(MediaFormat.KEY_PROFILE)
                } else {
                    0
                }
                val isHdr = transfer == MediaFormat.COLOR_TRANSFER_ST2084 ||
                    transfer == MediaFormat.COLOR_TRANSFER_HLG ||
                    profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                    profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                val fps = if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    format.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(1, 240)
                } else 30
                SourceInfo(width, height, ((rotation % 360) + 360) % 360, duration, isHdr, fps)
            } finally {
                extractor.release()
            }
        }.onFailure { AiproLog.e(TAG, "소스 분석 실패", it) }.getOrNull()
    }

    data class SourceInfo(val width: Int, val height: Int, val rotationDegrees: Int, val durationUs: Long, val isHdr: Boolean = false, val frameRate: Int = 30)
}

/** SurfaceTexture wrapper that lets the transcode loop wait for the next decoded frame. */
internal class DecoderOutputSurface(val textureId: Int) {

    private val texture = android.graphics.SurfaceTexture(textureId)
    val surface: Surface = Surface(texture)
    private val latch = AtomicReference(CountDownLatch(1))

    init {
        texture.setOnFrameAvailableListener {
            latch.get().countDown()
        }
    }

    fun awaitFrame(timeoutMs: Long = 4_000L): Boolean {
        val current = latch.get()
        val ok = current.await(timeoutMs, TimeUnit.MILLISECONDS)
        if (ok) latch.set(CountDownLatch(1))
        return ok
    }

    fun updateTexImage() {
        runCatching { texture.updateTexImage() }
    }

    fun getTransformMatrix(matrix: FloatArray) {
        texture.getTransformMatrix(matrix)
    }

    fun release() {
        runCatching { surface.release() }
        runCatching { texture.release() }
    }
}
