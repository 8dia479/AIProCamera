package com.aipro.ai.pipeline

import android.graphics.Bitmap
import com.aipro.ai.backend.AccelerationBackend
import com.aipro.ai.inference.CompiledModelRunner
import com.aipro.ai.model.ModelManager
import com.aipro.ai.model.ModelTask
import com.aipro.common.AiproLog

/** Per-frame local DEBLUR inference adapter for offline video restoration. */
class VideoDeblurRunner(
    private val models: ModelManager,
    private val backend: AccelerationBackend,
    private val threads: Int = 4,
) {
    fun isReady(): Boolean {
        val manifest = models.modelFor(ModelTask.DEBLUR) ?: return false
        return manifest.inputShape.size >= 4 &&
            manifest.outputShape.size >= 4 &&
            manifest.inputShape[1] > 0 &&
            manifest.inputShape[2] > 0 &&
            manifest.inputShape[3] in 3..4 &&
            manifest.outputShape[1] > 0 &&
            manifest.outputShape[2] > 0 &&
            manifest.outputShape[3] >= 3
    }

    /** Returns a restored frame at the original decoded frame dimensions. */
    fun restore(source: Bitmap): Bitmap? {
        val manifest = models.modelFor(ModelTask.DEBLUR) ?: return null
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
        )?.bitmap
        if (result == null) {
            AiproLog.w("VideoDeblur", "DEBLUR frame inference failed: ${manifest.displayName}")
        }
        return result
    }
}
