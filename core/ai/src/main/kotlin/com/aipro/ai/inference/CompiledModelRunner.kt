package com.aipro.ai.inference

import android.content.Context
import android.graphics.Bitmap
import com.aipro.ai.model.ModelManifest
import com.aipro.ai.model.ModelTask
import com.aipro.common.AiproLog
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.BuiltinNpuAcceleratorProvider
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.LiteRtException
import com.google.ai.edge.litert.TensorBuffer
import java.io.File

/**
 * Executes image-to-image LiteRT models using the standalone CompiledModel API.
 * Each model is created, run, and closed synchronously on the same background worker thread.
 */
internal object CompiledModelRunner {

    data class Result(val bitmap: Bitmap, val accelerator: Accelerator)

    // GPU-only and NPU-provider environments must not share a cache slot. Creating the GPU
    // environment first without the Qualcomm provider used to make later NPU probes reuse it.
    @Volatile private var gpuEnvironment: Environment? = null
    @Volatile private var npuEnvironment: Environment? = null

    @Synchronized
    private fun environment(context: Context, useNpu: Boolean): Environment {
        val app = context.applicationContext
        if (useNpu) {
            npuEnvironment?.let { return it }
            System.loadLibrary("QnnSystem")
            System.loadLibrary("QnnHtp")
            return Environment.create(app, BuiltinNpuAcceleratorProvider(app)).also { npuEnvironment = it }
        }
        gpuEnvironment?.let { return it }
        return Environment.create(app).also { gpuEnvironment = it }
    }

    fun availableAccelerators(context: Context, useNpu: Boolean): Set<String> {
        val env = environment(context, useNpu)
        val method = env.javaClass.getMethod("getAvailableAccelerators")
        val values = method.invoke(env) as? Collection<*> ?: return emptySet()
        return values.mapNotNull { (it as? Enum<*>)?.name }.toSet()
    }

