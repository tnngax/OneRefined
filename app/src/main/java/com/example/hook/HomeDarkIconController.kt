package com.example.hook

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.AnimatedVectorDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.graphics.drawable.VectorDrawable
import android.util.LruCache
import android.view.View
import com.example.data.PrefsContract
import java.util.WeakHashMap
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Converts One UI Home app icons (`com.honeyspace.ui.common.iconview.IconView`) into an iOS 18
 * dark-mode aesthetic using `#151515` as the dark background plate while preserving One UI's exact
 * icon shape mask (squircle, circle, or Theme Park custom shapes).
 *
 * Skips [com.honeyspace.ui.common.iconview.FolderIconView] and transparent placeholder drawables.
 */
internal class HomeDarkIconController {

    @Volatile
    private var enabled: Boolean = PrefsContract.DEFAULT_HOME_DARK_ICONS_ENABLED

    @Volatile
    private var folderIconViewClassRef: Class<*>? = null

    private val cacheLock = Any()
    private val rawIcons = WeakHashMap<View, Drawable>()
    private val viewCache = WeakHashMap<View, CachedEntry>()
    private val externalViewCache = WeakHashMap<View, CachedEntry>()
    private val bitmapCache = LruCache<Int, Bitmap>(MAX_CACHED_BITMAPS)
    private val skippedBitmapKeys = LruCache<Int, Boolean>(MAX_CACHED_BITMAPS)

    private class CachedEntry(
        val raw: Drawable,
        val dark: DarkIconBitmapDrawable?,
    )

    private class DarkIconBitmapDrawable(
        resources: Resources,
        bitmap: Bitmap,
    ) : BitmapDrawable(resources, bitmap)

    internal val isEnabled: Boolean
        get() = enabled

    fun setFolderIconViewClass(folderClass: Class<*>?) {
        folderIconViewClassRef = folderClass
    }

    fun updateSettings(enabled: Boolean) {
        val changed = this.enabled != enabled
        this.enabled = enabled
        if (!changed) return

        val snapshot = synchronized(cacheLock) {
            viewCache.clear()
            externalViewCache.clear()
            skippedBitmapKeys.evictAll()
            rawIcons.entries.toList()
        }
        snapshot.forEach { (view, raw) ->
            view.post {
                runCatching {
                    XposedHelpers.callMethod(view, METHOD_SET_ICON, raw)
                }
            }
        }
    }

    fun onSetIcon(iconView: View, incoming: Drawable?): Drawable? {
        if (incoming == null) return null
        if (incoming is DarkIconBitmapDrawable) return incoming

        val folderCls = folderIconViewClassRef
        if (folderCls != null && folderCls.isInstance(iconView)) return incoming
        if (isTransparentDrawable(iconView)) return incoming

        synchronized(cacheLock) {
            rawIcons[iconView] = incoming
        }
        if (!enabled) return incoming

        // Fast path: IconView.onDraw repeatedly invokes setIcon(iconSupplier.get()) with the same
        // Drawable instance; returning the exact same DarkIconBitmapDrawable triggers IconView's
        // built-in equality short-circuit, and caching null avoids re-evaluating skipped icons.
        val existing = synchronized(cacheLock) { viewCache[iconView] }
        if (existing != null && existing.raw === incoming) {
            return existing.dark ?: incoming
        }

        val darkBitmap = getOrCreateDarkBitmap(incoming)
        val wrapped = darkBitmap?.let { DarkIconBitmapDrawable(iconView.resources, it) }
        synchronized(cacheLock) {
            viewCache[iconView] = CachedEntry(raw = incoming, dark = wrapped)
        }
        return wrapped ?: incoming
    }

