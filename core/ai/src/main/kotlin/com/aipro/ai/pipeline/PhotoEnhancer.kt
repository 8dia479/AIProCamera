package com.aipro.ai.pipeline

import android.graphics.Bitmap
import com.aipro.ai.inference.CompiledModelRunner
import com.aipro.ai.backend.AccelerationBackend
import com.aipro.ai.model.ModelManager
import com.aipro.ai.model.ModelTask
import com.aipro.ai.scene.SceneAnalyzer
import com.aipro.ai.scene.SceneAnalysis
import com.aipro.common.AiproLog
import com.aipro.common.ShootingPurpose
import com.aipro.nativebridge.NativeImageOps

/**
 * The photo enhancement pipeline described in spec section 8.
 *
 * Order: scene analysis → plan → denoise → (portrait) → optional upscale → tone/colour → detail.
 * Each stage prefers an installed AI model and falls back to the host-tested native implementation,
 * recording in [EnhancementResult.steps] which path actually ran. Nothing here touches the original
 * file; the caller writes the result to `Enhanced/`.
 */
class PhotoEnhancer(
    private val models: ModelManager,
    private val sceneAnalyzer: SceneAnalyzer,
) {

    private companion object {
        const val TAG = "Enhancer"
        const val MAX_TILED_OUTPUT_BYTES = 256L * 1024L * 1024L
    }

    fun enhance(
        source: Bitmap,
        purpose: ShootingPurpose,
        nightEnabled: Boolean,
        maxUpscale: Int = 1,
        threads: Int = 4,
        backend: AccelerationBackend = AccelerationBackend.CPU_XNNPACK,
        analysisOverride: SceneAnalysis? = null,
    ): EnhancementResult? {
        val startedAt = System.currentTimeMillis()
        val working = if (source.isMutable && source.config == Bitmap.Config.ARGB_8888) source
        else source.copy(Bitmap.Config.ARGB_8888, true) ?: return null
        val analysis = analysisOverride ?: sceneAnalyzer.analyze(working)
        val plan = EnhancementPlan.build(analysis, purpose, nightEnabled, maxUpscale)
        val steps = mutableListOf<String>()
        val usedModels = mutableListOf<String>()
        var current = working
        var width = current.width
        var height = current.height

        // 1) Noise removal -------------------------------------------------------
        val denoiseModel = models.modelFor(ModelTask.DENOISE)
        val denoiseModelResult = denoiseModel?.let { runModel(ModelTask.DENOISE, current, threads, backend) }
        if (denoiseModelResult != null) {
            current.recycle()
            current = denoiseModelResult
            usedModels += denoiseModel!!.id
            steps += "denoise(model:${denoiseModel.displayName})"
        } else if (NativeImageOps.denoise(current, plan.denoiseRadius, plan.denoiseSigma)) {
            steps += "denoise(classical r=${plan.denoiseRadius} σ=${plan.denoiseSigma.toInt()})"
        } else {
            steps += "denoise(skipped)"
        }

        // 2) Learned deblur (only when a compatible local model is installed) -----
        val deblurModel = models.modelFor(ModelTask.DEBLUR)
        val deblurResult = deblurModel?.let { runModel(ModelTask.DEBLUR, current, threads, backend) }
        if (deblurResult != null) {
            current.recycle()
            current = deblurResult
            usedModels += deblurModel!!.id
            steps += "deblur(model:${deblurModel.displayName})"
        } else {
            steps += "deblur(skipped: 로컬 DEBLUR 모델 미설치)"
        }

        // 3) Portrait treatment --------------------------------------------------
        if (plan.portraitSmoothing > 0f) {
            val portraitModel = models.modelFor(ModelTask.PORTRAIT)
            val portraitResult = portraitModel?.let { runModel(ModelTask.PORTRAIT, current, threads, backend) }
            if (portraitResult != null) {
                current.recycle()
                current = portraitResult
                usedModels += portraitModel!!.id
                steps += "portrait(model:${portraitModel.displayName})"
            } else if (NativeImageOps.smoothPortrait(current, plan.portraitSmoothing)) {
                steps += "portrait(edge-aware ${(plan.portraitSmoothing * 100).toInt()}%)"
            }
        }

        // 4) Optional upscaling --------------------------------------------------
        if (plan.upscaleFactor > 1) {
            val srModel = models.modelFor(ModelTask.SUPER_RESOLUTION)
            val srResult = srModel?.let {
                runModel(
                    ModelTask.SUPER_RESOLUTION,
                    current,
                    threads,
                    backend,
                    maxOutputScale = plan.upscaleFactor,
                )
            }
            if (srResult != null && srResult.width > current.width && srResult.height > current.height) {
                current.recycle()
                current = srResult
                usedModels += srModel!!.id
                steps += "upscale(ai-model:${srModel.displayName} ${srResult.width}x${srResult.height})"
            } else {
                srResult?.recycle()
                // Never label a bicubic resize as AI super-resolution. Keep the source-sized image
                // until a compatible local model has actually produced additional learned detail.
                steps += if (srModel == null) {
                    "upscale(skipped: 로컬 SUPER_RESOLUTION 모델 미설치)"
                } else {
                    "upscale(skipped: 모델 추론 실패 또는 배율 출력 미지원)"
                }
            }
        }

        // 5) Tone curve + colour -------------------------------------------------
        val lut = NativeImageOps.purposeLut(plan.purpose.ordinal, plan.contrastBoost)
        val toneApplied = NativeImageOps.applyToneAndColor(
            current,
            lut,
            plan.saturation,
            if (plan.nightMode) plan.temperature * 0.5f else plan.temperature,
        )
        steps += if (toneApplied) {
            "tone(lut=${plan.purpose.name.lowercase()}, sat=${plan.saturation}, temp=${plan.temperature})"
        } else {
            "tone(skipped)"
        }

        // 6) Detail recovery -----------------------------------------------------
        if (NativeImageOps.sharpen(current, plan.sharpenAmount)) {
            steps += "detail(unsharp ${plan.sharpenAmount})"
        }

        width = current.width
        height = current.height
        AiproLog.i(TAG, "enhanced ${width}x$height in ${System.currentTimeMillis() - startedAt}ms :: ${steps.joinToString()}")

        return EnhancementResult(
            bitmap = current,
            width = width,
            height = height,
            steps = steps,
            modelIds = usedModels,
            elapsedMs = System.currentTimeMillis() - startedAt,
            plan = plan,
            scene = analysis,
        )
    }

    /**
     * Processes a full-resolution original in overlapping regions. Only the final output bitmap
     * spans the complete image; source decoding and AI/native working buffers remain tile-sized.
     * The overlap is cropped away from each tile to suppress model/denoise edge seams.
     */
    fun enhanceTiled(
        reader: RegionCaptureReader,
        purpose: ShootingPurpose,
        nightEnabled: Boolean,
        threads: Int = 4,
        backend: AccelerationBackend = AccelerationBackend.CPU_XNNPACK,
        tileSize: Int = 768,
        overlap: Int = 64,
        requestedUpscaleFactor: Int = 1,
        onProgress: (Float) -> Unit = {},
    ): EnhancementResult? {
        val startedAt = System.currentTimeMillis()
        val width = reader.width
        val height = reader.height
        if (width <= 0 || height <= 0) return null
        val outputBytes = width.toLong() * height * 4L
        require(outputBytes <= MAX_TILED_OUTPUT_BYTES) {
            "원본 출력이 너무 커서 타일 처리할 수 없습니다 (${width}×${height}, ${outputBytes / 1024 / 1024}MB)"
        }

        val thumbnail = reader.decodeThumbnail(1024) ?: return null
        val analysis = try {
            sceneAnalyzer.analyze(thumbnail)
        } finally {
            thumbnail.recycle()
        }

        val output = try {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        } catch (error: OutOfMemoryError) {
            AiproLog.e(TAG, "full-resolution tiled output allocation failed", error)
            return null
        }
        val canvas = android.graphics.Canvas(output)
        val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
        val coreSize = tileSize.coerceIn(256, 1536)
        val pad = overlap.coerceIn(16, 192)
        val columns = (width + coreSize - 1) / coreSize
        val rows = (height + coreSize - 1) / coreSize
        val totalTiles = columns * rows
        var completed = 0
        var templatePlan: EnhancementPlan? = null
        var templateScene: SceneAnalysis? = null
        val modelIds = linkedSetOf<String>()
        val tileSteps = linkedSetOf<String>()

        try {
            for (coreTop in 0 until height step coreSize) {
                for (coreLeft in 0 until width step coreSize) {
                    val coreRight = minOf(coreLeft + coreSize, width)
                    val coreBottom = minOf(coreTop + coreSize, height)
                    val regionLeft = maxOf(0, coreLeft - pad)
                    val regionTop = maxOf(0, coreTop - pad)
                    val regionRight = minOf(width, coreRight + pad)
                    val regionBottom = minOf(height, coreBottom + pad)
                    val tileInput = reader.decodeRegion(
                        android.graphics.Rect(regionLeft, regionTop, regionRight, regionBottom),
                    ) ?: error("타일 원본을 읽지 못했습니다: x=${regionLeft} y=${regionTop}")
                    var tileResult: EnhancementResult? = null
                    try {
                        tileResult = enhance(
                            source = tileInput,
                            purpose = purpose,
                            nightEnabled = nightEnabled,
                            maxUpscale = 1,
                            threads = threads,
                            backend = backend,
                            analysisOverride = analysis,
                        ) ?: error("타일 AI 보정 결과가 없습니다")
                        val sourceRect = android.graphics.Rect(
                            coreLeft - regionLeft,
                            coreTop - regionTop,
                            coreRight - regionLeft,
                            coreBottom - regionTop,
                        )
                        val destinationRect = android.graphics.Rect(coreLeft, coreTop, coreRight, coreBottom)
                        canvas.drawBitmap(tileResult.bitmap, sourceRect, destinationRect, paint)
                        if (templatePlan == null) {
                            templatePlan = tileResult.plan
                            templateScene = tileResult.scene
                        }
                        modelIds += tileResult.modelIds
                        tileSteps += tileResult.steps
                    } finally {
                        tileResult?.bitmap?.takeIf { it !== tileInput && it !== output }?.recycle()
                        tileInput.recycle()
                    }
                    completed += 1
                    onProgress(completed.toFloat() / totalTiles.toFloat())
                }
            }

            val plan = templatePlan ?: error("처리된 이미지 타일이 없습니다")
            val scene = templateScene ?: error("타일 장면 분석 결과가 없습니다")
            val steps = tileSteps.toMutableList().apply {
                add("tiled(full-resolution ${width}x${height}, ${totalTiles} tiles, overlap=${pad}px)")
                if (requestedUpscaleFactor > 1) {
                    add("upscale(skipped: tiled full-resolution mode preserves the original raster; SR is disabled above 12 MP)")
                }
            }
            AiproLog.i(
                TAG,
                "tiled enhanced ${width}x${height} using $totalTiles tiles in ${System.currentTimeMillis() - startedAt}ms",
            )
            return EnhancementResult(
                bitmap = output,
                width = width,
                height = height,
                steps = steps,
                modelIds = modelIds.toList(),
                elapsedMs = System.currentTimeMillis() - startedAt,
                plan = plan,
                scene = scene,
            )
        } catch (error: Throwable) {
            output.recycle()
            AiproLog.e(TAG, "tiled photo enhancement failed", error)
            throw error
        }
    }

    /**
     * Runs a two-input local inpainting model. The mask is grayscale: white pixels identify the
     * region to replace, black pixels are preserved. A compatible model is user-installed.
     */
    fun eraseObjects(
        source: Bitmap,
        mask: Bitmap,
        threads: Int = 4,
        backend: AccelerationBackend = AccelerationBackend.CPU_XNNPACK,
    ): Bitmap? {
        val manifest = models.modelFor(ModelTask.OBJECT_REMOVAL) ?: return null
        if (manifest.inputShapes.size != 2 ||
            manifest.inputShapes[0].getOrNull(3) != 3 ||
            manifest.inputShapes[1].getOrNull(3) != 1 ||
            manifest.outputShape.getOrNull(3)?.let { it >= 3 } != true
        ) {
            AiproLog.w(TAG, "object-removal model needs image+mask input tensors")
            return null
        }
        return runModel(ModelTask.OBJECT_REMOVAL, source, threads, backend, mask)
    }

    /** Runs an installed image model on NPU, then GPU, then CPU. */
    private fun runModel(
        task: ModelTask,
        bitmap: Bitmap,
        threads: Int,
        backend: AccelerationBackend,
        maskBitmap: Bitmap? = null,
        maxOutputScale: Int? = null,
    ): Bitmap? {
        val manifest = models.modelFor(task) ?: return null
        val file = models.fileFor(manifest)
        if (!file.isFile) return null
        val result = CompiledModelRunner.run(
            context = models.applicationContext(),
            file = file,
            manifest = manifest,
            bitmap = bitmap,
            preferNpu = backend == AccelerationBackend.NPU_QNN,
            preferGpu = backend != AccelerationBackend.CPU_XNNPACK,
            threads = threads,
            maskBitmap = maskBitmap,
            maxOutputScale = maxOutputScale,
        ) ?: return null
        AiproLog.i(TAG, "model ${manifest.displayName}: ${result.accelerator.name}")
        return result.bitmap
    }
}