    fun run(
        context: Context,
        file: File,
        manifest: ModelManifest,
        bitmap: Bitmap,
        preferNpu: Boolean,
        preferGpu: Boolean,
        threads: Int,
        maskBitmap: Bitmap? = null,
        secondFrameBitmap: Bitmap? = null,
        timeFraction: Float? = null,
        maxOutputScale: Int? = null,
    ): Result? {
        require(file.isFile) { "모델 파일이 없습니다" }
        require(manifest.inputShape.size >= 4 && manifest.outputShape.size >= 4) {
            "이미지 모델의 rank-4 입력/출력 형상이 필요합니다"
        }
        val inputSpec = imageSpec(manifest.inputShape)
        val outputSpec = imageSpec(manifest.outputShape)
        val inputHeight = inputSpec.height
        val inputWidth = inputSpec.width
        val inputChannels = inputSpec.channels
        val outputHeight = outputSpec.height
        val outputWidth = outputSpec.width
        val outputChannels = outputSpec.channels
        require(inputWidth > 0 && inputHeight > 0 && inputChannels in 1..4) { "지원하지 않는 입력 형상" }
        require(outputWidth > 0 && outputHeight > 0 && outputChannels in 1..4) { "지원하지 않는 출력 형상" }

        val supportsNpu = runCatching { BuiltinNpuAcceleratorProvider(context).isDeviceSupported() }
            .getOrDefault(false)
        val env = environment(context, useNpu = preferNpu && supportsNpu)
        val available = runCatching { availableAccelerators(context, useNpu = preferNpu && supportsNpu) }
            .getOrDefault(emptySet())

        val attempts = buildList {
            if (preferNpu && supportsNpu && available.contains("NPU")) {
                add(
                    Accelerator.NPU to CompiledModel.Options(Accelerator.NPU, Accelerator.GPU, Accelerator.CPU).apply {
                        qualcommOptions = CompiledModel.QualcommOptions(
                            htpPerformanceMode = CompiledModel.QualcommOptions.HtpPerformanceMode.HIGH_PERFORMANCE,
                        )
                    },
                )
            }
            if (preferGpu && available.contains("GPU")) {
                add(Accelerator.GPU to CompiledModel.Options(Accelerator.GPU, Accelerator.CPU))
            }
            add(
                Accelerator.CPU to CompiledModel.Options(Accelerator.CPU).apply {
                    cpuOptions = CompiledModel.CpuOptions(numThreads = threads.coerceIn(1, 8))
                },
            )
        }

        var model: CompiledModel? = null
        var selected = Accelerator.CPU
        for ((accelerator, options) in attempts) {
            try {
                model = CompiledModel.create(file.absolutePath, options, env)
                selected = accelerator
                break
            } catch (error: LiteRtException) {
                AiproLog.w("CompiledRunner", "$accelerator 컴파일 실패 → 다음 가속기", error)
            } catch (error: Throwable) {
                AiproLog.w("CompiledRunner", "$accelerator 초기화 실패 → 다음 가속기", error)
            }
        }
        val compiled = model ?: return null
        val inputs = mutableListOf<TensorBuffer>()
        val outputs = mutableListOf<TensorBuffer>()
        try {
            inputs += compiled.createInputBuffers()
            outputs += compiled.createOutputBuffers()
            require(inputs.isNotEmpty() && outputs.isNotEmpty()) { "모델 텐서 생성 실패" }

            val inputType = manifest.dataType.uppercase()
            require(inputType.contains("FLOAT") || inputType.contains("INT8") || inputType.contains("UINT8")) {
                "지원하지 않는 입력 자료형: $inputType"
            }
            require(
                manifest.modelTask != ModelTask.FRAME_INTERPOLATION ||
                    ((secondFrameBitmap != null && manifest.inputShapes.size == 2 && timeFraction == null) ||
                        (secondFrameBitmap != null && manifest.inputShapes.size == 3 && timeFraction != null))
            ) { "프레임 보간 모델의 입력 구조와 시간 비율 설정이 맞지 않습니다" }

            val preserveSpatialAspect = manifest.modelTask == ModelTask.FRAME_INTERPOLATION ||
                manifest.modelTask == ModelTask.OBJECT_REMOVAL
            val preparedFirst = prepareBitmap(bitmap, inputWidth, inputHeight, preserveSpatialAspect)
            val pixels = IntArray(inputWidth * inputHeight)
            try {
                preparedFirst.bitmap.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)
            } finally {
                if (preparedFirst.bitmap !== bitmap) preparedFirst.bitmap.recycle()
            }
            writeImageTensor(inputs[0], pixels, inputSpec, inputType, mask = false)

            val secondBitmap = maskBitmap ?: secondFrameBitmap
            if (secondBitmap != null) {
                val isMaskInput = manifest.modelTask == ModelTask.OBJECT_REMOVAL && maskBitmap != null
                val isFrameInput = manifest.modelTask == ModelTask.FRAME_INTERPOLATION && secondFrameBitmap != null
                require(isMaskInput || isFrameInput) {
                    "두 번째 입력은 AI 지우개 마스크 또는 프레임 보간용 두 번째 프레임이어야 합니다"
                }
                require(manifest.inputShapes.size >= 2 && inputs.size >= 2) {
                    "이 모델은 두 개의 입력 텐서가 필요합니다"
                }
                val secondSpec = imageSpec(manifest.inputShapes[1])
                require(secondSpec.width > 0 && secondSpec.height > 0 && secondSpec.channels in 1..3) {
                    "두 번째 입력 이미지 형상을 지원하지 않습니다"
                }
                val preparedSecond = prepareBitmap(
                    secondBitmap,
                    secondSpec.width,
                    secondSpec.height,
                    preserveAspect = isFrameInput || isMaskInput,
                )
                val secondPixels = IntArray(secondSpec.width * secondSpec.height)
                try {
                    preparedSecond.bitmap.getPixels(
                        secondPixels, 0, secondSpec.width, 0, 0, secondSpec.width, secondSpec.height,
                    )
                } finally {
                    if (preparedSecond.bitmap !== secondBitmap) preparedSecond.bitmap.recycle()
                }
                writeImageTensor(inputs[1], secondPixels, secondSpec, inputType, mask = isMaskInput)
            } else if (manifest.modelTask == ModelTask.OBJECT_REMOVAL) {
                error("AI 지우개에는 사용자가 그린 마스크가 필요합니다")
            } else if (manifest.modelTask == ModelTask.FRAME_INTERPOLATION) {
                error("프레임 보간에는 이전/다음 프레임 두 장이 필요합니다")
            }

            if (timeFraction != null) {
                require(manifest.modelTask == ModelTask.FRAME_INTERPOLATION) {
                    "시간 비율 입력은 프레임 보간 모델에만 사용할 수 있습니다"
                }
                require(inputs.size == 3 && manifest.inputShapes.size == 3) {
                    "시간 비율형 프레임 보간 모델은 3개 입력 텐서가 필요합니다"
                }
                require(inputType.contains("FLOAT")) {
                    "시간 비율형 프레임 보간 모델은 FLOAT 입력만 지원합니다"
                }
                require(timeFraction.isFinite() && timeFraction in 0f..1f) {
                    "프레임 보간 시간 비율은 0~1 범위여야 합니다"
                }
                require(manifest.inputShapes[2].fold(1L) { acc, dim -> acc * dim } == 1L) {
                    "시간 비율 입력은 스칼라 텐서여야 합니다"
                }
                inputs[2].writeFloat(floatArrayOf(timeFraction))
            } else if (manifest.modelTask == ModelTask.FRAME_INTERPOLATION && inputs.size == 3) {
                error("3입력 RIFE 계열 모델에는 시간 비율이 필요합니다")
            }

            compiled.run(inputs, outputs)

            val isSuperResolution = manifest.modelTask == ModelTask.SUPER_RESOLUTION &&
                (outputWidth > inputWidth || outputHeight > inputHeight)
            val modelScaleX = outputWidth.toFloat() / inputWidth.toFloat()
            val modelScaleY = outputHeight.toFloat() / inputHeight.toFloat()
            val scaleCap = maxOutputScale?.coerceAtLeast(1)?.toFloat()
            val targetWidth = if (isSuperResolution) {
                (bitmap.width * (if (scaleCap == null) modelScaleX else minOf(modelScaleX, scaleCap)))
                    .toInt().coerceAtLeast(1)
            } else outputWidth
            val targetHeight = if (isSuperResolution) {
                (bitmap.height * (if (scaleCap == null) modelScaleY else minOf(modelScaleY, scaleCap)))
                    .toInt().coerceAtLeast(1)
            } else outputHeight
            // Do not allocate a full 4x ARGB bitmap when the user selected 2x. Sample the model
            // output tensor directly into the requested output raster.
            val outputPixels = IntArray(targetWidth * targetHeight)
            val outputType = manifest.dataType.uppercase()
            fun outputBase(pixelIndex: Int, channel: Int): Int =
                if (outputSpec.channelFirst) {
                    channel * outputWidth * outputHeight + pixelIndex
                } else {
                    pixelIndex * outputChannels + channel
                }
            fun sourcePixelIndex(targetIndex: Int): Int {
                val targetX = targetIndex % targetWidth
                val targetY = targetIndex / targetWidth
                val sourceX = ((targetX + 0.5f) * outputWidth / targetWidth)
                    .toInt().coerceIn(0, outputWidth - 1)
                val sourceY = ((targetY + 0.5f) * outputHeight / targetHeight)
                    .toInt().coerceIn(0, outputHeight - 1)
                return sourceY * outputWidth + sourceX
            }
            if (outputType.contains("FLOAT")) {
                val values = outputs[0].readFloat()
                for (index in outputPixels.indices) {
                    val sourceIndex = sourcePixelIndex(index)
                    val red = outputBase(sourceIndex, 0)
                    val green = outputBase(sourceIndex, 1)
                    val blue = outputBase(sourceIndex, 2)
                    if (blue >= values.size) break
                    outputPixels[index] = argb(toByte(values[red]), toByte(values[green]), toByte(values[blue]))
                }
            } else {
                val values = outputs[0].readInt8()
                for (index in outputPixels.indices) {
                    val sourceIndex = sourcePixelIndex(index)
                    val red = outputBase(sourceIndex, 0)
                    val green = outputBase(sourceIndex, 1)
                    val blue = outputBase(sourceIndex, 2)
                    if (blue >= values.size) break
                    outputPixels[index] = argb(
                        values[red].toInt() and 0xFF,
                        values[green].toInt() and 0xFF,
                        values[blue].toInt() and 0xFF,
                    )
                }
            }

            val produced = Bitmap.createBitmap(outputPixels, targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
            val output = if ((manifest.modelTask == ModelTask.FRAME_INTERPOLATION || manifest.modelTask == ModelTask.OBJECT_REMOVAL) && preserveSpatialAspect) {
                val left = (preparedFirst.contentLeft * targetWidth.toFloat() / inputWidth.toFloat())
                    .toInt().coerceIn(0, targetWidth - 1)
                val top = (preparedFirst.contentTop * targetHeight.toFloat() / inputHeight.toFloat())
                    .toInt().coerceIn(0, targetHeight - 1)
                val cropWidth = (preparedFirst.contentWidth * targetWidth.toFloat() / inputWidth.toFloat())
                    .toInt().coerceIn(1, targetWidth - left)
                val cropHeight = (preparedFirst.contentHeight * targetHeight.toFloat() / inputHeight.toFloat())
                    .toInt().coerceIn(1, targetHeight - top)
                val content = Bitmap.createBitmap(produced, left, top, cropWidth, cropHeight)
                if (content !== produced) produced.recycle()
                if (content.width == bitmap.width && content.height == bitmap.height) content
                else Bitmap.createScaledBitmap(content, bitmap.width, bitmap.height, true).also { content.recycle() }
            } else if (isSuperResolution) {
                produced
            } else if (targetWidth == bitmap.width && targetHeight == bitmap.height) {
                produced
            } else {
                Bitmap.createScaledBitmap(produced, bitmap.width, bitmap.height, true).also { produced.recycle() }
            }
            return Result(output, selected)
        } catch (error: Throwable) {
            AiproLog.w("CompiledRunner", "$selected 추론 실패", error)
            return null
        } finally {
            inputs.forEach { runCatching { it.close() } }
            outputs.forEach { runCatching { it.close() } }
            runCatching { compiled.close() }
        }
    }

