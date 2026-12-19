package com.aipro.ai.pipeline

import android.graphics.Bitmap
import com.aipro.ai.backend.AccelerationBackend
import com.aipro.ai.inference.CompiledModelRunner
import com.aipro.ai.model.ModelManager
import com.aipro.ai.model.ModelTask
import com.aipro.common.AiproLog

/** Single-frame local AI super-resolution adapter for the offline video encoder. */
class VideoSuperResolutionRunner(
    private val models: ModelManager,
    private val backend: AccelerationBackend,
    private val threads: Int = 4,
) {
    fun isReady(): Boolean {
        val manifest = models.modelFor(ModelTask.SUPER_RESOLUTION) ?: return false
        if (manifest.inputShape.size < 4 || manifest.outputShape.size < 4) return false
        val inputNchw = manifest.inputShape[1] in 1..4 && manifest.inputShape[3] > 4
        val outputNchw = manifest.outputShape[1] in 1..4 && manifest.outputShape[3] > 4
        val inHeight = if (inputNchw) manifest.inputShape[2] else manifest.inputShape[1]
        val inWidth = if (inputNchw) manifest.inputShape[3] else manifest.inputShape[2]
        val outHeight = if (outputNchw) manifest.outputShape[2] else manifest.outputShape[1]
        val outWidth = if (outputNchw) manifest.outputShape[3] else manifest.outputShape[2]
        val outChannels = if (outputNchw) manifest.outputShape[1] else manifest.outputShape[3]
        return inWidth > 0 && inHeight > 0 &&
            outWidth >= inWidth * 2 && outHeight >= inHeight * 2 &&
            outChannels >= 3
    }

    /** Returns an exact 2x bitmap, resizing larger model outputs down to the requested 2x target. */
    fun upscale(source: Bitmap): Bitmap? {
        val manifest = models.modelFor(ModelTask.SUPER_RESOLUTION) ?: return null
        val file = models.fileFor(manifest)
        if (!file.isFile || !isReady()) return null
        val result = CompiledModelRunner.run(
            context = models.applicationContext(),
            file = file,
            manifest = manifest,
            bitmap = source,
            preferNpu = backend == AccelerationBackend.NPU_QNN,
            preferGpu = backend != AccelerationBackend.CPU_XNNPACK,
            threads = threads,
            maxOutputScale = 2,
        )?.bitmap ?: return null
        val targetWidth = source.width * 2
        val targetHeight = source.height * 2
        if (result.width == targetWidth && result.height == targetHeight) return result
        return runCatching {
            Bitmap.createScaledBitmap(result, targetWidth, targetHeight, true)
        }.onFailure {
            AiproLog.w("VideoSuperRes", "2x resize failed", it)
        }.getOrNull().also { if (it !== result) result.recycle() }
    }
}
