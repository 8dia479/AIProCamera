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

    fun isReady(): Boolean {
        val manifest = models.modelFor(ModelTask.FRAME_INTERPOLATION) ?: return false
        if (manifest.inputShapes.size != 2 || manifest.outputShape.size < 4) return false
        val first = manifest.inputShapes[0]
        val second = manifest.inputShapes[1]
        return first.size >= 4 && second.size >= 4 &&
            first[3] == 3 && second[3] == 3 &&
            first[1] > 0 && first[2] > 0 &&
            second[1] > 0 && second[2] > 0 &&
            manifest.outputShape[3] >= 3
    }

    fun interpolate(previous: Bitmap, next: Bitmap, fraction: Float): Bitmap? {
        if (fraction <= 0.0001f) return previous.copy(Bitmap.Config.ARGB_8888, false)
        if (fraction >= 0.9999f) return next.copy(Bitmap.Config.ARGB_8888, false)
        if (!isReady()) return null
        return interpolateRecursive(previous, next, fraction.coerceIn(0f, 1f), depth = 0)
    }

    private fun interpolateRecursive(
        previous: Bitmap,
        next: Bitmap,
        fraction: Float,
        depth: Int,
    ): Bitmap? {
        if (depth > 5) return null
        val midpoint = inferMidpoint(previous, next) ?: return null
        return try {
            when {
                abs(fraction - 0.5f) < 0.0001f -> midpoint.copy(Bitmap.Config.ARGB_8888, false)
                fraction < 0.5f -> interpolateRecursive(previous, midpoint, fraction * 2f, depth + 1)
                else -> interpolateRecursive(midpoint, next, (fraction - 0.5f) * 2f, depth + 1)
            }
        } finally {
            midpoint.recycle()
        }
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
