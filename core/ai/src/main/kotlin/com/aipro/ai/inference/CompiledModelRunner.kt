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
    ): Result? {
        require(file.isFile) { "모델 파일이 없습니다" }
        require(manifest.inputShape.size >= 4 && manifest.outputShape.size >= 4) {
            "이미지 모델의 NHWC 입력/출력 형상이 필요합니다"
        }

        val inputHeight = manifest.inputShape[1]
        val inputWidth = manifest.inputShape[2]
        val inputChannels = manifest.inputShape[3]
        val outputHeight = manifest.outputShape[1]
        val outputWidth = manifest.outputShape[2]
        val outputChannels = manifest.outputShape[3]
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

            val resized = Bitmap.createScaledBitmap(bitmap, inputWidth, inputHeight, true)
            val pixels = IntArray(inputWidth * inputHeight)
            try {
                resized.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)
            } finally {
                if (resized !== bitmap) resized.recycle()
            }

            val inputType = manifest.dataType.uppercase()
            val elements = inputWidth * inputHeight * inputChannels
            when {
                inputType.contains("FLOAT") -> {
                    val values = FloatArray(elements)
                    var index = 0
                    for (pixel in pixels) {
                        for (channel in 0 until inputChannels) {
                            values[index++] = channelOf(pixel, channel) / 255f
                        }
                    }
                    inputs[0].writeFloat(values)
                }
                inputType.contains("INT8") || inputType.contains("UINT8") -> {
                    val values = ByteArray(elements)
                    var index = 0
                    for (pixel in pixels) {
                        for (channel in 0 until inputChannels) {
                            values[index++] = channelOf(pixel, channel).toByte()
                        }
                    }
                    inputs[0].writeInt8(values)
                }
                else -> error("지원하지 않는 입력 자료형: $inputType")
            }

            val secondBitmap = maskBitmap ?: secondFrameBitmap
            if (secondBitmap != null) {
                require(inputs.size == 2 && manifest.inputShapes.size == 2) {
                    "이 모델은 두 개의 입력 텐서가 필요합니다"
                }
                val isMaskInput = manifest.modelTask == ModelTask.OBJECT_REMOVAL && maskBitmap != null
                require(
                    isMaskInput || (manifest.modelTask == ModelTask.FRAME_INTERPOLATION && secondFrameBitmap != null),
                ) { "두 번째 입력은 AI 지우개 마스크 또는 프레임 보간용 두 번째 프레임이어야 합니다" }
                val secondShape = manifest.inputShapes[1]
                require(secondShape.size >= 4) { "두 번째 입력은 NHWC 형상이어야 합니다" }
                val secondHeight = secondShape[1]
                val secondWidth = secondShape[2]
                val secondChannels = secondShape[3]
                require(secondWidth > 0 && secondHeight > 0 && secondChannels in 1..3) {
                    "두 번째 입력은 1~3채널 NHWC 형상이어야 합니다"
                }
                val scaledSecond = Bitmap.createScaledBitmap(secondBitmap, secondWidth, secondHeight, true)
                val secondPixels = IntArray(secondWidth * secondHeight)
                try {
                    scaledSecond.getPixels(secondPixels, 0, secondWidth, 0, 0, secondWidth, secondHeight)
                } finally {
                    if (scaledSecond !== secondBitmap) scaledSecond.recycle()
                }
                val secondElements = secondWidth * secondHeight * secondChannels
                when {
                    inputType.contains("FLOAT") -> {
                        val values = FloatArray(secondElements)
                        var index = 0
                        for (pixel in secondPixels) {
                            if (isMaskInput) {
                                val gray = (
                                    0.2126f * ((pixel shr 16) and 0xFF) +
                                        0.7152f * ((pixel shr 8) and 0xFF) +
                                        0.0722f * (pixel and 0xFF)
                                    ) / 255f
                                repeat(secondChannels) { values[index++] = gray }
                            } else {
                                for (channel in 0 until secondChannels) {
                                    values[index++] = channelOf(pixel, channel) / 255f
                                }
                            }
                        }
                        inputs[1].writeFloat(values)
                    }
                    inputType.contains("INT8") || inputType.contains("UINT8") -> {
                        val values = ByteArray(secondElements)
                        var index = 0
                        for (pixel in secondPixels) {
                            if (isMaskInput) {
                                val gray = (
                                    0.2126f * ((pixel shr 16) and 0xFF) +
                                        0.7152f * ((pixel shr 8) and 0xFF) +
                                        0.0722f * (pixel and 0xFF)
                                    ).toInt().coerceIn(0, 255).toByte()
                                repeat(secondChannels) { values[index++] = gray }
                            } else {
                                for (channel in 0 until secondChannels) {
                                    values[index++] = channelOf(pixel, channel).toByte()
                                }
                            }
                        }
                        inputs[1].writeInt8(values)
                    }
                    else -> error("지원하지 않는 두 번째 입력 자료형: $inputType")
                }
            } else if (manifest.modelTask == ModelTask.OBJECT_REMOVAL) {
                error("AI 지우개에는 사용자가 그린 마스크가 필요합니다")
            } else if (manifest.modelTask == ModelTask.FRAME_INTERPOLATION) {
                error("프레임 보간에는 이전/다음 프레임 두 장이 필요합니다")
            }

            compiled.run(inputs, outputs)

            val outputPixels = IntArray(outputWidth * outputHeight)
            val outputType = manifest.dataType.uppercase()
            if (outputType.contains("FLOAT")) {
                val values = outputs[0].readFloat()
                for (index in outputPixels.indices) {
                    val base = index * outputChannels
                    if (base + 2 >= values.size) break
                    outputPixels[index] = argb(toByte(values[base]), toByte(values[base + 1]), toByte(values[base + 2]))
                }
            } else {
                val values = outputs[0].readInt8()
                for (index in outputPixels.indices) {
                    val base = index * outputChannels
                    if (base + 2 >= values.size) break
                    outputPixels[index] = argb(
                        values[base].toInt() and 0xFF,
                        values[base + 1].toInt() and 0xFF,
                        values[base + 2].toInt() and 0xFF,
                    )
                }
            }

            val produced = Bitmap.createBitmap(outputPixels, outputWidth, outputHeight, Bitmap.Config.ARGB_8888)
            val output = if (manifest.modelTask == ModelTask.SUPER_RESOLUTION &&
                (outputWidth > inputWidth || outputHeight > inputHeight)
            ) {
                // Preserve the model's spatial scale. Map the fixed model-tensor scale back to
                // the source image's aspect ratio instead of shrinking SR output to input size.
                val scaleX = outputWidth.toFloat() / inputWidth.toFloat()
                val scaleY = outputHeight.toFloat() / inputHeight.toFloat()
                val targetWidth = (bitmap.width * scaleX).toInt().coerceAtLeast(1)
                val targetHeight = (bitmap.height * scaleY).toInt().coerceAtLeast(1)
                if (produced.width == targetWidth && produced.height == targetHeight) produced
                else Bitmap.createScaledBitmap(produced, targetWidth, targetHeight, true).also { produced.recycle() }
            } else if (outputWidth == bitmap.width && outputHeight == bitmap.height) {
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
