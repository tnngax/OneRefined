package com.example.hook

import android.annotation.SuppressLint
import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.system.Os
import android.system.OsConstants
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Provides a pre-blurred, downsampled lockscreen wallpaper snapshot for frosted-glass backdrops.
 *
 * Prefers live, accurately cropped/dark-mode-filtered snapshots captured from SystemUI's
 * verified KeyguardImageWallpaper cache via [SystemUiBlurHooks], and falls back to standard
 * Android WallpaperManager (FLAG_LOCK -> FLAG_SYSTEM -> static drawable) when unavailable.
 *
 * Blurring the full-screen snapshot once on a background thread avoids edge-clamp artifacts on
 * small widgets/shortcuts, eliminates per-frame blur cost, works on both hardware and software
 * canvases, and enables pixel-aligned RenderEffect glyph masking for the lockscreen clock.
 */
internal class WallpaperBlurProvider(
    private val preferSystemWallpaper: Boolean = false,
) {

    data class WallpaperSnapshot(
        val bitmap: Bitmap,
        val displayWidth: Int,
        val displayHeight: Int,
        val fromKeyguardWallpaper: Boolean = false,
        val isPreBlurred: Boolean = false,
        val wallpaperId: Int = -1,
        val dominantColor: Int = Color.TRANSPARENT,
    )

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LockBlur-Wallpaper").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()

    @Volatile
    private var cached: WallpaperSnapshot? = null

    @Volatile
    private var onSnapshotReadyListener: (() -> Unit)? = null

    @Volatile
    private var generation: Long = 0L

    @Volatile
    private var inFlightGeneration: Long = -1L

    @Volatile
    private var loggedFailure: Boolean = false

    @Volatile
    private var lastWallpaperIdCheckMs: Long = 0L

    fun setOnSnapshotReadyListener(listener: (() -> Unit)?) {
        onSnapshotReadyListener = listener
    }

    fun getCached(displayWidth: Int, displayHeight: Int): WallpaperSnapshot? {
        val current = synchronized(stateLock) { cached } ?: return null
        if (current.bitmap.isRecycled) return null
        if (current.displayWidth == displayWidth && current.displayHeight == displayHeight) {
            return current
        }
        if (current.fromKeyguardWallpaper && displayWidth > 0 && displayHeight > 0 &&
            current.displayWidth > 0 && current.displayHeight > 0
        ) {
            val sameOrientation =
                (current.displayWidth > current.displayHeight) == (displayWidth > displayHeight)
            if (sameOrientation) {
                return current
            }
        }
        return null
    }

    fun updateLiveSnapshot(snapshot: WallpaperSnapshot) {
        val targetGen = synchronized(stateLock) {
            generation += 1L
            cached = snapshot
            inFlightGeneration = -1L
            loggedFailure = false
            generation
        }
        if (snapshot.isPreBlurred) return

        executor.execute {
            val blurred = runCatching { createBlurredBitmap(snapshot.bitmap) }.getOrNull()
                ?: return@execute
            val dominant = runCatching { extractDominantColor(blurred) }.getOrDefault(Color.TRANSPARENT)
            val readySnapshot = snapshot.copy(
                bitmap = blurred,
                isPreBlurred = true,
                dominantColor = dominant,
            )
            val published = synchronized(stateLock) {
                if (generation == targetGen) {
                    cached = readySnapshot
                    true
                } else {
                    false
                }
            }
            if (published) {
                mainHandler.post { onSnapshotReadyListener?.invoke() }
            }
        }
    }

    fun clearLiveSnapshot(): Boolean {
        return synchronized(stateLock) {
            if (cached?.fromKeyguardWallpaper == true) {
                cached = null
                generation += 1L
                true
            } else {
                false
            }
        }
    }

    fun invalidate() {
        synchronized(stateLock) {
            generation += 1L
            cached = null
            inFlightGeneration = -1L
            loggedFailure = false
            lastWallpaperIdCheckMs = 0L
        }
    }

    private val wallpaperIdCheckInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Checks WallpaperManager's monotonically increasing wallpaper ID (throttled unless [force])
     * asynchronously on the background executor so Drawable.draw() never performs synchronous
     * Binder IPC on the UI thread. Invalidates the cached snapshot and notifies listeners if the
     * wallpaper changed while a broadcast was delayed, coalesced, or dropped by the OS.
     */
    fun refreshIfWallpaperChanged(context: Context, force: Boolean = false): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        if (!force && now - lastWallpaperIdCheckMs < WALLPAPER_ID_CHECK_INTERVAL_MS) {
            return false
        }
        val current = synchronized(stateLock) { cached } ?: return false
        if (current.fromKeyguardWallpaper || current.wallpaperId <= 0) return false
        if (!wallpaperIdCheckInFlight.compareAndSet(false, true)) return false
        lastWallpaperIdCheckMs = now
        val appContext = context.applicationContext ?: context
        val cachedId = current.wallpaperId

        executor.execute {
            try {
                val activeId = readCurrentWallpaperId(appContext)
                if (activeId > 0 && activeId != cachedId) {
                    val stillMatches = synchronized(stateLock) {
                        val live = cached
                        live != null && !live.fromKeyguardWallpaper && live.wallpaperId == cachedId
                    }
                    if (stillMatches) {
                        invalidate()
                        mainHandler.post { onSnapshotReadyListener?.invoke() }
                    }
                }
            } finally {
                wallpaperIdCheckInFlight.set(false)
            }
        }
        return false
    }

    private fun readCurrentWallpaperId(context: Context): Int {
        return runCatching {
            val manager = WallpaperManager.getInstance(context) ?: return@runCatching -1
            val primaryFlag = if (preferSystemWallpaper) {
                WallpaperManager.FLAG_SYSTEM
            } else {
                WallpaperManager.FLAG_LOCK
            }
            val primaryId = manager.getWallpaperId(primaryFlag)
            if (primaryId > 0) return@runCatching primaryId
            val fallbackFlag = if (preferSystemWallpaper) {
                WallpaperManager.FLAG_LOCK
            } else {
                WallpaperManager.FLAG_SYSTEM
            }
            manager.getWallpaperId(fallbackFlag)
        }.getOrDefault(-1)
    }

    fun loadAsync(
        context: Context,
        displayWidth: Int,
        displayHeight: Int,
        onComplete: (WallpaperSnapshot?) -> Unit,
    ) {
        if (displayWidth <= 0 || displayHeight <= 0) {
            onComplete(null)
            return
        }
        val existing = getCached(displayWidth, displayHeight)
        if (existing != null) {
            onComplete(existing)
            return
        }

        val currentGen = synchronized(stateLock) {
            val gen = generation
            if (inFlightGeneration == gen) return
            inFlightGeneration = gen
            gen
        }

        val appContext = context.applicationContext ?: context
        executor.execute {
            val decodedWallpaperId = readCurrentWallpaperId(appContext)
            val rawBitmap = decodeDownsampledWallpaper(appContext, displayWidth, displayHeight)
            val snapshot = if (rawBitmap != null) {
                val blurred = runCatching { createBlurredBitmap(rawBitmap) }.getOrNull()
                if (blurred != null) {
                    val dominant = runCatching { extractDominantColor(blurred) }.getOrDefault(Color.TRANSPARENT)
                    if (blurred !== rawBitmap) rawBitmap.recycle()
                    WallpaperSnapshot(
                        bitmap = blurred,
                        displayWidth = displayWidth,
                        displayHeight = displayHeight,
                        fromKeyguardWallpaper = false,
                        isPreBlurred = true,
                        wallpaperId = decodedWallpaperId,
                        dominantColor = dominant,
                    )
                } else {
                    val dominant = runCatching { extractDominantColor(rawBitmap) }.getOrDefault(Color.TRANSPARENT)
                    WallpaperSnapshot(
                        bitmap = rawBitmap,
                        displayWidth = displayWidth,
                        displayHeight = displayHeight,
                        fromKeyguardWallpaper = false,
                        isPreBlurred = false,
                        wallpaperId = decodedWallpaperId,
                        dominantColor = dominant,
                    )
                }
            } else {
                null
            }
            val shouldPublish = synchronized(stateLock) {
                if (generation == currentGen) {
                    cached = snapshot
                    inFlightGeneration = -1L
                    true
                } else {
                    false
                }
            }
            if (shouldPublish) {
                mainHandler.post {
                    onComplete(snapshot)
                    if (snapshot != null) {
                        onSnapshotReadyListener?.invoke()
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun decodeDownsampledWallpaper(
        context: Context,
        displayWidth: Int,
        displayHeight: Int,
    ): Bitmap? {
        val targetW = max(180, displayWidth / DOWNSAMPLE_DIVISOR)
        val targetH = max(180, displayHeight / DOWNSAMPLE_DIVISOR)
        val manager = runCatching { WallpaperManager.getInstance(context) }.getOrNull()
            ?: return null

        val flagsToTry = if (preferSystemWallpaper) {
            intArrayOf(WallpaperManager.FLAG_SYSTEM, WallpaperManager.FLAG_LOCK)
        } else {
            intArrayOf(WallpaperManager.FLAG_LOCK, WallpaperManager.FLAG_SYSTEM)
        }
        for (flag in flagsToTry) {
            val decoded = try {
                decodeFlag(manager, flag, targetW, targetH)
            } catch (t: Throwable) {
                if (!loggedFailure) {
                    loggedFailure = true
                    XposedBridge.log("$LOG_TAG: WallpaperManager flag=$flag unavailable: ${t.javaClass.simpleName}: ${t.message}")
                }
                null
            }
            if (decoded != null) return decoded
        }

        return decodeStaticDrawableFallback(manager, targetW, targetH)
    }

    @SuppressLint("MissingPermission")
    private fun decodeStaticDrawableFallback(
        manager: WallpaperManager,
        targetW: Int,
        targetH: Int,
    ): Bitmap? {
        return runCatching {
            if (manager.wallpaperInfo != null) return null
            val drawable = manager.peekDrawable() ?: manager.drawable ?: return null
            val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            canvas.drawColor(Color.BLACK)
            val prevBounds = Rect(drawable.bounds)
            val iw = drawable.intrinsicWidth
            val ih = drawable.intrinsicHeight
            if (iw > 0 && ih > 0) {
                val cropMatrix = android.graphics.Matrix()
                if (BackdropGeometry.computeCenterCropMatrix(iw, ih, targetW, targetH, 0f, 0f, cropMatrix)) {
                    canvas.save()
                    canvas.concat(cropMatrix)
                    drawable.setBounds(0, 0, iw, ih)
                    drawable.draw(canvas)
                    canvas.restore()
                } else {
                    drawable.setBounds(0, 0, targetW, targetH)
                    drawable.draw(canvas)
                }
            } else {
                drawable.setBounds(0, 0, targetW, targetH)
                drawable.draw(canvas)
            }
            drawable.bounds = prevBounds
            out
        }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun decodeFlag(
        manager: WallpaperManager,
        flag: Int,
        reqWidth: Int,
        reqHeight: Int,
    ): Bitmap? {
        val pfd = manager.getWallpaperFile(flag) ?: return null
        return pfd.use { descriptor ->
            val fd = descriptor.fileDescriptor
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFileDescriptor(fd, null, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val sampleSize = calculateInSampleSize(
                bounds.outWidth,
                bounds.outHeight,
                reqWidth,
                reqHeight,
            )
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            runCatching { Os.lseek(fd, 0L, OsConstants.SEEK_SET) }
            BitmapFactory.decodeFileDescriptor(fd, null, decodeOpts)
        }
    }

    private fun calculateInSampleSize(
        width: Int,
        height: Int,
        reqWidth: Int,
        reqHeight: Int,
    ): Int {
        var inSampleSize = 1
        if (height > reqHeight || width > reqWidth) {
            val halfHeight = height / 2
            val halfWidth = width / 2
            while (
                halfHeight / inSampleSize >= reqHeight &&
                halfWidth / inSampleSize >= reqWidth
            ) {
                inSampleSize *= 2
            }
        }
        return max(1, min(inSampleSize, 16))
    }

    private fun createBlurredBitmap(source: Bitmap): Bitmap? {
        if (source.isRecycled) return null
        val srcW = source.width
        val srcH = source.height
        if (srcW < 2 || srcH < 2) return null

        val maxDim = max(srcW, srcH)
        val scale = if (maxDim > MAX_BLUR_DIM) MAX_BLUR_DIM.toFloat() / maxDim.toFloat() else 1f
        val w = max(2, (srcW * scale).roundToInt())
        val h = max(2, (srcH * scale).roundToInt())

        val readableSource = if (source.config == Bitmap.Config.HARDWARE) {
            try {
                source.copy(Bitmap.Config.ARGB_8888, false)
            } catch (_: Throwable) {
                null
            } ?: return null
        } else {
            source
        }

        val work = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            if (readableSource !== source) readableSource.recycle()
            return null
        }

        try {
            val canvas = Canvas(work)
            canvas.drawColor(Color.BLACK)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                val cm = ColorMatrix().apply { setSaturation(VIBRANCY_SATURATION) }
                colorFilter = ColorMatrixColorFilter(cm)
            }
            if (readableSource.isRecycled) {
                work.recycle()
                return null
            }
            val srcRect = Rect(0, 0, srcW, srcH)
            val dstRect = Rect(0, 0, w, h)
            canvas.drawBitmap(readableSource, srcRect, dstRect, paint)
            if (readableSource !== source) {
                readableSource.recycle()
            }

            val radius = (min(w, h) * BLUR_RADIUS_RATIO).roundToInt()
                .coerceIn(MIN_BLUR_RADIUS_PX, MAX_BLUR_RADIUS_PX)
            val count = w * h
            val bufA = IntArray(count)
            val bufB = IntArray(count)
            work.getPixels(bufA, 0, w, 0, 0, w, h)
            repeat(BLUR_PASSES) {
                boxBlurHorizontal(bufA, bufB, w, h, radius)
                boxBlurVertical(bufB, bufA, w, h, radius)
            }
            work.setPixels(bufA, 0, w, 0, 0, w, h)
            return work
        } catch (t: Throwable) {
            work.recycle()
            throw t
        }
    }

    private fun boxBlurHorizontal(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val div = r * 2 + 1
        val half = div ushr 1
        val lastX = w - 1
        for (y in 0 until h) {
            val row = y * w
            var sumR = 0
            var sumG = 0
            var sumB = 0
            for (i in -r..r) {
                val cx = i.coerceIn(0, lastX)
                val px = src[row + cx]
                sumR += (px ushr 16) and 0xFF
                sumG += (px ushr 8) and 0xFF
                sumB += px and 0xFF
            }
            for (x in 0 until w) {
                dst[row + x] = (0xFF shl 24) or
                    (((sumR + half) / div) shl 16) or
                    (((sumG + half) / div) shl 8) or
                    ((sumB + half) / div)
                val outX = (x - r).coerceIn(0, lastX)
                val inX = (x + r + 1).coerceIn(0, lastX)
                val pOut = src[row + outX]
                val pIn = src[row + inX]
                sumR += ((pIn ushr 16) and 0xFF) - ((pOut ushr 16) and 0xFF)
                sumG += ((pIn ushr 8) and 0xFF) - ((pOut ushr 8) and 0xFF)
                sumB += (pIn and 0xFF) - (pOut and 0xFF)
            }
        }
    }

    private fun boxBlurVertical(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val div = r * 2 + 1
        val half = div ushr 1
        val lastY = h - 1
        for (x in 0 until w) {
            var sumR = 0
            var sumG = 0
            var sumB = 0
            for (i in -r..r) {
                val cy = i.coerceIn(0, lastY)
                val px = src[cy * w + x]
                sumR += (px ushr 16) and 0xFF
                sumG += (px ushr 8) and 0xFF
                sumB += px and 0xFF
            }
            for (y in 0 until h) {
                dst[y * w + x] = (0xFF shl 24) or
                    (((sumR + half) / div) shl 16) or
                    (((sumG + half) / div) shl 8) or
                    ((sumB + half) / div)
                val outY = (y - r).coerceIn(0, lastY)
                val inY = (y + r + 1).coerceIn(0, lastY)
                val pOut = src[outY * w + x]
                val pIn = src[inY * w + x]
                sumR += ((pIn ushr 16) and 0xFF) - ((pOut ushr 16) and 0xFF)
                sumG += ((pIn ushr 8) and 0xFF) - ((pOut ushr 8) and 0xFF)
                sumB += (pIn and 0xFF) - (pOut and 0xFF)
            }
        }
    }

    companion object {
        private const val LOG_TAG = "LockBlur"
        private const val DOWNSAMPLE_DIVISOR = 2
        private const val MAX_BLUR_DIM = 480
        private const val BLUR_PASSES = 3
        private const val BLUR_RADIUS_RATIO = 0.055f
        private const val MIN_BLUR_RADIUS_PX = 7
        private const val MAX_BLUR_RADIUS_PX = 24
        private const val VIBRANCY_SATURATION = 1.25f
        private const val WALLPAPER_ID_CHECK_INTERVAL_MS = 1_000L

        /**
         * Samples a compact grid from [source] to find the wallpaper's dominant RGB color,
         * weighting chromatic mid-tone pixels above pure black/white borders so themed surfaces
         * feel true to the wallpaper.
         */
        fun extractDominantColor(source: Bitmap): Int {
            if (source.isRecycled || source.width <= 0 || source.height <= 0) {
                return Color.TRANSPARENT
            }
            if (source.config == Bitmap.Config.HARDWARE) {
                return Color.TRANSPARENT
            }
            val w = source.width
            val h = source.height
            val steps = 16
            val hsv = FloatArray(3)
            val hueBins = FloatArray(12)
            val binR = FloatArray(12)
            val binG = FloatArray(12)
            val binB = FloatArray(12)
            var totalR = 0f
            var totalG = 0f
            var totalB = 0f
            var totalW = 0f

            for (sy in 0 until steps) {
                val y = ((sy + 0.5f) * h / steps).toInt().coerceIn(0, h - 1)
                for (sx in 0 until steps) {
                    val x = ((sx + 0.5f) * w / steps).toInt().coerceIn(0, w - 1)
                    val px = source.getPixel(x, y)
                    val r = ((px ushr 16) and 0xFF).toFloat()
                    val g = ((px ushr 8) and 0xFF).toFloat()
                    val b = (px and 0xFF).toFloat()
                    Color.RGBToHSV(r.toInt(), g.toInt(), b.toInt(), hsv)
                    val sat = hsv[1]
                    val value = hsv[2]
                    val weight = 0.25f + (if (sat > 0.14f && value > 0.12f) sat * (1.1f - kotlin.math.abs(value - 0.55f)) * 2f else 0.1f)
                    totalR += r * weight
                    totalG += g * weight
                    totalB += b * weight
                    totalW += weight
                    if (sat >= 0.15f && value >= 0.12f) {
                        val bin = (hsv[0] / 30f).toInt().coerceIn(0, 11)
                        hueBins[bin] += weight
                        binR[bin] += r * weight
                        binG[bin] += g * weight
                        binB[bin] += b * weight
                    }
                }
            }
            if (totalW <= 0f) return Color.TRANSPARENT

            var bestBin = -1
            var bestScore = 0f
            for (i in 0 until 12) {
                if (hueBins[i] > bestScore) {
                    bestScore = hueBins[i]
                    bestBin = i
                }
            }
            val avgR: Float
            val avgG: Float
            val avgB: Float
            if (bestBin >= 0 && bestScore > totalW * 0.12f) {
                avgR = binR[bestBin] / bestScore
                avgG = binG[bestBin] / bestScore
                avgB = binB[bestBin] / bestScore
            } else {
                avgR = totalR / totalW
                avgG = totalG / totalW
                avgB = totalB / totalW
            }
            return Color.rgb(
                avgR.roundToInt().coerceIn(0, 255),
                avgG.roundToInt().coerceIn(0, 255),
                avgB.roundToInt().coerceIn(0, 255),
            )
        }
    }
}
