package com.aipro.ai.pipeline

import android.graphics.Bitmap
import com.aipro.ai.backend.AccelerationBackend
import com.aipro.ai.inference.CompiledModelRunner
import com.aipro.ai.model.ModelManager
import com.aipro.ai.model.ModelTask
import com.aipro.common.AiproLog
import kotlin.math.abs

/**
 * Local two-frame midpoint interpolator.
 *
 * Model contract: inputs [1,H,W,3] and [1,H,W,3] contain consecutive RGB frames; output
 * [1,H,W,3] is the temporal midpoint. Arbitrary time fractions are composed recursively from
 * midpoint predictions (e.g. 1/4 = midpoint(previous, midpoint(previous,next))).
 *
 * This is intentionally not a generic arbitrary Timestep model. Incompatible architectures are
 * rejected rather than fed tensors with invented semantics.
 */
class FrameInterpolationRunner(
    private val models: ModelManager,
    private val backend: AccelerationBackend,
    private val threads: Int = 4,
) {

    private fun isTimeStepModel(): Boolean {
        val manifest = models.modelFor(ModelTask.FRAME_INTERPOLATION) ?: return false
        val shapes = manifest.inputShapes
        if (shapes.size != 3 || manifest.outputShape.size != 4) return false
        val first = shapes[0]
        val second = shapes[1]
        val time = shapes[2]
        val output = manifest.outputShape
        return first.size == 4 && second.size == 4 &&
            first[0] == 1 && second[0] == 1 &&
            first[1] == 3 && second[1] == 3 &&
            first[2] > 0 && first[3] > 0 &&
            second[2] == first[2] && second[3] == first[3] &&
            time.fold(1L) { acc, dim -> acc * dim } == 1L &&
            output.size == 4 && output[0] == 1 &&
            output[1] == 3 && output[2] > 0 && output[3] > 0 &&
            manifest.dataType.uppercase().contains("FLOAT")
    }

    fun isReady(): Boolean {
        val manifest = models.modelFor(ModelTask.FRAME_INTERPOLATION) ?: return false
        if (isTimeStepModel()) return true
        if (manifest.inputShapes.size != 2 || manifest.outputShape.size < 4) return false
        val first = manifest.inputShapes[0]
        val second = manifest.inputShapes[1]
        return first.size >= 4 && second.size >= 4 &&
            first[3] == 3 && second[3] == 3 &&
            first[1] > 0 && first[2] > 0 &&
            second[1] > 0 && second[2] > 0 &&
            manifest.outputShape[3] >= 3
    }

    fun interpolate(previous: Bitmap, next: Bitmap, fraction: Float): Bitmap? =
        interpolateBatch(previous, next, listOf(fraction))?.firstOrNull()

    /**
     * Produces multiple requested temporal fractions while sharing midpoint predictions across
     * the subdivision tree. This avoids re-running the same midpoint inference for 0.1/0.2/0.3...
     */
    fun interpolateBatch(previous: Bitmap, next: Bitmap, fractions: List<Float>): List<Bitmap>? {
        if (!isReady()) return null
        if (fractions.isEmpty()) return emptyList()
        if (isTimeStepModel()) {
            val generated = mutableListOf<Bitmap>()
            for (fraction in fractions) {
                val frame = inferAtTime(previous, next, fraction)
                if (frame == null) {
                    generated.forEach { it.recycle() }
                    return null
                }
                generated += frame
            }
            return generated
        }
        val output = arrayOfNulls<Bitmap>(fractions.size)
        val pending = fractions.indices
            .filter { fractions[it] > 0.0001f && fractions[it] < 0.9999f }
        fractions.forEachIndexed { index, fraction ->
            when {
                fraction <= 0.0001f -> output[index] = previous.copy(Bitmap.Config.ARGB_8888, false)
                fraction >= 0.9999f -> output[index] = next.copy(Bitmap.Config.ARGB_8888, false)
            }
        }
        return try {
            subdivide(
                left = previous,
                right = next,
                leftTime = 0f,
                rightTime = 1f,
                targetIndices = pending,
                fractions = fractions,
                outputs = output,
                depth = 0,
            )
            output.map { it ?: error("중간 프레임 생성 결과가 비었습니다") }
        } catch (error: Throwable) {
            output.filterNotNull().forEach { it.recycle() }
            AiproLog.w("FrameInterpolator", "frame batch failed", error)
            null
        }
    }

    private fun subdivide(
        left: Bitmap,
        right: Bitmap,
        leftTime: Float,
        rightTime: Float,
        targetIndices: List<Int>,
        fractions: List<Float>,
        outputs: Array<Bitmap?>,
        depth: Int,
    ) {
        if (targetIndices.isEmpty()) return
        require(depth <= 8) { "보간 세분화 깊이 초과" }
        val midTime = (leftTime + rightTime) * 0.5f
        val midpoint = inferMidpoint(left, right)
            ?: error("AI midpoint 추론 실패 (depth=$depth)")
        try {
            val leftTargets = mutableListOf<Int>()
            val rightTargets = mutableListOf<Int>()
            for (index in targetIndices) {
                val target = fractions[index]
                when {
                    kotlin.math.abs(target - midTime) < 0.0001f ->
                        outputs[index] = midpoint.copy(Bitmap.Config.ARGB_8888, false)
                    target < midTime -> leftTargets += index
                    else -> rightTargets += index
                }
            }
            subdivide(left, midpoint, leftTime, midTime, leftTargets, fractions, outputs, depth + 1)
            subdivide(midpoint, right, midTime, rightTime, rightTargets, fractions, outputs, depth + 1)
        } finally {
            midpoint.recycle()
        }
    }

    private fun inferAtTime(previous: Bitmap, next: Bitmap, fraction: Float): Bitmap? {
        val manifest = models.modelFor(ModelTask.FRAME_INTERPOLATION) ?: return null
        val file = models.fileFor(manifest)
        if (!file.isFile) return null
        return CompiledModelRunner.run(
            context = models.applicationContext(),
            file = file,
            manifest = manifest,
            bitmap = previous,
            preferNpu = backend == AccelerationBackend.NPU_QNN,
            preferGpu = backend != AccelerationBackend.CPU_XNNPACK,
            threads = threads,
            secondFrameBitmap = next,
            timeFraction = fraction.coerceIn(0f, 1f),
        )?.bitmap.also { if (it == null) AiproLog.w("FrameInterpolator", "RIFE time-step inference failed at t=$fraction") }
    }

    private fun inferMidpoint(previous: Bitmap, next: Bitmap): Bitmap? {
        val manifest = models.modelFor(ModelTask.FRAME_INTERPOLATION) ?: return null
        val file = models.fileFor(manifest)
        if (!file.isFile) return null
        val npu = backend == AccelerationBackend.NPU_QNN
        return CompiledModelRunner.run(
            context = models.applicationContext(),
            file = file,
            manifest = manifest,
            bitmap = previous,
            preferNpu = npu,
            preferGpu = backend != AccelerationBackend.CPU_XNNPACK,
            threads = threads,
            secondFrameBitmap = next,
        )?.bitmap.also { result ->
            if (result == null) {
                AiproLog.w("FrameInterpolator", "midpoint inference failed: ${manifest.displayName}")
            }
        }
    }
}