    internal fun transformBitmapIfNeeded(source: Bitmap?): Bitmap? {
        if (!enabled || source == null || source.isRecycled) return source
        val srcW = source.width
        val srcH = source.height
        if (srcW <= 0 || srcH <= 0) return source
        // Never allocate giant pixel buffers for non-icon artwork/thumbnails/wallpapers.
        if (max(srcW, srcH) > MAX_DIRECT_BITMAP_PX) return source
        val software = if (source.config == Bitmap.Config.HARDWARE) {
            runCatching { source.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return source
        } else {
            source
        }
        return try {
            val key = computeContentHash(software)
            if (skippedBitmapKeys.get(key) == true) return source
            bitmapCache.get(key)?.let { cached ->
                if (!cached.isRecycled) {
                    return cached
                }
            }
            val transformed = transformRasterIcon(software)
            if (transformed == null) {
                skippedBitmapKeys.put(key, true)
                return source
            }
            bitmapCache.put(key, transformed)
            transformed
        } catch (_: OutOfMemoryError) {
            source
        } catch (_: Throwable) {
            source
        } finally {
            if (software !== source) software.recycle()
        }
    }

    internal fun transformDrawable(view: View, incoming: Drawable?): Drawable? {
        if (incoming == null) return null
        if (incoming is DarkIconBitmapDrawable) return incoming
        if (!enabled) return incoming
        val existing = synchronized(cacheLock) { externalViewCache[view] }
        if (existing != null && existing.raw === incoming) {
            return existing.dark ?: incoming
        }
        val darkBitmap = getOrCreateDarkBitmap(incoming)
        val wrapped = darkBitmap?.let { DarkIconBitmapDrawable(view.resources, it) }
        synchronized(cacheLock) {
            externalViewCache[view] = CachedEntry(raw = incoming, dark = wrapped)
        }
        return wrapped ?: incoming
    }

    internal fun isDarkIconDrawable(drawable: Drawable?): Boolean = drawable is DarkIconBitmapDrawable

    internal fun isEligibleAppIconDrawable(drawable: Drawable?, density: Float): Boolean {
        if (drawable == null || drawable is DarkIconBitmapDrawable) return false
        if (drawable is VectorDrawable ||
            drawable is AnimatedVectorDrawable ||
            drawable is ColorDrawable ||
            drawable is GradientDrawable ||
            drawable is RippleDrawable ||
            drawable is StateListDrawable
        ) {
            return false
        }
        val iw = drawable.intrinsicWidth
        val ih = drawable.intrinsicHeight
        if (iw > 0 && ih > 0) {
            val minSide = min(iw, ih)
            val maxSide = max(iw, ih)
            if (minSide / density < 22f) return false
            if (minSide.toFloat() / maxSide < 0.78f) return false
        }
        return true
    }

    private fun getOrCreateDarkBitmap(drawable: Drawable, depth: Int = 0): Bitmap? {
        if (depth >= MAX_DRAWABLE_DEPTH) return null
        val target = unwrapDrawable(drawable)
        val isStructuredAdaptive = target is AdaptiveIconDrawable
        val isStructuredLayer = target is LayerDrawable && target.numberOfLayers >= 2
        val renderTarget = if (isStructuredAdaptive) target else drawable
        val size = resolveRenderSize(renderTarget)
        val rendered = renderToBitmap(renderTarget, size) ?: return null
        return try {
            val baseKey = computeContentHash(rendered)
            val key = when {
                isStructuredAdaptive -> baseKey xor ADAPTIVE_CACHE_SALT
                isStructuredLayer -> baseKey xor LAYERED_CACHE_SALT
                else -> baseKey
            }
            if (skippedBitmapKeys.get(key) == true) return null
            bitmapCache.get(key)?.let { cached ->
                if (!cached.isRecycled) {
                    return cached
                }
            }

            val result = when {
                target is AdaptiveIconDrawable -> transformAdaptiveIcon(target, rendered, size)
                target is LayerDrawable -> transformLayerDrawableToDark(target, rendered, size, depth + 1)
                else -> transformRasterIcon(rendered)
            }
            if (result != null) {
                bitmapCache.put(key, result)
            } else {
                skippedBitmapKeys.put(key, true)
            }
            result
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Throwable) {
            null
        } finally {
            rendered.recycle()
        }
    }

    private fun unwrapDrawable(drawable: Drawable, maxDepth: Int = MAX_DRAWABLE_DEPTH): Drawable {
        var current = drawable
        var depth = 0
        while (depth < maxDepth) {
            val next: Drawable? = when {
                current is AdaptiveIconDrawable -> null
                current is DrawableWrapper -> current.drawable?.takeIf { it !== current }
                current is StateListDrawable -> current.current?.takeIf { it !== current }
                current is LayerDrawable && current.numberOfLayers == 1 ->
                    current.getDrawable(0)?.takeIf { it !== current }
                else -> null
            }
            if (next == null) break
            current = next
            depth += 1
        }
        return current
    }

    private fun unwrapAdaptiveIcon(drawable: Drawable): AdaptiveIconDrawable? {
        return unwrapDrawable(drawable) as? AdaptiveIconDrawable
    }

    private fun renderLayerChildBitmap(
        parent: LayerDrawable,
        child: Drawable,
        size: Int,
    ): Bitmap? {
        val prevParentBounds = android.graphics.Rect(parent.bounds)
        val prevChildBounds = android.graphics.Rect(child.bounds)
        return try {
            parent.setBounds(0, 0, size, size)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            if (child.bounds.isEmpty) {
                child.setBounds(0, 0, size, size)
            }
            child.draw(canvas)
            bmp
        } catch (_: Throwable) {
            null
        } finally {
            child.bounds = prevChildBounds
            parent.bounds = prevParentBounds
        }
    }

    private fun renderLayerRangeBitmap(
        parent: LayerDrawable,
        startIndex: Int,
        endExclusive: Int,
        size: Int,
    ): Bitmap? {
        val prevParentBounds = android.graphics.Rect(parent.bounds)
        val childCount = (endExclusive - startIndex).coerceAtLeast(0)
        val prevChildBounds = ArrayList<Pair<Drawable, android.graphics.Rect>>(childCount)
        return try {
            parent.setBounds(0, 0, size, size)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            for (i in startIndex until endExclusive) {
                val child = parent.getDrawable(i) ?: continue
                prevChildBounds.add(child to android.graphics.Rect(child.bounds))
                if (child.bounds.isEmpty) {
                    child.setBounds(0, 0, size, size)
                }
                child.draw(canvas)
            }
            bmp
        } catch (_: Throwable) {
            null
        } finally {
            for ((child, bounds) in prevChildBounds) {
                child.bounds = bounds
            }
            parent.bounds = prevParentBounds
        }
    }

    private fun isBackgroundPlateDrawable(drawable: Drawable, size: Int): Boolean {
        val target = unwrapDrawable(drawable)
        if (target is ColorDrawable || target is GradientDrawable) return true
        val bmp = renderToBitmap(target, size) ?: return false
        return try {
            if (!hasOpaqueFullBleedBackground(bmp)) return false
            val w = bmp.width
            val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            val plate = detectDominantRingColor(pixels, w, h, workBadge = null)
            plate != null && plate.agreement >= 0.60f
        } finally {
            bmp.recycle()
        }
    }

    private fun transformLayerDrawableToDark(
        layerDrawable: LayerDrawable,
        renderedFallback: Bitmap,
        size: Int,
        depth: Int,
    ): Bitmap? {
        val count = layerDrawable.numberOfLayers
        if (count <= 0) return transformRasterIcon(renderedFallback)
        val layer0 = layerDrawable.getDrawable(0) ?: return transformRasterIcon(renderedFallback)
        if (count == 1) return getOrCreateDarkBitmap(layer0, depth)

        val xferPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
        }

        if (count == 2) {
            val layer1 = layerDrawable.getDrawable(1) ?: return transformRasterIcon(renderedFallback)
            val layer1Bitmap = renderLayerChildBitmap(layerDrawable, layer1, size)
            if (layer1Bitmap != null && isCornerBadgeLayer(layer1Bitmap)) {
                return transformCornerBadgedLayerDrawable(layer0, layer1Bitmap, size, depth)
                    ?: transformRasterIcon(renderedFallback)
            }
            val adaptive0 = unwrapAdaptiveIcon(layer0)
            if (adaptive0 != null) {
                val base = transformAdaptiveIcon(adaptive0, renderedFallback, size)
                if (base != null && layer1Bitmap != null && hasAnyVisiblePixel(layer1Bitmap)) {
                    ensureForegroundContrastOnDark(layer1Bitmap)
                    Canvas(base).drawBitmap(layer1Bitmap, 0f, 0f, xferPaint)
                }
                layer1Bitmap?.recycle()
                return base ?: transformRasterIcon(renderedFallback)
            }
            if (layer1Bitmap != null &&
                hasAnyVisiblePixel(layer1Bitmap) &&
                !hasOpaqueFullBleedBackground(layer1Bitmap) &&
                isBackgroundPlateDrawable(layer0, size)
            ) {
                val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(output)
                fillAlphaMask(canvas, renderedFallback, DARK_PLATE_COLOR)
                ensureForegroundContrastOnDark(layer1Bitmap)
                canvas.drawBitmap(layer1Bitmap, 0f, 0f, xferPaint)
                layer1Bitmap.recycle()
                return output
            }
            layer1Bitmap?.recycle()
            return transformRasterIcon(renderedFallback)
        }

        val adaptive0 = unwrapAdaptiveIcon(layer0)
        val overlay = renderLayerRangeBitmap(layerDrawable, 1, count, size)
        if (adaptive0 != null) {
            val base = transformAdaptiveIcon(adaptive0, renderedFallback, size)
            if (base != null) {
                if (overlay != null && hasAnyVisiblePixel(overlay)) {
                    ensureForegroundContrastOnDark(overlay)
                    Canvas(base).drawBitmap(overlay, 0f, 0f, xferPaint)
                }
                overlay?.recycle()
                return base
            }
        }
        if (overlay != null &&
            hasAnyVisiblePixel(overlay) &&
            !hasOpaqueFullBleedBackground(overlay) &&
            isBackgroundPlateDrawable(layer0, size)
        ) {
            val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(output)
            fillAlphaMask(canvas, renderedFallback, DARK_PLATE_COLOR)
            ensureForegroundContrastOnDark(overlay)
            canvas.drawBitmap(overlay, 0f, 0f, xferPaint)
            overlay.recycle()
            return output
        }
        overlay?.recycle()
        return transformRasterIcon(renderedFallback)
    }

