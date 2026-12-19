package com.aipro.app.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageDecoder
import android.graphics.Rect
import androidx.exifinterface.media.ExifInterface
import android.net.Uri
import com.aipro.ai.pipeline.CaptureSource
import com.aipro.ai.pipeline.RegionCaptureSource
import com.aipro.ai.pipeline.RegionCaptureReader
import com.aipro.ai.pipeline.AiJobStore
import com.aipro.ai.pipeline.EnhancedDestination
import com.aipro.ai.pipeline.EnhancementResult
import com.aipro.camera.engine.CameraController
import com.aipro.common.AiproLog
import com.aipro.common.CaptureRecord
import com.aipro.common.ProcessingStatus
import com.aipro.storage.MediaStoreSink
import com.aipro.storage.SidecarStore
import kotlinx.serialization.json.Json

/**
 * Glue between :core:ai (which knows nothing about Android storage) and this app's MediaStore sink.
 * Decoding is bounds-aware so a 50 MP original never produces an unbounded allocation.
 */
class MediaStoreCaptureSource(private val context: Context) : CaptureSource, RegionCaptureSource {

    override fun openRegionReader(uri: String): RegionCaptureReader? {
        val descriptor = runCatching {
            context.contentResolver.openFileDescriptor(Uri.parse(uri), "r")
        }.getOrNull() ?: return null
        val decoder = runCatching {
            BitmapRegionDecoder.newInstance(descriptor.fileDescriptor, false)
        }.getOrNull()
        if (decoder == null) {
            runCatching { descriptor.close() }
            return null
        }
        return object : RegionCaptureReader {
            override val width: Int = decoder.width
            override val height: Int = decoder.height

            override fun decodeThumbnail(maxDimension: Int): Bitmap? = runCatching {
                var sampleSize = 1
                while (maxOf(width, height) / (sampleSize * 2) >= maxDimension.coerceAtLeast(128)) {
                    sampleSize *= 2
                }
                val options = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                decoder.decodeRegion(Rect(0, 0, width, height), options)
            }.onFailure { AiproLog.e("CaptureSource", "thumbnail decode failed for $uri", it) }.getOrNull()

            override fun decodeRegion(bounds: Rect): Bitmap? = runCatching {
                val safe = Rect(
                    bounds.left.coerceIn(0, width - 1),
                    bounds.top.coerceIn(0, height - 1),
                    bounds.right.coerceIn(1, width),
                    bounds.bottom.coerceIn(1, height),
                )
                if (safe.width() <= 0 || safe.height() <= 0) return null
                val options = BitmapFactory.Options().apply {
                    inSampleSize = 1
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                decoder.decodeRegion(safe, options)
            }.onFailure {
                AiproLog.e("CaptureSource", "region decode failed for $uri bounds=$bounds", it)
            }.getOrNull()

            override fun close() {
                runCatching { decoder.recycle() }
                runCatching { descriptor.close() }
            }
        }
    }

    override fun loadBitmap(uri: String, maxDimension: Int): Bitmap? = runCatching {
        val parsed = Uri.parse(uri)
        val mimeType = context.contentResolver.getType(parsed).orEmpty()
        if (mimeType.contains("heic", ignoreCase = true) || mimeType.contains("heif", ignoreCase = true)) {
            val source = ImageDecoder.createSource(context.contentResolver, parsed)
            return@runCatching ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                var sampleSize = 1
                val sourceMax = maxOf(info.size.width, info.size.height)
                while (sourceMax / (sampleSize * 2) >= maxDimension.coerceAtLeast(128)) {
                    sampleSize *= 2
                }
                decoder.setTargetSampleSize(sampleSize)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = true
            }.let { decoded ->
                if (maxOf(decoded.width, decoded.height) <= maxDimension) decoded
                else {
                    val scale = maxDimension.toFloat() / maxOf(decoded.width, decoded.height)
                    Bitmap.createScaledBitmap(
                        decoded,
                        (decoded.width * scale).toInt().coerceAtLeast(1),
                        (decoded.height * scale).toInt().coerceAtLeast(1),
                        true,
                    ).also { scaled -> if (scaled !== decoded) decoded.recycle() }
                }
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(parsed)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sampleSize = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sampleSize * 2) >= maxDimension) sampleSize *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = context.contentResolver.openInputStream(parsed)
            ?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        if (maxOf(decoded.width, decoded.height) <= maxDimension) return decoded
        val scale = maxDimension.toFloat() / maxOf(decoded.width, decoded.height)
        val scaled = Bitmap.createScaledBitmap(
            decoded,
            (decoded.width * scale).toInt().coerceAtLeast(1),
            (decoded.height * scale).toInt().coerceAtLeast(1),
            true,
        )
        if (scaled !== decoded) decoded.recycle()
        scaled
    }.onFailure { AiproLog.e("CaptureSource", "decode failed for $uri", it) }.getOrNull()
}

class MediaStoreEnhancedDestination(
    private val sink: MediaStoreSink,
    private val context: Context,
) : EnhancedDestination {

    override fun saveEnhanced(bitmap: Bitmap, record: CaptureRecord, result: EnhancementResult): String? = runCatching {
        val sourceMime = context.contentResolver.getType(Uri.parse(record.originalUri)).orEmpty()
        // ImageDecoder applies HEIF container orientation to the decoded bitmap. JPEG BitmapFactory
        // decoding above does not, so only JPEG sources need their original orientation tag copied.
        val sourceOrientation = if (
            sourceMime.contains("heic", ignoreCase = true) || sourceMime.contains("heif", ignoreCase = true)
        ) null else runCatching {
            context.contentResolver.openInputStream(Uri.parse(record.originalUri))?.use { input ->
                ExifInterface(input).getAttribute(ExifInterface.TAG_ORIENTATION)
            }
        }.getOrNull()
        val target = sink.createImageTarget("image/jpeg", CameraController.ENHANCED_IMAGE_DIR, "jpg")
        try {
            target.outputStream.use { stream ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 97, stream)) error("JPEG 압축 실패")
            }
            target.close()
        } catch (error: Throwable) {
            runCatching { target.close() }
            runCatching { sink.delete(target.uri) }
            throw error
        }
        // JPEG BitmapFactory/region decode keeps sensor pixel coordinates. Copy its orientation
        // tag instead of rotating a large output bitmap. HEIF ImageDecoder output is already oriented.
        sourceOrientation?.let { orientation ->
            runCatching {
                context.contentResolver.openFileDescriptor(Uri.parse(target.uri), "rw")?.use { descriptor ->
                    val exif = ExifInterface(descriptor.fileDescriptor)
                    exif.setAttribute(ExifInterface.TAG_ORIENTATION, orientation)
                    exif.saveAttributes()
                } ?: error("보정본 EXIF 파일을 다시 열 수 없습니다")
            }.onFailure { AiproLog.w("Destination", "orientation metadata copy failed", it) }
        }
        AiproLog.i("Destination", "enhanced saved: ${target.uri} (${result.steps.size} steps)")
        target.uri
    }.onFailure { AiproLog.e("Destination", "enhanced save failed", it) }.getOrNull()
}

/** Job persistence backed by the existing sidecar index, so nothing new has to be invented. */
class SidecarJobStore(private val sidecar: SidecarStore) : AiJobStore {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    override fun pending(): List<CaptureRecord> = sidecar.list(limit = 500).filter {
        it.processingStatus == ProcessingStatus.QUEUED.name ||
            it.processingStatus == ProcessingStatus.PROCESSING.name ||
            it.processingStatus == ProcessingStatus.FAILED.name
    }

    override fun save(record: CaptureRecord) {
        sidecar.save(record)
    }
}
