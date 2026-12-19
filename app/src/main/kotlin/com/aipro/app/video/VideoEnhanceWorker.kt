package com.aipro.app.video

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.aipro.ai.performance.PerformanceGovernor
import com.aipro.ai.backend.BackendProbe
import com.aipro.ai.model.ModelManager
import com.aipro.ai.pipeline.FrameInterpolationRunner
import com.aipro.ai.pipeline.VideoSuperResolutionRunner
import com.aipro.ai.pipeline.VideoDeblurRunner
import com.aipro.ai.pipeline.EnhancementPlan
import com.aipro.ai.scene.SceneAnalyzer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.aipro.camera.video.VideoJobStatus
import com.aipro.camera.video.VideoTone
import com.aipro.camera.video.VideoPostProcessor
import com.aipro.common.AiproLog
import com.aipro.common.ShootingPurpose
import com.aipro.storage.MediaStoreSink
import com.aipro.storage.VideoJobStore

/**
 * Runs a resumable video post-processing job off the UI thread (spec section 8).
 *
 * The job never touches the original recording: it reads the finished file from `Video/Original` and
 * writes `Video/Enhanced`. Under thermal/battery pressure the worker stops cooperatively and asks
 * WorkManager for a retry — the checkpoint in [VideoJobStore] means no frame is recomputed twice.
 */
class VideoEnhanceWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val jobId = inputData.getString(KEY_JOB_ID) ?: return Result.failure()
        val store = VideoJobStore(applicationContext)
        val job = store.load(jobId) ?: return Result.failure()
        if (job.status == VideoJobStatus.DONE) return Result.success()

        val governor = PerformanceGovernor(applicationContext)
        if (governor.level() == PerformanceGovernor.Level.PAUSED) {
            store.save(job.copy(status = VideoJobStatus.PAUSED, lastError = "발열/배터리 보호로 보류"))
            return Result.retry()
        }

        val sink = MediaStoreSink(applicationContext)
        val processingJob = if (job.aiAutoTone) {
            val autoTone = buildAiVideoTone(job)
            job.copy(tone = autoTone).also { store.save(it) }
        } else job
        val aiRunners = if (job.slowMotionSpeed < 0.999f || job.aiUpscale2x || job.aiDeblur) {
            withContext(Dispatchers.Default) {
                val models = ModelManager(applicationContext)
                val backend = BackendProbe.probe(applicationContext).selected
                val interpolation = if (job.slowMotionSpeed < 0.999f) {
                    FrameInterpolationRunner(
                        models = models,
                        backend = backend,
                        threads = governor.recommendedThreads(),
                    ).takeIf { it.isReady() }
                } else null
                val upscaler = if (job.aiUpscale2x) {
                    VideoSuperResolutionRunner(
                        models = models,
                        backend = backend,
                        threads = governor.recommendedThreads(),
                    ).takeIf { it.isReady() }
                } else null
                val deblurrer = if (job.aiDeblur) {
                    VideoDeblurRunner(
                        models = models,
                        backend = backend,
                        threads = governor.recommendedThreads(),
                    ).takeIf { it.isReady() }
                } else null
                Triple(interpolation, upscaler, deblurrer)
            }
        } else null
        val frameInterpolator: ((android.graphics.Bitmap, android.graphics.Bitmap, List<Float>) -> List<android.graphics.Bitmap>?)? =
            aiRunners?.first?.let { runner -> { previous, next, fractions ->
                runner.interpolateBatch(previous, next, fractions)
            } }
        val frameUpscaler: ((android.graphics.Bitmap) -> android.graphics.Bitmap?)? =
            aiRunners?.second?.let { runner -> { source -> runner.upscale(source) } }
        val frameDeblurrer: ((android.graphics.Bitmap) -> android.graphics.Bitmap?)? =
            aiRunners?.third?.let { runner -> { source -> runner.restore(source) } }
        val processor = VideoPostProcessor(
            context = applicationContext,
            frameInterpolator = frameInterpolator,
            frameUpscaler = frameUpscaler,
            frameDeblurrer = frameDeblurrer,
        )
        setProgress(workDataOf(KEY_PROGRESS to job.progress))

        val result = processor.process(
            job = processingJob,
            sink = sink,
            onCheckpoint = { updated ->
                store.save(updated)
                setProgress(
                    workDataOf(
                        KEY_PROGRESS to updated.progress,
                        KEY_SEGMENTS to updated.segmentsDone,
                        KEY_FRAMES to updated.framesDone,
                    ),
                )
            },
            shouldContinue = {
                !isStopped && governor.level() != PerformanceGovernor.Level.PAUSED
            },
        )

        val finished = store.load(jobId)
        AiproLog.i(TAG, "worker 종료: ${finished?.status} ${finished?.lastError ?: ""}")
        return when {
            result.isFailure -> Result.failure(workDataOf(KEY_ERROR to (result.exceptionOrNull()?.message ?: "unknown")))
            finished?.status == VideoJobStatus.PAUSED -> Result.retry()
            else -> Result.success(workDataOf(KEY_OUTPUT to (finished?.outputUri ?: "")))
        }
    }

    /** Extracts a representative frame and derives an automatic tone from scene analysis. */
    private suspend fun buildAiVideoTone(job: com.aipro.camera.video.VideoJob): VideoTone {
        val frame = withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(applicationContext, Uri.parse(job.sourceUri))
                retriever.getFrameAtTime(500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } catch (error: Throwable) {
                AiproLog.w(TAG, "AI 자동 색상용 대표 프레임 추출 실패", error)
                null
            } finally {
                runCatching { retriever.release() }
            }
        } ?: return VideoPostProcessor.toneFor(job.shootingPurpose, job.nightMode)

        return try {
            withContext(Dispatchers.Default) {
                val models = ModelManager(applicationContext)
                val analyzer = SceneAnalyzer(models)
                val analysis = analyzer.analyze(frame)
                val requested = runCatching { ShootingPurpose.valueOf(job.shootingPurpose) }
                    .getOrDefault(ShootingPurpose.AUTO)
                val purpose = if (requested == ShootingPurpose.AUTO) {
                    analyzer.purposeFor(analysis)
                } else requested
                val plan = EnhancementPlan.build(
                    analysis = analysis,
                    purpose = purpose,
                    nightEnabled = job.nightMode,
                    maxUpscale = 1,
                )
                val brightness = ((112.0 - analysis.meanLuma) / 255.0 * 0.16)
                    .toFloat()
                    .coerceIn(-0.10f, 0.10f)
                val tone = VideoTone(
                    contrast = plan.contrastBoost.toFloat(),
                    saturation = plan.saturation,
                    sharpen = plan.sharpenAmount,
                    brightness = brightness,
                    temperature = plan.temperature,
                    shadows = if (analysis.clippedShadows > 0.10) 0.18f else 0.04f,
                    highlights = if (analysis.clippedHighlights > 0.02) -0.18f else 0.02f,
                    gamma = if (analysis.night) 1.08f else 1.0f,
                )
                AiproLog.i(
                    TAG,
                    "AI auto video tone scene=${analysis.scene} method=${analysis.method} " +
                        "confidence=${analysis.confidence} purpose=$purpose",
                )
                tone
            }
        } catch (error: Throwable) {
            AiproLog.w(TAG, "AI 자동 색상 계산 실패 · 목적별 기본 톤 사용", error)
            VideoPostProcessor.toneFor(job.shootingPurpose, job.nightMode)
        } finally {
            frame.recycle()
        }
    }

    companion object {
        private const val TAG = "VideoEnhanceWorker"
        const val KEY_JOB_ID = "job_id"
        const val KEY_PROGRESS = "progress"
        const val KEY_SEGMENTS = "segments"
        const val KEY_FRAMES = "frames"
        const val KEY_OUTPUT = "output_uri"
        const val KEY_ERROR = "error"
    }
}
