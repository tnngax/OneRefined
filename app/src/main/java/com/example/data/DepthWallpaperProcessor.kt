package com.example.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Runs on-device ML Kit Subject Segmentation inside the OneRefined app process
 * (so SystemUI never needs Play Services ML Kit bindings or model metadata).
 */
internal object DepthWallpaperProcessor {
    private const val LOG_TAG = "DepthWallpaper"
    private const val INPUT_FILE_NAME = "depth_wallpaper_input.png"
    private const val OUTPUT_MASK_FILE_NAME = "depth_wallpaper_fg.png"
    private const val MAX_PROCESS_DIM = 1080
    private const val SEGMENT_TIMEOUT_SEC = 25L
    private const val MIN_SUBJECT_RATIO = 0.015f
    private const val MAX_SUBJECT_RATIO = 0.96f
    private const val ALPHA_LOW_THRESHOLD = 0.28f
    private const val ALPHA_HIGH_THRESHOLD = 0.72f

    fun inputFile(context: Context): File = File(context.cacheDir, INPUT_FILE_NAME)

    fun maskFile(context: Context): File = File(context.filesDir, OUTPUT_MASK_FILE_NAME)

    fun generateFromInputFile(context: Context): String {
        val srcFile = inputFile(context)
        if (!srcFile.exists() || srcFile.length() <= 0L) {
            return PrefsContract.DEPTH_STATUS_ERROR
        }

        val source = decodeScaledBitmap(srcFile) ?: return PrefsContract.DEPTH_STATUS_ERROR
        val segmenter = try {
            val options = SubjectSegmenterOptions.Builder()
                .enableForegroundConfidenceMask()
                .build()
            SubjectSegmentation.getClient(options)
        } catch (t: Throwable) {
            source.recycle()
            Log.e(LOG_TAG, "Failed creating SubjectSegmenter: ${t.message}")
            return PrefsContract.DEPTH_STATUS_ERROR
        }

        return try {
            val image = InputImage.fromBitmap(source, 0)
            val result = Tasks.await(segmenter.process(image), SEGMENT_TIMEOUT_SEC, TimeUnit.SECONDS)
            val maskBuffer = result.foregroundConfidenceMask
                ?: return PrefsContract.DEPTH_STATUS_NO_SUBJECT
            maskBuffer.rewind()

            val width = source.width
            val height = source.height
            val total = width * height
            if (maskBuffer.remaining() < total) {
                return PrefsContract.DEPTH_STATUS_ERROR
            }

            val pixels = IntArray(total)
            source.getPixels(pixels, 0, width, 0, 0, width, height)

            var subjectCount = 0
            val range = ALPHA_HIGH_THRESHOLD - ALPHA_LOW_THRESHOLD
            for (i in 0 until total) {
                val conf = maskBuffer.get()
                val alphaFactor = when {
                    conf <= ALPHA_LOW_THRESHOLD -> 0f
                    conf >= ALPHA_HIGH_THRESHOLD -> 1f
                    else -> {
                        // Smoothstep feathering for crisp hair/shoulder edges without halos.
                        val t = (conf - ALPHA_LOW_THRESHOLD) / range
                        t * t * (3f - 2f * t)
                    }
                }
                if (alphaFactor > 0.35f) subjectCount += 1
                val alpha = (alphaFactor * 255f).roundToInt().coerceIn(0, 255)
                val rgb = pixels[i] and 0x00FFFFFF
                pixels[i] = if (alpha == 0) Color.TRANSPARENT else (alpha shl 24) or rgb
            }

            val coverage = subjectCount.toFloat() / total.toFloat().coerceAtLeast(1f)
            if (coverage < MIN_SUBJECT_RATIO || coverage > MAX_SUBJECT_RATIO) {
                return PrefsContract.DEPTH_STATUS_NO_SUBJECT
            }

            val cutout = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                cutout.setPixels(pixels, 0, width, 0, 0, width, height)
                val outFile = maskFile(context)
                val tmpFile = File(context.filesDir, "$OUTPUT_MASK_FILE_NAME.tmp")
                tmpFile.outputStream().use { out ->
                    if (!cutout.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                        return PrefsContract.DEPTH_STATUS_ERROR
                    }
                    out.flush()
                }
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.copyTo(outFile, overwrite = true)
                    runCatching { tmpFile.delete() }
                }
            } finally {
                cutout.recycle()
            }

            PrefsContract.DEPTH_STATUS_OK
        } catch (t: Throwable) {
            Log.e(LOG_TAG, "Subject segmentation failed: ${t.javaClass.simpleName}: ${t.message}")
            PrefsContract.DEPTH_STATUS_ERROR
        } finally {
            runCatching { segmenter.close() }
            source.recycle()
            runCatching { srcFile.delete() }
        }
    }

    private fun decodeScaledBitmap(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val maxSrc = max(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (maxSrc / sample > MAX_PROCESS_DIM * 2) {
            sample *= 2
        }

        val decoded = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            },
        ) ?: return null

        val maxDec = max(decoded.width, decoded.height)
        if (maxDec <= MAX_PROCESS_DIM) return decoded

        val scale = MAX_PROCESS_DIM.toFloat() / maxDec.toFloat()
        val dstW = max(2, (decoded.width * scale).roundToInt())
        val dstH = max(2, (decoded.height * scale).roundToInt())
        val scaled = Bitmap.createScaledBitmap(decoded, dstW, dstH, true)
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }
}
