package com.example.hook

import android.annotation.SuppressLint
import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import com.example.data.PrefsContract
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Renders the segmented foreground subject cutout with exact One UI 6.1 Z-order:
 *   Wallpaper
 *     < Clock + Lock Screen complication widgets (`facewidget_clock_container`)
 *     < Segmented subject cutout (`depthView` inside `SecKeyguardStatusView`)
 *     < Music player (`keyguard_music_container`), notifications (`keyguard_icononly_container_view`
 *       & `NotificationsQuickSettingsContainer`), and left/right shortcuts (`KeyguardBottomArea`)
 *
 * Heavy ML Kit Subject Segmentation runs inside OneRefined via LockBlurPrefsProvider
 * so SystemUI never needs Play Services ML Kit bindings.
 */
internal class LockDepthWallpaperController(
    private val runOnMain: (() -> Unit) -> Unit,
) {
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LockBlur-Depth").apply { isDaemon = true }
    }
    private val generationCounter = AtomicLong(0L)
    private val maskLoadInFlight = AtomicBoolean(false)

    private val configUri: Uri = Uri.parse(PrefsContract.PREFS_PROVIDER_URI)
    private val inputUri: Uri = Uri.parse(PrefsContract.DEPTH_INPUT_URI)
    private val maskUri: Uri = Uri.parse(PrefsContract.DEPTH_MASK_URI)

    @Volatile
    private var depthEnabled: Boolean = PrefsContract.DEFAULT_DEPTH_WALLPAPER_ENABLED

    @Volatile
    private var maskBitmap: Bitmap? = null

    @Volatile
    private var maskMissingOrStale: Boolean = false

    @Volatile
    private var isProcessing: Boolean = false

    private var depthViewRef: WeakReference<ImageView>? = null
    private var lastHostRef: WeakReference<FrameLayout>? = null
    private var lastAppliedMaskRef: WeakReference<Bitmap>? = null
    private val savedSiblingTranslationZ = WeakHashMap<View, Float>()
    private val hostScreenLoc = IntArray(2)

    fun isEnabled(): Boolean = depthEnabled

    fun isProcessingNow(): Boolean = isProcessing

    fun setEnabledFlag(enabled: Boolean) {
        depthEnabled = enabled
        if (!enabled) {
            runOnMain { restoreSiblingTranslationZ() }
        }
    }

    fun clearCachedMask() {
        maskMissingOrStale = true
        val old = maskBitmap
        maskBitmap = null
        lastAppliedMaskRef = null
        runOnMain {
            depthViewRef?.get()?.let { iv ->
                iv.setImageBitmap(null)
                iv.visibility = View.GONE
            }
            restoreSiblingTranslationZ()
            if (old != null && !old.isRecycled) {
                old.recycle()
            }
        }
    }

    fun cancelProcessing() {
        if (!isProcessing) return
        generationCounter.incrementAndGet()
        isProcessing = false
    }

    fun generateAsync(
        context: Context,
        onComplete: (status: String) -> Unit,
    ) {
        val appContext = context.applicationContext ?: context
        val token = generationCounter.incrementAndGet()
        isProcessing = true

        worker.execute {
            val status = try {
                val (displayW, displayH) = BackdropGeometry.readDisplaySize(appContext)
                val cropped = captureCroppedWallpaper(appContext, displayW, displayH)
                if (cropped == null) {
                    PrefsContract.DEPTH_STATUS_ERROR
                } else {
                    try {
                        if (generationCounter.get() != token) {
                            return@execute
                        }
                        val outStream = appContext.contentResolver.openOutputStream(inputUri, "wt")
                        if (outStream == null) {
                            PrefsContract.DEPTH_STATUS_ERROR
                        } else {
                            val written = outStream.use { out ->
                                cropped.compress(Bitmap.CompressFormat.PNG, 95, out)
                            }
                            if (!written || generationCounter.get() != token) {
                                if (generationCounter.get() != token) return@execute
                                PrefsContract.DEPTH_STATUS_ERROR
                            } else {
                                val bundle = appContext.contentResolver.call(
                                    configUri,
                                    PrefsContract.METHOD_GENERATE_DEPTH,
                                    null,
                                    null,
                                )
                                bundle?.getString(PrefsContract.METHOD_RESULT_STATUS)
                                    ?: PrefsContract.DEPTH_STATUS_ERROR
                            }
                        }
                    } finally {
                        if (!cropped.isRecycled) cropped.recycle()
                    }
                }
            } catch (t: Throwable) {
                XposedBridge.log("$LOG_TAG: Depth generation failed: ${t.javaClass.simpleName}: ${t.message}")
                PrefsContract.DEPTH_STATUS_ERROR
            }

            if (generationCounter.get() != token) return@execute

            if (status == PrefsContract.DEPTH_STATUS_OK) {
                val loaded = loadMaskFromProvider(appContext)
                if (generationCounter.get() != token) {
                    loaded?.recycle()
                    return@execute
                }
                if (loaded != null) {
                    val prev = maskBitmap
                    maskBitmap = loaded
                    maskMissingOrStale = false
                    depthEnabled = true
                    isProcessing = false
                    runOnMain {
                        depthViewRef?.get()?.setImageBitmap(loaded)
                        if (prev != null && prev !== loaded && !prev.isRecycled) {
                            prev.recycle()
                        }
                        onComplete(PrefsContract.DEPTH_STATUS_OK)
                    }
                    return@execute
                }
            }

            isProcessing = false
            runOnMain {
                onComplete(if (status == PrefsContract.DEPTH_STATUS_OK) PrefsContract.DEPTH_STATUS_ERROR else status)
            }
        }
    }

    fun ensureMaskLoadedAsync(context: Context, onLoaded: () -> Unit) {
        if (!depthEnabled || maskBitmap != null || maskMissingOrStale) return
        if (!maskLoadInFlight.compareAndSet(false, true)) return
        val appContext = context.applicationContext ?: context
        worker.execute {
            try {
                val loaded = loadMaskFromProvider(appContext)
                if (loaded != null) {
                    maskBitmap = loaded
                    maskMissingOrStale = false
                    runOnMain {
                        depthViewRef?.get()?.setImageBitmap(loaded)
                        onLoaded()
                    }
                } else {
                    maskMissingOrStale = true
                }
            } finally {
                maskLoadInFlight.set(false)
            }
        }
    }

    fun syncOverlay(
        panelView: FrameLayout,
        clockView: View?,
        visible: Boolean,
        alpha: Float,
    ) {
        val bitmap = maskBitmap
        val shouldShow = depthEnabled && visible && bitmap != null && !bitmap.isRecycled && alpha > 0.01f
        if (!shouldShow) {
            depthViewRef?.get()?.let { iv ->
                if (iv.visibility != View.GONE) iv.visibility = View.GONE
            }
            restoreSiblingTranslationZ()
            if (depthEnabled && bitmap == null && !maskMissingOrStale) {
                ensureMaskLoadedAsync(panelView.context) {
                    syncOverlay(panelView, clockView, visible, alpha)
                }
            }
            return
        }

        val target = resolveInsertionTarget(panelView, clockView)
        val depthView = ensureDepthImageView(target.host, target.afterChild)
        if (depthView.drawable == null || lastAppliedMaskRef?.get() !== bitmap) {
            depthView.setImageBitmap(bitmap)
            lastAppliedMaskRef = WeakReference(bitmap)
        }
        alignDepthViewToScreen(target.host, depthView)
        enforceLayerOrder(target, depthView)
        if (depthView.visibility != View.VISIBLE) depthView.visibility = View.VISIBLE
        if (kotlin.math.abs(depthView.alpha - alpha) > 0.01f) {
            depthView.alpha = alpha.coerceIn(0f, 1f)
        }
    }

    private data class InsertionTarget(
        val host: FrameLayout,
        val afterChild: View?,
        val isInsideStatusView: Boolean,
    )

    /**
     * Prefers `SecKeyguardStatusView` right after `facewidget_clock_container` so the subject
     * cutout sits strictly ABOVE the clock + complication widgets and strictly BELOW the music
     * player (`keyguard_music_container`), notification icons, notification stack, and shortcuts.
     */
    private fun resolveInsertionTarget(panelView: FrameLayout, clockView: View?): InsertionTarget {
        if (clockView != null) {
            var child: View = clockView
            var parent = child.parent
            while (parent is View) {
                if (parent is FrameLayout && isSecKeyguardStatusView(parent)) {
                    val hostOk = parent.width <= 0 || parent.height <= 0 ||
                        (panelView.width <= 0 || parent.width >= (panelView.width * 0.9f).roundToInt()) &&
                        (panelView.height <= 0 || parent.height >= (panelView.height * 0.9f).roundToInt())
                    if (hostOk) {
                        return InsertionTarget(
                            host = parent,
                            afterChild = child,
                            isInsideStatusView = true,
                        )
                    }
                    break
                }
                if (parent === panelView) {
                    return InsertionTarget(
                        host = panelView,
                        afterChild = child,
                        isInsideStatusView = false,
                    )
                }
                child = parent
                parent = child.parent
            }
        }
        return InsertionTarget(
            host = panelView,
            afterChild = findDirectChildContaining(panelView, clockView),
            isInsideStatusView = false,
        )
    }

    private fun isSecKeyguardStatusView(view: View): Boolean {
        return view.javaClass.name == CLASS_SEC_KEYGUARD_STATUS_VIEW ||
            view.id == ID_SEC_KEYGUARD_STATUS_VIEW
    }

    private fun ensureDepthImageView(host: FrameLayout, afterChild: View?): ImageView {
        val existing = depthViewRef?.get()
        if (existing != null && existing.parent === host && lastHostRef?.get() === host) {
            return existing
        }
        if (existing != null) {
            (existing.parent as? ViewGroup)?.removeView(existing)
        }
        restoreSiblingTranslationZ()

        val iv = ImageView(host.context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            isClickable = false
            isFocusable = false
            isEnabled = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val afterIdx = if (afterChild != null) host.indexOfChild(afterChild) else -1
        val insertIndex = if (afterIdx >= 0) (afterIdx + 1).coerceAtMost(host.childCount) else 0
        if (insertIndex in 0..host.childCount) {
            host.addView(iv, insertIndex)
        } else {
            host.addView(iv)
        }
        depthViewRef = WeakReference(iv)
        lastHostRef = WeakReference(host)
        return iv
    }

    /**
     * Keeps the subject cutout aligned with the live Lock Screen wallpaper even if
     * `SecKeyguardStatusView` receives a small burn-in or transition shift.
     */
    private fun alignDepthViewToScreen(host: FrameLayout, depthView: ImageView) {
        host.getLocationOnScreen(hostScreenLoc)
        val offsetX = -hostScreenLoc[0].toFloat()
        val offsetY = -hostScreenLoc[1].toFloat()
        if (kotlin.math.abs(depthView.translationX - offsetX) > 0.5f) {
            depthView.translationX = offsetX
        }
        if (kotlin.math.abs(depthView.translationY - offsetY) > 0.5f) {
            depthView.translationY = offsetY
        }
    }

    private fun enforceLayerOrder(target: InsertionTarget, depthView: ImageView) {
        val host = target.host
        val afterChild = target.afterChild ?: return
        val afterIdx = host.indexOfChild(afterChild)
        val depthIdx = host.indexOfChild(depthView)

        if (afterIdx >= 0 && depthIdx >= 0 && depthIdx != afterIdx + 1) {
            val lp = depthView.layoutParams
            host.removeView(depthView)
            val safeIdx = (host.indexOfChild(afterChild) + 1).coerceIn(0, host.childCount)
            host.addView(depthView, safeIdx, lp)
        }

        val targetZ = afterChild.z + 0.5f
        if (kotlin.math.abs(depthView.z - targetZ) > 0.25f) {
            depthView.elevation = afterChild.elevation
            depthView.translationZ = (afterChild.translationZ + 0.5f).coerceAtMost(20f)
        }

        if (target.isInsideStatusView) {
            // Ensure music player (`keyguard_music_container`) and notification icon row
            // (`keyguard_icononly_container_view`) ALWAYS stay strictly ABOVE the subject cutout.
            val minAboveZ = depthView.z + 0.5f
            val updatedDepthIdx = host.indexOfChild(depthView)
            for (i in 0 until host.childCount) {
                val sibling = host.getChildAt(i) ?: continue
                if (sibling === depthView || sibling === afterChild) continue
                val shouldStayAbove = i > updatedDepthIdx ||
                    sibling.id == ID_MUSIC_CONTAINER ||
                    sibling.id == ID_ICON_ONLY_CONTAINER
                if (!shouldStayAbove) continue

                if (sibling.z < minAboveZ) {
                    if (!savedSiblingTranslationZ.containsKey(sibling)) {
                        savedSiblingTranslationZ[sibling] = sibling.translationZ
                    }
                    sibling.translationZ = (minAboveZ - sibling.elevation).coerceAtMost(40f)
                }
            }
        }
    }

    private fun restoreSiblingTranslationZ() {
        if (savedSiblingTranslationZ.isEmpty()) return
        val iterator = savedSiblingTranslationZ.entries.iterator()
        while (iterator.hasNext()) {
            val (view, origTz) = iterator.next()
            if (kotlin.math.abs(view.translationZ - origTz) > 0.05f) {
                view.translationZ = origTz
            }
            iterator.remove()
        }
    }

    private fun findDirectChildContaining(panelView: FrameLayout, view: View?): View? {
        var current = view ?: return null
        while (current.parent is View) {
            val parent = current.parent as View
            if (parent === panelView) return current
            current = parent
        }
        return null
    }

    private fun loadMaskFromProvider(context: Context): Bitmap? {
        return runCatching {
            context.contentResolver.openInputStream(maskUri)?.use { stream ->
                BitmapFactory.decodeStream(stream)
            }
        }.onFailure {
            XposedBridge.log("$LOG_TAG: Failed loading depth mask: ${it.message}")
        }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun captureCroppedWallpaper(context: Context, displayW: Int, displayH: Int): Bitmap? {
        val safeW = if (displayW > 0) displayW else 1080
        val safeH = if (displayH > 0) displayH else 2340
        val maxDim = max(safeW, safeH)
        val scale = if (maxDim > MAX_DEPTH_DIM) MAX_DEPTH_DIM.toFloat() / maxDim.toFloat() else 1f
        val targetW = max(360, (safeW * scale).roundToInt())
        val targetH = max(360, (safeH * scale).roundToInt())

        // 1. Live lock screen wallpaper bitmap from KeyguardWallpaperController (supports Multipack/DLS).
        val rawControllerBmp = KeyguardWallpaperHooks.readRawWallpaperBitmap()
        if (rawControllerBmp != null && !rawControllerBmp.isRecycled) {
            val cropped = centerCropToBitmap(rawControllerBmp, targetW, targetH)
            if (cropped != null) return cropped
        }

        // 2. Standard WallpaperManager FLAG_LOCK -> FLAG_SYSTEM -> peekDrawable().
        val manager = runCatching { WallpaperManager.getInstance(context) }.getOrNull() ?: return null
        for (flag in intArrayOf(WallpaperManager.FLAG_LOCK, WallpaperManager.FLAG_SYSTEM)) {
            val decoded = runCatching { decodeWallpaperFlag(manager, flag, targetW, targetH) }.getOrNull()
            if (decoded != null) {
                val cropped = centerCropToBitmap(decoded, targetW, targetH)
                if (cropped !== decoded) decoded.recycle()
                if (cropped != null) return cropped
            }
        }

        val fallback = runCatching {
            if (manager.wallpaperInfo != null) return@runCatching null
            val drawable = manager.peekDrawable() ?: manager.drawable ?: return@runCatching null
            val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            canvas.drawColor(Color.BLACK)
            val prevBounds = Rect(drawable.bounds)
            val iw = drawable.intrinsicWidth
            val ih = drawable.intrinsicHeight
            if (iw > 0 && ih > 0) {
                val m = Matrix()
                if (BackdropGeometry.computeCenterCropMatrix(iw, ih, targetW, targetH, 0f, 0f, m)) {
                    canvas.save()
                    canvas.concat(m)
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
        return fallback
    }

    @SuppressLint("MissingPermission")
    private fun decodeWallpaperFlag(
        manager: WallpaperManager,
        flag: Int,
        reqW: Int,
        reqH: Int,
    ): Bitmap? {
        val pfd = manager.getWallpaperFile(flag) ?: return null
        return pfd.use { descriptor ->
            val fd = descriptor.fileDescriptor
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFileDescriptor(fd, null, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            val maxSrc = max(bounds.outWidth, bounds.outHeight)
            val maxReq = max(reqW, reqH)
            while (maxSrc / sample > maxReq * 2) {
                sample *= 2
            }
            runCatching { Os.lseek(fd, 0L, OsConstants.SEEK_SET) }
            BitmapFactory.decodeFileDescriptor(
                fd,
                null,
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                },
            )
        }
    }

    private fun centerCropToBitmap(src: Bitmap, targetW: Int, targetH: Int): Bitmap? {
        var tempSw: Bitmap? = null
        return try {
            val readable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && src.config == Bitmap.Config.HARDWARE) {
                src.copy(Bitmap.Config.ARGB_8888, false).also { tempSw = it } ?: return null
            } else {
                src
            }
            val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val matrix = Matrix()
            val ok = BackdropGeometry.computeCenterCropMatrix(
                bitmapWidth = readable.width,
                bitmapHeight = readable.height,
                displayWidth = targetW,
                displayHeight = targetH,
                winX = 0f,
                winY = 0f,
                outMatrix = matrix,
            )
            if (!ok) {
                out.recycle()
                return null
            }
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            Canvas(out).drawBitmap(readable, matrix, paint)
            out
        } catch (_: Throwable) {
            null
        } finally {
            tempSw?.recycle()
        }
    }

    companion object {
        private const val LOG_TAG = "LockBlur"
        private const val MAX_DEPTH_DIM = 1080
        private const val CLASS_SEC_KEYGUARD_STATUS_VIEW = "com.samsung.android.app.facewidget.SecKeyguardStatusView"
        private const val ID_SEC_KEYGUARD_STATUS_VIEW = 0x7f0a033b
        private const val ID_MUSIC_CONTAINER = 0x7f0a033a
        private const val ID_ICON_ONLY_CONTAINER = 0x7f0a0339
    }
}