    private data class PreparedBitmap(
        val bitmap: Bitmap,
        val contentLeft: Int,
        val contentTop: Int,
        val contentWidth: Int,
        val contentHeight: Int,
    )

    /**
     * RIFE-style fixed-ratio inputs are letterboxed instead of stretched. The output is cropped
     * back to the unpadded content rectangle, preserving the original clip's aspect ratio.
     */
    private fun prepareBitmap(
        source: Bitmap,
        width: Int,
        height: Int,
        preserveAspect: Boolean,
    ): PreparedBitmap {
        if (!preserveAspect) {
            val scaled = Bitmap.createScaledBitmap(source, width, height, true)
            return PreparedBitmap(scaled, 0, 0, width, height)
        }
        val scale = minOf(width.toFloat() / source.width, height.toFloat() / source.height)
        val contentWidth = (source.width * scale).toInt().coerceIn(1, width)
        val contentHeight = (source.height * scale).toInt().coerceIn(1, height)
        val left = (width - contentWidth) / 2
        val top = (height - contentHeight) / 2
        val scaled = Bitmap.createScaledBitmap(source, contentWidth, contentHeight, true)
        val canvasBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(canvasBitmap)
        canvas.drawColor(android.graphics.Color.BLACK)
        canvas.drawBitmap(scaled, left.toFloat(), top.toFloat(), android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
        if (scaled !== source) scaled.recycle()
        return PreparedBitmap(canvasBitmap, left, top, contentWidth, contentHeight)
    }

    private data class ImageTensorSpec(
        val width: Int,
        val height: Int,
        val channels: Int,
        val channelFirst: Boolean,
    )

    /** Supports NHWC image tensors and NCHW image tensors used by RIFE mobile models. */
    private fun imageSpec(shape: List<Int>): ImageTensorSpec {
        require(shape.size == 4 && shape[0] == 1) { "배치 1의 rank-4 이미지 텐서만 지원합니다" }
        val channelFirst = shape[1] in 1..4 && shape[3] > 4
        return if (channelFirst) {
            ImageTensorSpec(width = shape[3], height = shape[2], channels = shape[1], channelFirst = true)
        } else {
            ImageTensorSpec(width = shape[2], height = shape[1], channels = shape[3], channelFirst = false)
        }
    }

    private fun writeImageTensor(
        tensor: TensorBuffer,
        pixels: IntArray,
        spec: ImageTensorSpec,
        dataType: String,
        mask: Boolean,
    ) {
        val planeSize = spec.width * spec.height
        val elements = planeSize * spec.channels
        fun tensorIndex(pixelIndex: Int, channel: Int): Int =
            if (spec.channelFirst) channel * planeSize + pixelIndex
            else pixelIndex * spec.channels + channel

        if (dataType.contains("FLOAT")) {
            val values = FloatArray(elements)
            for (pixelIndex in pixels.indices) {
                val pixel = pixels[pixelIndex]
                if (mask) {
                    val gray = (
                        0.2126f * ((pixel shr 16) and 0xFF) +
                            0.7152f * ((pixel shr 8) and 0xFF) +
                            0.0722f * (pixel and 0xFF)
                        ) / 255f
                    for (channel in 0 until spec.channels) values[tensorIndex(pixelIndex, channel)] = gray
                } else {
                    for (channel in 0 until spec.channels) {
                        values[tensorIndex(pixelIndex, channel)] = channelOf(pixel, channel) / 255f
                    }
                }
            }
            tensor.writeFloat(values)
        } else {
            val values = ByteArray(elements)
            for (pixelIndex in pixels.indices) {
                val pixel = pixels[pixelIndex]
                if (mask) {
                    val gray = (
                        0.2126f * ((pixel shr 16) and 0xFF) +
                            0.7152f * ((pixel shr 8) and 0xFF) +
                            0.0722f * (pixel and 0xFF)
                        ).toInt().coerceIn(0, 255).toByte()
                    for (channel in 0 until spec.channels) values[tensorIndex(pixelIndex, channel)] = gray
                } else {
                    for (channel in 0 until spec.channels) {
                        values[tensorIndex(pixelIndex, channel)] = channelOf(pixel, channel).toByte()
                    }
                }
            }
            tensor.writeInt8(values)
        }
    }

    private fun channelOf(pixel: Int, channel: Int): Int = when (channel) {
        0 -> (pixel shr 16) and 0xFF
        1 -> (pixel shr 8) and 0xFF
        else -> pixel and 0xFF
    }

    private fun toByte(value: Float): Int =
        if (value <= 1.5f) (value * 255f).toInt().coerceIn(0, 255)
        else value.toInt().coerceIn(0, 255)

    private fun argb(red: Int, green: Int, blue: Int): Int =
        (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
}
