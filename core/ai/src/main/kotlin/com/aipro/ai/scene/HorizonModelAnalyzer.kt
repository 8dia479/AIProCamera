package com.aipro.ai.scene

import com.aipro.ai.inference.InterpreterFactory
import com.aipro.ai.inference.LiteRtInterpreter
import com.aipro.ai.model.ModelManager
import com.aipro.ai.model.ModelTask
import com.aipro.common.AiproLog
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Optional neural horizon estimator.
 *
 * Model contract: one FLOAT32 NHWC tensor [1,H,W,1] containing normalized luma [0,1];
 * one FLOAT32 output tensor with exactly two values [imageAngleDegreesClockwiseYDown, confidence].
 * The model is user-installed under HORIZON_ESTIMATION. This class never labels the
 * classical Sobel estimator as AI and returns null when no compatible neural model exists.
 */
class HorizonModelAnalyzer(private val models: ModelManager) : Closeable {
    data class Estimate(
        val angleDegrees: Float,
        val confidence: Float,
        val timestampNanos: Long,
    ) {
        val isUsable: Boolean get() = angleDegrees.isFinite() && confidence.isFinite() &&
            confidence >= MIN_CONFIDENCE && kotlin.math.abs(angleDegrees) <= MAX_ANGLE_DEGREES
    }

    private var cachedPath: String? = null
    private var cachedModified: Long = -1L
    private var interpreter: LiteRtInterpreter? = null
    // Keep the direct model buffer alive for the lifetime of the native LiteRT interpreter.
    private var cachedModelBuffer: ByteBuffer? = null

    @Synchronized
    fun analyze(
        luma: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        timestampNanos: Long,
    ): Estimate? = runCatching {
        require(width >= 16 && height >= 16 && rowStride > 0 && pixelStride > 0)
        val manifest = models.modelFor(ModelTask.HORIZON_ESTIMATION) ?: return null
        val file = models.fileFor(manifest)
        require(file.isFile) { "AI 수평선 모델 파일이 없습니다" }
        val engine = load(file)
        val shape = engine.inputShape
        require(shape.size == 4 && shape[0] == 1 && shape[3] == 1) {
            "AI 수평선 입력은 FLOAT32 NHWC [1,H,W,1] 이어야 합니다"
        }
        require(engine.inputDataType.contains("FLOAT", ignoreCase = true)) {
            "AI 수평선 입력 자료형은 FLOAT32만 지원합니다"
        }
        require(engine.outputDataType.contains("FLOAT", ignoreCase = true) &&
            engine.outputShape.fold(1L) { a, b -> a * b } == 2L) {
            "AI 수평선 출력은 FLOAT32 [angleDegrees, confidence] 2개 값이어야 합니다"
        }
        val targetHeight = shape[1]
        val targetWidth = shape[2]
        require(targetWidth > 0 && targetHeight > 0)
        val input = ByteBuffer.allocateDirect(targetWidth * targetHeight * 4)
            .order(ByteOrder.nativeOrder())
        for (y in 0 until targetHeight) {
            val sourceY = ((y + 0.5f) * height / targetHeight).toInt().coerceIn(0, height - 1)
            for (x in 0 until targetWidth) {
                val sourceX = ((x + 0.5f) * width / targetWidth).toInt().coerceIn(0, width - 1)
                val index = sourceY * rowStride + sourceX * pixelStride
                val value = if (index in luma.indices) luma[index].toInt() and 0xFF else 0
                input.putFloat(value / 255f)
            }
        }
        input.rewind()
        val output = FloatArray(2)
        engine.runRaw(arrayOf<Any>(input), arrayOf<Any>(output))
        val angle = output[0]
        val confidence = output[1].coerceIn(0f, 1f)
        if (!angle.isFinite() || !confidence.isFinite()) return null
        Estimate(angle, confidence, timestampNanos)
    }.onFailure { AiproLog.w(TAG, "AI 수평선 추론 실패", it) }.getOrNull()

    private fun load(file: File): LiteRtInterpreter {
        val modified = file.lastModified()
        if (cachedPath == file.absolutePath && cachedModified == modified) {
            interpreter?.let { return it }
        }
        closeInterpreter()
        val bytes = file.inputStream().use { it.readBytes() }
        val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
            .apply { put(bytes); rewind() }
        return InterpreterFactory.create(buffer, threads = 1).also {
            cachedModelBuffer = buffer
            cachedPath = file.absolutePath
            cachedModified = modified
            interpreter = it
        }
    }

    private fun closeInterpreter() {
        interpreter?.close()
        interpreter = null
        cachedModelBuffer = null
        cachedPath = null
        cachedModified = -1L
    }

    @Synchronized
    override fun close() = closeInterpreter()

    private companion object {
        const val TAG = "HorizonAI"
        const val MIN_CONFIDENCE = 0.70f
        const val MAX_ANGLE_DEGREES = 15f
    }
}