    private fun transformCornerBadgedLayerDrawable(
        layer0: Drawable,
        badgeOverlay: Bitmap,
        size: Int,
        depth: Int,
    ): Bitmap? {
        return try {
            val darkBase = getOrCreateDarkBitmap(layer0, depth) ?: return null
            val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            transformIsolatedWorkBadgeBitmap(badgeOverlay)
            val canvas = Canvas(output)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(
                darkBase,
                android.graphics.Rect(0, 0, darkBase.width, darkBase.height),
                android.graphics.Rect(0, 0, size, size),
                paint,
            )
            canvas.drawBitmap(badgeOverlay, 0f, 0f, paint)
            output
        } finally {
            badgeOverlay.recycle()
        }
    }

    private fun isCornerBadgeLayer(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)

        var minX = w
        var maxX = -1
        var minY = h
        var maxY = -1
        var opaqueCount = 0
        var lightNeutralCount = 0
        val hsv = FloatArray(3)

        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val px = pixels[row + x]
                val a = (px ushr 24) and 0xFF
                if (a < 48) continue
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                if (a >= 180) {
                    opaqueCount += 1
                    Color.colorToHSV(px, hsv)
                    if (luminance(px) >= 0.72f && hsv[1] <= 0.25f) {
                        lightNeutralCount += 1
                    }
                }
            }
        }
        if (opaqueCount < 16 || minY < (h * 0.42f).toInt()) return false
        if ((maxX - minX) > (w * 0.56f).toInt() || (maxY - minY) > (h * 0.56f).toInt()) return false
        val inBottomRight = minX >= (w * 0.40f).toInt()
        val inBottomLeft = maxX <= (w * 0.60f).toInt()
        if (!inBottomRight && !inBottomLeft) return false
        return lightNeutralCount.toFloat() / opaqueCount >= 0.30f
    }

    private fun transformIsolatedWorkBadgeBitmap(bmp: Bitmap) {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val hsv = FloatArray(3)
        for (i in pixels.indices) {
            val px = pixels[i]
            val a = (px ushr 24) and 0xFF
            if (a < 16) continue
            val lum = luminance(px)
            Color.colorToHSV(px, hsv)
            if (lum >= 0.66f && hsv[1] <= 0.28f) {
                val distFromWhite = colorDistance(px, 255, 255, 255)
                val fgBlend = smoothStep(BADGE_LOW_DIST, BADGE_HIGH_DIST, distFromWhite)
                val outR = lerpInt(DARK_R, Color.red(px), fgBlend)
                val outG = lerpInt(DARK_G, Color.green(px), fgBlend)
                val outB = lerpInt(DARK_B, Color.blue(px), fgBlend)
                pixels[i] = Color.argb(a, outR, outG, outB)
            }
        }
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
    }

    private fun hasAnyVisiblePixel(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        for (y in 0 until h step 2) {
            for (x in 0 until w step 2) {
                if (((bmp.getPixel(x, y) ushr 24) and 0xFF) >= 24) return true
            }
        }
        return false
    }

    private fun hasOpaqueFullBleedBackground(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w < 16 || h < 16) return false
        val cx = w * 0.5f
        val cy = h * 0.5f
        val radius = min(w, h) * 0.43f
        var opaque = 0
        for (i in 0 until FULL_BLEED_RING_SAMPLES) {
            val sx = (cx + radius * RING_COS_36[i]).roundToInt().coerceIn(0, w - 1)
            val sy = (cy + radius * RING_SIN_36[i]).roundToInt().coerceIn(0, h - 1)
            if (((bmp.getPixel(sx, sy) ushr 24) and 0xFF) >= 220) {
                opaque += 1
            }
        }
        return opaque >= FULL_BLEED_MIN_OPAQUE
    }

    private fun transformAdaptiveIcon(
        adaptive: AdaptiveIconDrawable,
        renderedFallback: Bitmap,
        size: Int,
    ): Bitmap {
        val foreground = adaptive.foreground ?: return transformRasterIcon(renderedFallback)

        val extraFraction = AdaptiveIconDrawable.getExtraInsetFraction()
        val fgPadPx = (size * (extraFraction / (1f - 2f * extraFraction)))
            .roundToInt()
            .coerceIn(0, size / 2)
        val fgBitmap = renderToBitmap(foreground, size, paddingPx = fgPadPx)
        if (fgBitmap == null || !hasAnyVisiblePixel(fgBitmap)) {
            fgBitmap?.recycle()
            return transformRasterIcon(renderedFallback)
        }

        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)

        // Always draw exact shape mask from AdaptiveIconDrawable.iconMask, or fallback to the
        // rendered icon's alpha channel if iconMask is empty.
        val maskPath = adaptive.iconMask
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val dstRect = android.graphics.RectF(0f, 0f, size.toFloat(), size.toFloat())
        if (maskPath != null && !maskPath.isEmpty) {
            val scaledPath = Path(maskPath)
            val bounds = android.graphics.RectF()
            scaledPath.computeBounds(bounds, true)
            if (bounds.width() > 0f && bounds.height() > 0f) {
                val matrix = android.graphics.Matrix()
                // Normalize any OEM iconMask coordinate system (0..100, 0..72, shifted, etc.)
                // to fill the output icon bounds without clipping or shifting the plate.
                matrix.setRectToRect(bounds, dstRect, android.graphics.Matrix.ScaleToFit.FILL)
                scaledPath.transform(matrix)
                paint.color = DARK_PLATE_COLOR
                canvas.drawPath(scaledPath, paint)
            } else {
                fillAlphaMask(canvas, renderedFallback, DARK_PLATE_COLOR)
            }
        } else {
            fillAlphaMask(canvas, renderedFallback, DARK_PLATE_COLOR)
        }

        val xferPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
        }
        if (hasOpaqueFullBleedBackground(fgBitmap)) {
            val processedFg = transformRasterIcon(fgBitmap)
            canvas.drawBitmap(processedFg, 0f, 0f, xferPaint)
            processedFg.recycle()
        } else {
            ensureForegroundContrastOnDark(fgBitmap)
            canvas.drawBitmap(fgBitmap, 0f, 0f, xferPaint)
        }
        fgBitmap.recycle()
        return output
    }

    private fun fillAlphaMask(canvas: Canvas, maskSource: Bitmap, color: Int) {
        val w = maskSource.width
        val h = maskSource.height
        val src = IntArray(w * h)
        maskSource.getPixels(src, 0, w, 0, 0, w, h)
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        for (i in src.indices) {
            val a = (src[i] ushr 24) and 0xFF
            src[i] = if (a > 0) Color.argb(a, r, g, b) else 0
        }
        val plate = Bitmap.createBitmap(src, w, h, Bitmap.Config.ARGB_8888)
        canvas.drawBitmap(plate, 0f, 0f, null)
        plate.recycle()
    }

    private fun ensureForegroundContrastOnDark(fgBitmap: Bitmap) {
        val w = fgBitmap.width
        val h = fgBitmap.height
        val pixels = IntArray(w * h)
        fgBitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        var opaqueCount = 0
        var darkNeutralCount = 0
        val hsv = FloatArray(3)
        for (px in pixels) {
            val a = (px ushr 24) and 0xFF
            if (a < 180) continue
            opaqueCount += 1
            val lum = luminance(px)
            Color.colorToHSV(px, hsv)
            if (lum < 0.26f && hsv[1] < 0.28f) {
                darkNeutralCount += 1
            }
        }
        if (opaqueCount == 0 || darkNeutralCount.toFloat() / opaqueCount < 0.55f) return

        for (i in pixels.indices) {
            val px = pixels[i]
            val a = (px ushr 24) and 0xFF
            if (a < 8) continue
            val lum = luminance(px)
            Color.colorToHSV(px, hsv)
            if (lum < 0.35f && hsv[1] < 0.28f) {
                val lifted = (0.86f - lum * 0.45f).coerceIn(0.68f, 0.92f)
                val v = (lifted * 255f).roundToInt().coerceIn(0, 255)
                pixels[i] = Color.argb(a, v, v, v)
            }
        }
        fgBitmap.setPixels(pixels, 0, w, 0, 0, w, h)
    }

    private fun transformRasterIcon(srcBitmap: Bitmap): Bitmap {
        val w = srcBitmap.width
        val h = srcBitmap.height
        val pixels = IntArray(w * h)
        srcBitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val workBadge = detectWorkBadge(pixels, w, h)
        val origPixels = if (workBadge != null) pixels.clone() else null

        val plate = detectDominantRingColor(pixels, w, h, workBadge)
        val hsv = FloatArray(3)

        if (plate != null && plate.agreement >= 0.42f) {
            val bgR = Color.red(plate.color)
            val bgG = Color.green(plate.color)
            val bgB = Color.blue(plate.color)
            val bgLum = luminance(plate.color)
            Color.colorToHSV(plate.color, hsv)
            val bgSat = hsv[1]

            when {
                // Light/white or off-white/light-gray background plate (e.g. Gemini, Chrome,
                // Proton VPN, Messages): replace background with #151515 and lift near-black glyphs.
                (bgLum >= 0.70f && bgSat <= 0.26f) ||
                    (bgLum >= 0.58f && bgSat <= 0.26f && plate.agreement >= 0.48f) -> {
                    val hasDarkNeutralGlyph = hasMostlyDarkNeutralForeground(
                        pixels, w, h, bgR, bgG, bgB, workBadge,
                    )
                    for (i in pixels.indices) {
                        val px = pixels[i]
                        val a = (px ushr 24) and 0xFF
                        if (a < 8) continue
                        val dist = colorDistance(px, bgR, bgG, bgB)
                        val bgBlend = smoothStep(BG_LOW_DIST_LIGHT, BG_HIGH_DIST_LIGHT, dist)
                        var outR = lerpInt(DARK_R, Color.red(px), bgBlend)
                        var outG = lerpInt(DARK_G, Color.green(px), bgBlend)
                        var outB = lerpInt(DARK_B, Color.blue(px), bgBlend)
                        if (hasDarkNeutralGlyph && bgBlend > 0.45f) {
                            val pxLum = luminance(px)
                            Color.colorToHSV(px, hsv)
                            if (pxLum < 0.34f && hsv[1] < 0.28f) {
                                val t = ((0.34f - pxLum) / 0.34f).coerceIn(0f, 1f) * bgBlend
                                outR = lerpInt(outR, LIFTED_GLYPH_GRAY, t)
                                outG = lerpInt(outG, LIFTED_GLYPH_GRAY, t)
                                outB = lerpInt(outB, LIFTED_GLYPH_GRAY, t)
                            }
                        }
                        pixels[i] = Color.argb(a, outR, outG, outB)
                    }
                }

                // Saturated colored background + white/light glyph (e.g. Phone, Discord, Camera,
                // Voice Recorder): swap background to #151515 and tint the glyph with the vibrant
                // brand accent color.
                bgSat >= 0.28f && plate.agreement >= 0.45f &&
                    measureWhiteGlyphShare(pixels, w, h, workBadge) >= 0.025f -> {
                    val accent = deriveDarkModeAccent(plate.color)
                    val accR = Color.red(accent)
                    val accG = Color.green(accent)
                    val accB = Color.blue(accent)
                    for (i in pixels.indices) {
                        val px = pixels[i]
                        val a = (px ushr 24) and 0xFF
                        if (a < 8) continue
                        val dist = colorDistance(px, bgR, bgG, bgB)
                        val bgBlend = smoothStep(BG_LOW_DIST_COLOR, BG_HIGH_DIST_COLOR, dist)
                        if (bgBlend < 0.99f) {
                            val pxLum = luminance(px)
                            Color.colorToHSV(px, hsv)
                            val isLightGlyph = pxLum >= 0.65f && hsv[1] <= 0.30f
                            val fgR: Int
                            val fgG: Int
                            val fgB: Int
                            if (isLightGlyph) {
                                val strength = ((pxLum - 0.65f) / 0.35f).coerceIn(0f, 1f)
                                fgR = lerpInt(Color.red(px), accR, strength)
                                fgG = lerpInt(Color.green(px), accG, strength)
                                fgB = lerpInt(Color.blue(px), accB, strength)
                            } else {
                                fgR = Color.red(px)
                                fgG = Color.green(px)
                                fgB = Color.blue(px)
                            }
                            val outR = lerpInt(DARK_R, fgR, bgBlend)
                            val outG = lerpInt(DARK_G, fgG, bgBlend)
                            val outB = lerpInt(DARK_B, fgB, bgBlend)
                            pixels[i] = Color.argb(a, outR, outG, outB)
                        } else {
                            val pxLum = luminance(px)
                            Color.colorToHSV(px, hsv)
                            if (pxLum >= 0.65f && hsv[1] <= 0.30f) {
                                val strength = ((pxLum - 0.65f) / 0.35f).coerceIn(0f, 1f)
                                val outR = lerpInt(Color.red(px), accR, strength)
                                val outG = lerpInt(Color.green(px), accG, strength)
                                val outB = lerpInt(Color.blue(px), accB, strength)
                                pixels[i] = Color.argb(a, outR, outG, outB)
                            }
                        }
                    }
                }

                // Saturated colored plate with dark neutral glyph: swap background to #151515 and
                // lift dark neutral glyphs so they remain legible.
                bgSat >= 0.28f && plate.agreement >= 0.50f &&
                    hasMostlyDarkNeutralForeground(pixels, w, h, bgR, bgG, bgB, workBadge) -> {
                    for (i in pixels.indices) {
                        val px = pixels[i]
                        val a = (px ushr 24) and 0xFF
                        if (a < 8) continue
                        val dist = colorDistance(px, bgR, bgG, bgB)
                        val bgBlend = smoothStep(BG_LOW_DIST_COLOR, BG_HIGH_DIST_COLOR, dist)
                        var outR = lerpInt(DARK_R, Color.red(px), bgBlend)
                        var outG = lerpInt(DARK_G, Color.green(px), bgBlend)
                        var outB = lerpInt(DARK_B, Color.blue(px), bgBlend)
                        if (bgBlend > 0.45f) {
                            val pxLum = luminance(px)
                            Color.colorToHSV(px, hsv)
                            if (pxLum < 0.34f && hsv[1] < 0.28f) {
                                val t = ((0.34f - pxLum) / 0.34f).coerceIn(0f, 1f) * bgBlend
                                outR = lerpInt(outR, LIFTED_GLYPH_GRAY, t)
                                outG = lerpInt(outG, LIFTED_GLYPH_GRAY, t)
                                outB = lerpInt(outB, LIFTED_GLYPH_GRAY, t)
                            }
                        }
                        pixels[i] = Color.argb(a, outR, outG, outB)
                    }
                }

                // Already-dark background plate: unify to exact #151515 for cohesive dark theme.
                bgLum < 0.22f -> {
                    for (i in pixels.indices) {
                        val px = pixels[i]
                        val a = (px ushr 24) and 0xFF
                        if (a < 8) continue
                        val dist = colorDistance(px, bgR, bgG, bgB)
                        val bgBlend = smoothStep(18f, 52f, dist)
                        val outR = lerpInt(DARK_R, Color.red(px), bgBlend)
                        val outG = lerpInt(DARK_G, Color.green(px), bgBlend)
                        val outB = lerpInt(DARK_B, Color.blue(px), bgBlend)
                        pixels[i] = Color.argb(a, outR, outG, outB)
                    }
                }

                // Non-qualifying multi-tone/pastel/artwork icon: tint directly with dark plate color.
                else -> applyDirectDarkPlateTint(pixels)
            }
        } else {
            // Non-qualifying full-bleed icon without uniform plate: tint directly with dark plate color.
            applyDirectDarkPlateTint(pixels)
        }

        if (workBadge != null && origPixels != null) {
            applyDarkWorkBadge(pixels, origPixels, w, h, workBadge)
        }

        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun applyDirectDarkPlateTint(pixels: IntArray) {
        for (i in pixels.indices) {
            val px = pixels[i]
            val a = (px ushr 24) and 0xFF
            if (a < 8) continue
            val outR = lerpInt(Color.red(px), DARK_R, DIRECT_DARK_TINT_ALPHA)
            val outG = lerpInt(Color.green(px), DARK_G, DIRECT_DARK_TINT_ALPHA)
            val outB = lerpInt(Color.blue(px), DARK_B, DIRECT_DARK_TINT_ALPHA)
            pixels[i] = Color.argb(a, outR, outG, outB)
        }
    }

    private fun hasMostlyDarkNeutralForeground(
        pixels: IntArray,
        w: Int,
        h: Int,
        bgR: Int,
        bgG: Int,
        bgB: Int,
        workBadge: DetectedWorkBadge?,
    ): Boolean {
        var fgTotal = 0
        var darkNeutral = 0
        val hsv = FloatArray(3)
        val xStart = w / 5
        val xEnd = w - xStart
        val yStart = h / 5
        val yEnd = h - yStart
        for (y in yStart until yEnd step 2) {
            val row = y * w
            for (x in xStart until xEnd step 2) {
                if (workBadge != null && workBadge.containsApprox(x, y)) continue
                val px = pixels[row + x]
                val a = (px ushr 24) and 0xFF
                if (a < 180) continue
                if (colorDistance(px, bgR, bgG, bgB) < 42f) continue
                fgTotal += 1
                Color.colorToHSV(px, hsv)
                if (luminance(px) < 0.30f && hsv[1] < 0.28f) {
                    darkNeutral += 1
                }
            }
        }
        return fgTotal >= 8 && darkNeutral.toFloat() / fgTotal >= 0.40f
    }

    private fun measureWhiteGlyphShare(
        pixels: IntArray,
        w: Int,
        h: Int,
        workBadge: DetectedWorkBadge?,
    ): Float {
        var opaque = 0
        var white = 0
        val hsv = FloatArray(3)
        val xStart = (w * 0.20f).toInt()
        val xEnd = (w * 0.80f).toInt()
        val yStart = (h * 0.20f).toInt()
        val yEnd = (h * 0.80f).toInt()
        for (y in yStart until yEnd step 2) {
            val row = y * w
            for (x in xStart until xEnd step 2) {
                if (workBadge != null && workBadge.containsApprox(x, y)) continue
                val px = pixels[row + x]
                if (((px ushr 24) and 0xFF) < 200) continue
                opaque += 1
                Color.colorToHSV(px, hsv)
                if (luminance(px) >= 0.65f && hsv[1] <= 0.30f) {
                    white += 1
                }
            }
        }
        return if (opaque == 0) 0f else white.toFloat() / opaque
    }

    private fun deriveDarkModeAccent(bgColor: Int): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(bgColor, hsv)
        hsv[1] = (hsv[1] * 1.08f).coerceIn(0.32f, 0.96f)
        hsv[2] = max(hsv[2], 0.86f).coerceAtMost(1f)
        return Color.HSVToColor(hsv)
    }

    private data class DominantColor(val color: Int, val agreement: Float)

    private fun detectDominantRingColor(
        pixels: IntArray,
        w: Int,
        h: Int,
        workBadge: DetectedWorkBadge?,
    ): DominantColor? {
        val counts = HashMap<Int, Int>(32)
        val rSums = HashMap<Int, Long>(32)
        val gSums = HashMap<Int, Long>(32)
        val bSums = HashMap<Int, Long>(32)
        var total = 0

        // Sample an inner ring inset from the masked icon boundary (handles squircle/circle corners).
        val inset = max(3, (min(w, h) * 0.14f).roundToInt())
        val step = max(1, min(w, h) / 28)

        fun sample(x: Int, y: Int) {
            if (x !in 0 until w || y !in 0 until h) return
            if (workBadge != null && workBadge.containsApprox(x, y)) return
            val px = pixels[y * w + x]
            if (((px ushr 24) and 0xFF) < 220) return
            val r = Color.red(px)
            val g = Color.green(px)
            val b = Color.blue(px)
            val bucket = ((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4)
            counts[bucket] = (counts[bucket] ?: 0) + 1
            rSums[bucket] = (rSums[bucket] ?: 0L) + r
            gSums[bucket] = (gSums[bucket] ?: 0L) + g
            bSums[bucket] = (bSums[bucket] ?: 0L) + b
            total += 1
        }

        // Top & bottom bands
        for (x in inset until (w - inset) step step) {
            sample(x, inset)
            sample(x, h - 1 - inset)
        }
        // Left & right bands
        for (y in inset until (h - inset) step step) {
            sample(inset, y)
            sample(w - 1 - inset, y)
        }
        if (total < 12) return null

        val bestBucket = counts.maxByOrNull { it.value } ?: return null
        val count = bestBucket.value
        val key = bestBucket.key
        val avgR = (rSums[key]!! / count).toInt().coerceIn(0, 255)
        val avgG = (gSums[key]!! / count).toInt().coerceIn(0, 255)
        val avgB = (bSums[key]!! / count).toInt().coerceIn(0, 255)
        return DominantColor(
            color = Color.rgb(avgR, avgG, avgB),
            agreement = count.toFloat() / total,
        )
    }

    private class DetectedWorkBadge(
        val cx: Float,
        val cy: Float,
        val baseR: Float,
        val bgR: Int,
        val bgG: Int,
        val bgB: Int,
        val edgeRadii: FloatArray,
        val maxEdgeR: Float,
    ) {
        private val approxRadiusSq = (maxEdgeR * 1.05f) * (maxEdgeR * 1.05f)

        fun containsApprox(x: Int, y: Int): Boolean {
            val dx = x - cx
            val dy = y - cy
            return dx * dx + dy * dy <= approxRadiusSq
        }

        fun edgeRadiusAt(dx: Float, dy: Float): Float {
            val n = edgeRadii.size
            var deg = atan2(dy.toDouble(), dx.toDouble()) * (180.0 / PI)
            if (deg < 0.0) deg += 360.0
            val pos = (deg / (360.0 / n)).toFloat()
            val idx0 = pos.toInt() % n
            val idx1 = (idx0 + 1) % n
            val frac = pos - pos.toInt()
            return edgeRadii[idx0] + (edgeRadii[idx1] - edgeRadii[idx0]) * frac
        }
    }

    private fun detectWorkBadge(
        pixels: IntArray,
        w: Int,
        h: Int,
    ): DetectedWorkBadge? {
        val s = min(w, h)
        if (s < 32) return null
        return findWorkBadgeInCorner(pixels, w, h, s, bottomRight = true)
            ?: findWorkBadgeInCorner(pixels, w, h, s, bottomRight = false)
    }

    private fun findWorkBadgeInCorner(
        pixels: IntArray,
        w: Int,
        h: Int,
        s: Int,
        bottomRight: Boolean,
    ): DetectedWorkBadge? {
        val hsv = FloatArray(3)

        // Quick precheck for light neutral badge pixels in the target bottom corner.
        val preX0 = if (bottomRight) (w * 0.55f).toInt() else (w * 0.04f).toInt()
        val preX1 = if (bottomRight) (w * 0.96f).toInt() else (w * 0.45f).toInt()
        val preY0 = (h * 0.55f).toInt()
        val preY1 = (h * 0.96f).toInt()
        val preStep = max(1, s / 32)
        var preTotal = 0
        var preWhite = 0
        for (y in preY0 until preY1 step preStep) {
            val row = y * w
            for (x in preX0 until preX1 step preStep) {
                val px = pixels[row + x]
                if (((px ushr 24) and 0xFF) < 200) continue
                preTotal += 1
                Color.colorToHSV(px, hsv)
                if (luminance(px) >= 0.78f && hsv[1] <= 0.22f) {
                    preWhite += 1
                }
            }
        }
        if (preTotal < 8 || preWhite < max(6, (preTotal * 0.14f).toInt())) return null

        val cxMin = if (bottomRight) (w * 0.65f).roundToInt() else (w * 0.13f).roundToInt()
        val cxMax = if (bottomRight) (w * 0.87f).roundToInt() else (w * 0.35f).roundToInt()
        val cyMin = (h * 0.65f).roundToInt()
        val cyMax = (h * 0.87f).roundToInt()
        val centerStep = max(1, s / 44)

        val rMin = max(4f, s * 0.11f)
        val rMax = s * 0.23f
        val rStep = max(0.8f, s * 0.016f)

        var bestScore = -1f
        var bestCx = 0f
        var bestCy = 0f
        var bestR = 0f
        var bestAvgR = 255
        var bestAvgG = 255
        var bestAvgB = 255

        for (cyInt in cyMin..cyMax step centerStep) {
            val cy = cyInt.toFloat()
            for (cxInt in cxMin..cxMax step centerStep) {
                val cx = cxInt.toFloat()
                var r = rMin
                while (r <= rMax) {
                    if (cx + r * 0.5f < w && cx - r * 0.5f >= 0f &&
                        cy + r * 0.5f < h && cy - r * 0.5f >= 0f
                    ) {
                        var ringWhite = 0
                        var rSum = 0
                        var gSum = 0
                        var bSum = 0
                        for (i in 0 until BADGE_RING_SAMPLES) {
                            val sx = (cx + r * 0.78f * RING_COS_16[i]).roundToInt()
                            val sy = (cy + r * 0.78f * RING_SIN_16[i]).roundToInt()
                            if (sx !in 0 until w || sy !in 0 until h) continue
                            val px = pixels[sy * w + sx]
                            if (((px ushr 24) and 0xFF) < 200) continue
                            Color.colorToHSV(px, hsv)
                            if (luminance(px) >= 0.76f && hsv[1] <= 0.22f) {
                                ringWhite += 1
                                rSum += Color.red(px)
                                gSum += Color.green(px)
                                bSum += Color.blue(px)
                            }
                        }
                        if (ringWhite >= 15) {
                            var innerRingWhite = 0
                            for (i in 0 until BADGE_INNER_RING_SAMPLES) {
                                val sx = (cx + r * 0.62f * RING_COS_12[i]).roundToInt()
                                val sy = (cy + r * 0.62f * RING_SIN_12[i]).roundToInt()
                                if (sx !in 0 until w || sy !in 0 until h) continue
                                val px = pixels[sy * w + sx]
                                if (((px ushr 24) and 0xFF) < 200) continue
                                Color.colorToHSV(px, hsv)
                                if (luminance(px) >= 0.78f && hsv[1] <= 0.20f) {
                                    innerRingWhite += 1
                                }
                            }
                            if (innerRingWhite >= 10) {
                                val avgR = rSum / ringWhite
                                val avgG = gSum / ringWhite
                                val avgB = bSum / ringWhite
                                val ringLum = luminance(Color.rgb(avgR, avgG, avgB))

                                val coreHalf = (r * 0.50f).roundToInt().coerceAtLeast(2)
                                val coreStep = max(1, (r * 0.22f).roundToInt())
                                val coreLimitSq = (r * 0.52f) * (r * 0.52f)
                                var coreTotal = 0
                                var coreGlyph = 0
                                for (dy in -coreHalf..coreHalf step coreStep) {
                                    val py = cyInt + dy
                                    if (py !in 0 until h) continue
                                    val row = py * w
                                    for (dx in -coreHalf..coreHalf step coreStep) {
                                        if (dx * dx + dy * dy > coreLimitSq) continue
                                        val pxX = cxInt + dx
                                        if (pxX !in 0 until w) continue
                                        val px = pixels[row + pxX]
                                        if (((px ushr 24) and 0xFF) < 180) continue
                                        coreTotal += 1
                                        if (colorDistance(px, avgR, avgG, avgB) >= 48f) {
                                            coreGlyph += 1
                                        }
                                    }
                                }
                                val glyphRatio = if (coreTotal == 0) 0f else coreGlyph.toFloat() / coreTotal
                                if (coreTotal >= 5 && coreGlyph >= 3 && glyphRatio in 0.14f..0.78f) {
                                    // Verify crisp circular boundary along the icon-facing outer arc so
                                    // white/light icon corners (e.g. Calendar digits) are never notched.
                                    val arcAngles = if (bottomRight) ARC_COS_BR else ARC_COS_BL
                                    val arcSins = if (bottomRight) ARC_SIN_BR else ARC_SIN_BL
                                    var contrastCount = 0
                                    var opaqueContrastCount = 0
                                    for (i in arcAngles.indices) {
                                        var contrasted = false
                                        var opaqueContrasted = false
                                        for (mult in OUTER_CHECK_MULTS) {
                                            val ox = (cx + r * mult * arcAngles[i]).roundToInt()
                                            val oy = (cy + r * mult * arcSins[i]).roundToInt()
                                            if (ox !in 0 until w || oy !in 0 until h) {
                                                contrasted = true
                                                break
                                            }
                                            val opx = pixels[oy * w + ox]
                                            val oa = (opx ushr 24) and 0xFF
                                            if (oa < 120) {
                                                contrasted = true
                                                break
                                            }
                                            if (colorDistance(opx, avgR, avgG, avgB) >= 48f ||
                                                luminance(opx) <= ringLum - 0.14f
                                            ) {
                                                contrasted = true
                                                opaqueContrasted = true
                                                break
                                            }
                                        }
                                        if (contrasted) contrastCount += 1
                                        if (opaqueContrasted) opaqueContrastCount += 1
                                    }

                                    if (contrastCount >= 10 && opaqueContrastCount >= 7) {
                                        val ringScore = ringWhite / BADGE_RING_SAMPLES.toFloat()
                                        val contrastScore = contrastCount / arcAngles.size.toFloat()
                                        val idealGlyph = 1f - (kotlin.math.abs(glyphRatio - 0.42f) / 0.45f).coerceIn(0f, 1f)
                                        val radiusBias = 1f - (kotlin.math.abs(r / s - 0.175f) / 0.08f).coerceIn(0f, 1f)
                                        val score = ringScore * 3.0f + contrastScore * 2.0f + idealGlyph + radiusBias * 0.4f
                                        if (score > bestScore) {
                                            bestScore = score
                                            bestCx = cx
                                            bestCy = cy
                                            bestR = r
                                            bestAvgR = avgR
                                            bestAvgG = avgG
                                            bestAvgB = avgB
                                        }
                                    }
                                }
                            }
                        }
                    }
                    r += rStep
                }
            }
        }

        if (bestScore < 0f) return null

        val rayCount = BADGE_EDGE_RAY_COUNT
        val rawRadii = FloatArray(rayCount)
        val rayStep = max(0.5f, bestR * 0.05f)
        for (i in 0 until rayCount) {
            val angle = i * (2.0 * PI / rayCount)
            val cosA = cos(angle).toFloat()
            val sinA = sin(angle).toFloat()
            var lastPlateR = bestR * 0.85f
            var misses = 0
            var probe = bestR * 0.65f
            while (probe <= bestR * 1.22f) {
                val pxX = (bestCx + probe * cosA).roundToInt()
                val pxY = (bestCy + probe * sinA).roundToInt()
                val onPlate = if (pxX in 0 until w && pxY in 0 until h) {
                    val px = pixels[pxY * w + pxX]
                    val a = (px ushr 24) and 0xFF
                    a >= 160 &&
                        luminance(px) >= 0.72f &&
                        colorDistance(px, bestAvgR, bestAvgG, bestAvgB) <= 44f
                } else {
                    false
                }
                if (onPlate) {
                    lastPlateR = probe
                    misses = 0
                } else if (probe >= bestR * 0.78f) {
                    misses += 1
                    if (misses >= 2) break
                }
                probe += rayStep
            }
            rawRadii[i] = lastPlateR.coerceIn(bestR * 0.85f, bestR * 1.18f)
        }

        val smoothed = FloatArray(rayCount)
        var maxEdgeR = bestR
        for (i in 0 until rayCount) {
            val prev = rawRadii[(i + rayCount - 1) % rayCount]
            val curr = rawRadii[i]
            val next = rawRadii[(i + 1) % rayCount]
            val value = (prev + 2f * curr + next) * 0.25f
            smoothed[i] = value
            if (value > maxEdgeR) maxEdgeR = value
        }

        return DetectedWorkBadge(
            cx = bestCx,
            cy = bestCy,
            baseR = bestR,
            bgR = bestAvgR,
            bgG = bestAvgG,
            bgB = bestAvgB,
            edgeRadii = smoothed,
            maxEdgeR = maxEdgeR,
        )
    }

    private fun applyDarkWorkBadge(
        pixels: IntArray,
        origPixels: IntArray,
        w: Int,
        h: Int,
        badge: DetectedWorkBadge,
    ) {
        val bound = ceil((badge.maxEdgeR + 2f).toDouble()).toInt()
        val x0 = max(0, badge.cx.roundToInt() - bound)
        val x1 = min(w - 1, badge.cx.roundToInt() + bound)
        val y0 = max(0, badge.cy.roundToInt() - bound)
        val y1 = min(h - 1, badge.cy.roundToInt() + bound)
        val hsv = FloatArray(3)

        for (y in y0..y1) {
            val row = y * w
            val dy = y - badge.cy
            for (x in x0..x1) {
                val dx = x - badge.cx
                val d = hypot(dx, dy)
                val rLimit = badge.edgeRadiusAt(dx, dy)
                if (d > rLimit + 1.5f) continue

                val idx = row + x
                val origPx = origPixels[idx]
                val origA = (origPx ushr 24) and 0xFF
                if (origA < 8) continue

                val dist = colorDistance(origPx, badge.bgR, badge.bgG, badge.bgB)
                Color.colorToHSV(origPx, hsv)
                val isBriefcaseCore = d <= rLimit * 0.78f ||
                    (d <= rLimit * 0.90f && hsv[1] >= 0.25f && dist >= 42f)

                if (isBriefcaseCore) {
                    val fgBlend = smoothStep(BADGE_LOW_DIST, BADGE_HIGH_DIST, dist)
                    val outR = lerpInt(DARK_R, Color.red(origPx), fgBlend)
                    val outG = lerpInt(DARK_G, Color.green(origPx), fgBlend)
                    val outB = lerpInt(DARK_B, Color.blue(origPx), fgBlend)
                    pixels[idx] = Color.argb(origA, outR, outG, outB)
                } else {
                    val edgeAlpha = smoothStep(rLimit + 1.5f, rLimit - 0.8f, d)
                    val dstPx = pixels[idx]
                    val dstA = (dstPx ushr 24) and 0xFF
                    if (dstA < 8) {
                        pixels[idx] = Color.argb(origA, DARK_R, DARK_G, DARK_B)
                    } else {
                        val outR = lerpInt(Color.red(dstPx), DARK_R, edgeAlpha)
                        val outG = lerpInt(Color.green(dstPx), DARK_G, edgeAlpha)
                        val outB = lerpInt(Color.blue(dstPx), DARK_B, edgeAlpha)
                        pixels[idx] = Color.argb(max(dstA, origA), outR, outG, outB)
                    }
                }
            }
        }
    }

    private fun renderToBitmap(
        drawable: Drawable,
        size: Int,
        depth: Int = 0,
        paddingPx: Int = 0,
    ): Bitmap? {
        if (depth >= MAX_DRAWABLE_DEPTH) return null
        if (drawable is BitmapDrawable) {
            val bmp = drawable.bitmap
            if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
                val soft = if (bmp.config == Bitmap.Config.HARDWARE) {
                    runCatching { bmp.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                } else {
                    bmp
                }
                if (soft != null) {
                    return runCatching {
                        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                        val canvas = Canvas(output)
                        val srcRect = android.graphics.Rect(0, 0, soft.width, soft.height)
                        val dstRect = android.graphics.Rect(
                            -paddingPx,
                            -paddingPx,
                            size + paddingPx,
                            size + paddingPx,
                        )
                        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                        canvas.drawBitmap(soft, srcRect, dstRect, paint)
                        output
                    }.also {
                        if (soft !== bmp) soft.recycle()
                    }.getOrNull()
                }
            }
        }
        val direct = runCatching {
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val prevBounds = android.graphics.Rect(drawable.bounds)
            drawable.setBounds(-paddingPx, -paddingPx, size + paddingPx, size + paddingPx)
            drawable.draw(canvas)
            drawable.bounds = prevBounds
            bitmap
        }.getOrNull()
        if (direct != null) return direct

        if (drawable is DrawableWrapper) {
            val wrapped = drawable.drawable
            if (wrapped != null && wrapped !== drawable) {
                return renderToBitmap(wrapped, size, depth + 1, paddingPx)
            }
        }
        return null
    }

    private fun resolveRenderSize(drawable: Drawable): Int {
        val rawW = drawable.intrinsicWidth
        val rawH = drawable.intrinsicHeight
        val preferred = max(rawW, rawH)
        return when {
            preferred <= 0 -> DEFAULT_ICON_SIZE_PX
            preferred > MAX_ICON_SIZE_PX -> MAX_ICON_SIZE_PX
            preferred < MIN_ICON_SIZE_PX -> MIN_ICON_SIZE_PX
            else -> preferred
        }
    }

    private fun computeContentHash(bitmap: Bitmap): Int {
        val w = bitmap.width
        val h = bitmap.height
        var hash = w * 31 + h
        val stepX = max(1, w / 10)
        val stepY = max(1, h / 10)
        var y = stepY / 2
        while (y < h) {
            var x = stepX / 2
            while (x < w) {
                hash = hash * 31 + bitmap.getPixel(x, y)
                x += stepX
            }
            y += stepY
        }
        return hash
    }

    private fun isTransparentDrawable(iconView: View): Boolean {
        return runCatching {
            XposedHelpers.getBooleanField(iconView, FIELD_IS_TRANSPARENT_DRAWABLE)
        }.getOrDefault(false)
    }

    private fun colorDistance(px: Int, r: Int, g: Int, b: Int): Float {
        val dr = (Color.red(px) - r).toFloat()
        val dg = (Color.green(px) - g).toFloat()
        val db = (Color.blue(px) - b).toFloat()
        return sqrt(dr * dr + dg * dg + db * db)
    }

    private fun luminance(color: Int): Float {
        return (0.2126f * Color.red(color) +
            0.7152f * Color.green(color) +
            0.0722f * Color.blue(color)) / 255f
    }

    private fun smoothStep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun lerpInt(a: Int, b: Int, t: Float): Int {
        return (a + (b - a) * t).roundToInt().coerceIn(0, 255)
    }

    companion object {
        const val DARK_PLATE_COLOR: Int = 0xFF151515.toInt()
        private const val DARK_R = 0x15
        private const val DARK_G = 0x15
        private const val DARK_B = 0x15
        private const val LIFTED_GLYPH_GRAY = 0xE6
        private const val DIRECT_DARK_TINT_ALPHA = 0.52f

        private const val BG_LOW_DIST_LIGHT = 26f
        private const val BG_HIGH_DIST_LIGHT = 76f
        private const val BG_LOW_DIST_COLOR = 28f
        private const val BG_HIGH_DIST_COLOR = 82f
        private const val BADGE_LOW_DIST = 26f
        private const val BADGE_HIGH_DIST = 72f

        private const val FULL_BLEED_RING_SAMPLES = 36
        private const val FULL_BLEED_MIN_OPAQUE = 31

        private val RING_COS_36 = FloatArray(FULL_BLEED_RING_SAMPLES) { i ->
            cos(i * (2.0 * PI / FULL_BLEED_RING_SAMPLES)).toFloat()
        }
        private val RING_SIN_36 = FloatArray(FULL_BLEED_RING_SAMPLES) { i ->
            sin(i * (2.0 * PI / FULL_BLEED_RING_SAMPLES)).toFloat()
        }

        private const val BADGE_RING_SAMPLES = 16
        private const val BADGE_INNER_RING_SAMPLES = 12
        private const val BADGE_EDGE_RAY_COUNT = 36

        private val OUTER_CHECK_MULTS = floatArrayOf(1.12f, 1.24f)

        private val RING_COS_16 = FloatArray(BADGE_RING_SAMPLES) { i ->
            cos(i * (2.0 * PI / BADGE_RING_SAMPLES)).toFloat()
        }
        private val RING_SIN_16 = FloatArray(BADGE_RING_SAMPLES) { i ->
            sin(i * (2.0 * PI / BADGE_RING_SAMPLES)).toFloat()
        }
        private val RING_COS_12 = FloatArray(BADGE_INNER_RING_SAMPLES) { i ->
            cos(i * (2.0 * PI / BADGE_INNER_RING_SAMPLES)).toFloat()
        }
        private val RING_SIN_12 = FloatArray(BADGE_INNER_RING_SAMPLES) { i ->
            sin(i * (2.0 * PI / BADGE_INNER_RING_SAMPLES)).toFloat()
        }

        // Inward-facing arc angles around a bottom-right corner badge (125°..325°).
        private val ARC_COS_BR = FloatArray(12) { i ->
            cos((125.0 + i * (200.0 / 11.0)) * PI / 180.0).toFloat()
        }
        private val ARC_SIN_BR = FloatArray(12) { i ->
            sin((125.0 + i * (200.0 / 11.0)) * PI / 180.0).toFloat()
        }

        // Inward-facing arc angles around a bottom-left corner badge (215°..415°).
        private val ARC_COS_BL = FloatArray(12) { i ->
            cos((215.0 + i * (200.0 / 11.0)) * PI / 180.0).toFloat()
        }
        private val ARC_SIN_BL = FloatArray(12) { i ->
            sin((215.0 + i * (200.0 / 11.0)) * PI / 180.0).toFloat()
        }

        private const val DEFAULT_ICON_SIZE_PX = 128
        private const val MIN_ICON_SIZE_PX = 96
        private const val MAX_ICON_SIZE_PX = 192
        private const val MAX_DIRECT_BITMAP_PX = 320
        private const val MAX_DRAWABLE_DEPTH = 4
        private const val MAX_CACHED_BITMAPS = 160

        private const val ADAPTIVE_CACHE_SALT = 0x5A3C7E1B
        private const val LAYERED_CACHE_SALT = 0x2F91D46C

        private const val FIELD_IS_TRANSPARENT_DRAWABLE = "isTransparentDrawable"
        private const val METHOD_SET_ICON = "setIcon"
    }
}
