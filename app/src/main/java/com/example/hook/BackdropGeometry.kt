package com.example.hook

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Region
import android.graphics.Shader
import android.graphics.drawable.AdaptiveIconDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Shared geometry, wallpaper matrix, and frosted-glass tint helpers reused across
 * ClockBackdropController, ComplicationBackdropController, MusicBackdropController,
 * NotificationBackdropController, and ShortcutBackdropController.
 */
internal object BackdropGeometry {
    const val AOD_DARK_AMOUNT_THRESHOLD = 0.05f
    const val MIN_VISIBLE_OPACITY = 0.005f
    const val BLUR_RADIUS_DP = 34f
    const val MIN_TARGET_DIM_DP = 16f
    const val MAX_SURFACE_TINT_ALPHA = 255
    const val DEFAULT_FROSTED_TINT_ALPHA = 0.36f
    private const val MAX_HIERARCHY_DEPTH = 14

    val TINT_DARK_WALLPAPER_BLUR = Color.argb(MAX_SURFACE_TINT_ALPHA, 18, 24, 34)
    val TINT_LIGHT_WALLPAPER_BLUR = Color.argb(MAX_SURFACE_TINT_ALPHA, 245, 248, 255)
    val TINT_DARK_WALLPAPER_FALLBACK = Color.argb(MAX_SURFACE_TINT_ALPHA, 20, 26, 36)
    val TINT_LIGHT_WALLPAPER_FALLBACK = Color.argb(MAX_SURFACE_TINT_ALPHA, 242, 246, 255)
    val STROKE_DARK_WALLPAPER = Color.TRANSPARENT
    val STROKE_LIGHT_WALLPAPER = Color.TRANSPARENT

    fun opacityToAlpha(opacity: Float): Int {
        return (opacity.coerceIn(0f, 1f) * MAX_SURFACE_TINT_ALPHA).roundToInt().coerceIn(0, 255)
    }

    fun scaleColorAlpha(color: Int, factor: Float): Int {
        val baseAlpha = (color ushr 24) and 0xFF
        val scaled = (baseAlpha * factor.coerceIn(0f, 1f)).roundToInt().coerceIn(0, 255)
        return (color and 0x00FFFFFF) or (scaled shl 24)
    }

    fun isDarkMode(context: Context): Boolean {
        val uiMode = context.resources.configuration.uiMode
        return (uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    fun blurTintForMode(context: Context): Int {
        return if (isDarkMode(context)) TINT_DARK_WALLPAPER_BLUR else TINT_LIGHT_WALLPAPER_BLUR
    }

    fun fallbackTintForMode(context: Context): Int {
        return if (isDarkMode(context)) TINT_DARK_WALLPAPER_FALLBACK else TINT_LIGHT_WALLPAPER_FALLBACK
    }

    fun strokeForMode(context: Context): Int {
        return if (isDarkMode(context)) STROKE_DARK_WALLPAPER else STROKE_LIGHT_WALLPAPER
    }

    /**
     * Derives an opaque (alpha = 255) surface color from the wallpaper's dominant color,
     * keeping hue harmony while tuning saturation/value for strong contrast in dark or light mode.
     */
    fun dominantSurfaceColorForMode(context: Context, dominantColor: Int): Int {
        if (dominantColor == Color.TRANSPARENT) {
            return fallbackTintForMode(context)
        }
        val hsv = FloatArray(3)
        Color.colorToHSV(dominantColor, hsv)
        return if (isDarkMode(context)) {
            hsv[1] = hsv[1].coerceAtMost(0.45f)
            hsv[2] = hsv[2].coerceIn(0.16f, 0.30f)
            Color.HSVToColor(255, hsv)
        } else {
            hsv[1] = hsv[1].coerceAtMost(0.24f)
            hsv[2] = hsv[2].coerceIn(0.84f, 0.95f)
            Color.HSVToColor(255, hsv)
        }
    }

    /**
     * Draws a Home screen surface whose 100% baseline is an opaque solid color derived from the
     * wallpaper's dominant color. Reducing [opacity] scales the surface's overall transparency
     * linearly (e.g. 50% = alpha 128) rather than keeping an opaque blur layer underneath.
     */
    fun drawHomeDominantSurface(
        canvas: Canvas,
        rect: RectF,
        cornerRadiusPx: Float,
        dominantColor: Int,
        strokeColor: Int,
        opacity: Float,
        visibilityAlpha: Float,
        fillPaint: Paint,
        strokePaint: Paint,
    ) {
        val effAlpha = opacity.coerceIn(0f, 1f) * visibilityAlpha.coerceIn(0f, 1f)
        if (effAlpha <= MIN_VISIBLE_OPACITY || rect.isEmpty) return
        val alphaInt = (effAlpha * 255f).roundToInt().coerceIn(0, 255)
        fillPaint.color = (dominantColor and 0x00FFFFFF) or (alphaInt shl 24)
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, fillPaint)
    }

    private val UNIT_ICON_RECT = RectF(0f, 0f, 100f, 100f)
    private val UNIT_ICON_CLIP = Region(0, 0, 100, 100)
    @Volatile
    private var cachedOneUiIconMask: Path? = null

    /**
     * Fallback corner radius for One UI 6.1 lockscreen widgets when a widget's native outline or
     * drawable radius cannot be read. Both 1x1 and 2x1 One UI widgets use rounded rectangles
     * (~15-16dp, ~25% of the shorter side), not full circles.
     */
    fun computeTileCornerRadius(width: Float, height: Float, density: Float): Float {
        val minSide = min(width, height)
        return min(16f * density, minSide * 0.26f)
    }

    /**
     * Returns a unit [Path] in [0..100] coordinates representing the One UI squircle icon shape.
     * Prefers the runtime system [AdaptiveIconDrawable] mask (preserving One UI and Theme Park
     * squircles) and falls back to Samsung's canonical One UI squircle curve if the mask is empty
     * or a plain circle.
     */
    fun getOneUiIconMaskUnitPath(): Path {
        cachedOneUiIconMask?.let { return it }
        val resolved = resolveSystemSquircleMask() ?: createDefaultOneUiSquirclePath()
        cachedOneUiIconMask = resolved
        return resolved
    }

    fun mapUnitPathToRect(
        unitPath: Path,
        rect: RectF,
        outPath: Path,
        scratchMatrix: Matrix,
    ) {
        outPath.reset()
        if (rect.isEmpty) return
        scratchMatrix.setRectToRect(UNIT_ICON_RECT, rect, Matrix.ScaleToFit.FILL)
        unitPath.transform(scratchMatrix, outPath)
    }

    private fun resolveSystemSquircleMask(): Path? {
        return runCatching {
            val drawable = AdaptiveIconDrawable(null, null)
            drawable.setBounds(0, 0, 100, 100)
            val mask = Path(drawable.iconMask)
            val bounds = RectF()
            mask.computeBounds(bounds, true)
            if (bounds.width() < 50f || bounds.height() < 50f) return null
            val norm = Matrix()
            norm.setRectToRect(bounds, UNIT_ICON_RECT, Matrix.ScaleToFit.FILL)
            mask.transform(norm)
            // On a circle of radius 50 centered at (50, 50), (12, 12) lies outside (dist ~53.7).
            // On One UI's squircle, the corner reaches (10, 10), so (12, 12) lies inside.
            val region = Region()
            if (!region.setPath(mask, UNIT_ICON_CLIP) || !region.contains(12, 12)) {
                return null
            }
            mask
        }.getOrNull()
    }

    private fun createDefaultOneUiSquirclePath(): Path {
        return Path().apply {
            moveTo(50f, 0f)
            cubicTo(10f, 0f, 0f, 10f, 0f, 50f)
            cubicTo(0f, 90f, 10f, 100f, 50f, 100f)
            cubicTo(90f, 100f, 100f, 90f, 100f, 50f)
            cubicTo(100f, 10f, 90f, 0f, 50f, 0f)
            close()
        }
    }

    /**
     * Draws a pixel-aligned frosted-glass rounded rectangle using a pre-blurred full-screen
     * wallpaper bitmap. The blurred base layer is kept 100% opaque (scaled only by
     * [visibilityAlpha] for fade animations) so sharp underlying wallpaper pixels never bleed
     * through, while [tintOpacity] controls the frosted tint overlay strength.
     */
    class GlassRoundRectPainter(strokeWidthPx: Float) {
        private var cachedBitmapRef: java.lang.ref.WeakReference<Bitmap>? = null
        private var cachedShader: BitmapShader? = null

        private val glassPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
        }

        fun draw(
            canvas: Canvas,
            rect: RectF,
            cornerRadiusPx: Float,
            blurredBitmap: Bitmap,
            shaderMatrix: Matrix,
            tintColor: Int,
            strokeColor: Int,
            tintOpacity: Float,
            visibilityAlpha: Float = 1f,
        ) {
            val vis = visibilityAlpha.coerceIn(0f, 1f)
            val opacity = tintOpacity.coerceIn(0f, 1f)
            if (vis <= MIN_VISIBLE_OPACITY || rect.isEmpty) return

            prepareShader(blurredBitmap, shaderMatrix, vis)
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, glassPaint)

            val scaledTint = scaleColorAlpha(tintColor, opacity * vis)
            if ((scaledTint ushr 24) > 0) {
                tintPaint.color = scaledTint
                canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, tintPaint)
            }
        }

        fun drawPath(
            canvas: Canvas,
            path: Path,
            blurredBitmap: Bitmap,
            shaderMatrix: Matrix,
            tintColor: Int,
            strokeColor: Int,
            tintOpacity: Float,
            visibilityAlpha: Float = 1f,
        ) {
            val vis = visibilityAlpha.coerceIn(0f, 1f)
            val opacity = tintOpacity.coerceIn(0f, 1f)
            if (vis <= MIN_VISIBLE_OPACITY || path.isEmpty) return

            prepareShader(blurredBitmap, shaderMatrix, vis)
            canvas.drawPath(path, glassPaint)

            val scaledTint = scaleColorAlpha(tintColor, opacity * vis)
            if ((scaledTint ushr 24) > 0) {
                tintPaint.color = scaledTint
                canvas.drawPath(path, tintPaint)
            }
        }

        private fun prepareShader(blurredBitmap: Bitmap, shaderMatrix: Matrix, vis: Float) {
            val cachedBmp = cachedBitmapRef?.get()
            val shader = if (cachedShader != null && cachedBmp === blurredBitmap && !blurredBitmap.isRecycled) {
                cachedShader!!
            } else {
                BitmapShader(blurredBitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).also {
                    cachedShader = it
                    cachedBitmapRef = java.lang.ref.WeakReference(blurredBitmap)
                }
            }
            shader.setLocalMatrix(shaderMatrix)
            glassPaint.shader = shader
            glassPaint.alpha = (vis * 255f).roundToInt().coerceIn(0, 255)
        }

        fun release() {
            cachedShader = null
            cachedBitmapRef = null
            glassPaint.shader = null
        }
    }

    fun readDisplaySize(context: Context): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val size = runCatching {
                val wm = context.getSystemService(WindowManager::class.java) ?: return@runCatching null
                val bounds = wm.maximumWindowMetrics.bounds
                if (bounds.width() > 0 && bounds.height() > 0) {
                    bounds.width() to bounds.height()
                } else {
                    null
                }
            }.getOrNull()
            if (size != null) return size
        }
        val dm = context.resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    fun readUsableDisplaySize(context: Context): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val size = runCatching {
                val wm = context.getSystemService(WindowManager::class.java) ?: return@runCatching null
                val metrics = wm.currentWindowMetrics
                val bounds = metrics.bounds
                val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                    android.view.WindowInsets.Type.navigationBars() or
                        android.view.WindowInsets.Type.displayCutout(),
                )
                val usableW = (bounds.width() - insets.left - insets.right).coerceAtLeast(1)
                val usableH = (bounds.height() - insets.top - insets.bottom).coerceAtLeast(1)
                usableW to usableH
            }.getOrNull()
            if (size != null) return size
        }
        return readDisplaySize(context)
    }

    /**
     * Maps a downsampled static wallpaper bitmap (center-cropped to displayW x displayH)
     * into the local coordinate space of a surface whose top-left lies at (winX, winY)
     * in window coordinates.
     */
    fun computeCenterCropMatrix(
        bitmapWidth: Int,
        bitmapHeight: Int,
        displayWidth: Int,
        displayHeight: Int,
        winX: Float,
        winY: Float,
        outMatrix: Matrix,
    ): Boolean {
        if (bitmapWidth <= 0 || bitmapHeight <= 0 || displayWidth <= 0 || displayHeight <= 0) {
            return false
        }
        val bw = bitmapWidth.toFloat()
        val bh = bitmapHeight.toFloat()
        val scale = max(displayWidth.toFloat() / bw, displayHeight.toFloat() / bh)
        val offsetX = (displayWidth - bw * scale) * 0.5f
        val offsetY = (displayHeight - bh * scale) * 0.5f
        outMatrix.reset()
        outMatrix.setScale(scale, scale)
        outMatrix.postTranslate(offsetX - winX, offsetY - winY)
        return true
    }

    /**
     * Maps [target]'s visual bounds (including scaleX/scaleY, pivot, translation) into
     * [ancestor]'s unpadded local coordinate space.
     */
    fun mapDescendantBounds(ancestor: ViewGroup, target: View, outRect: RectF): Boolean {
        outRect.set(0f, 0f, target.width.toFloat(), target.height.toFloat())
        var current: View? = target
        var depth = 0
        while (current != null && current !== ancestor && depth < MAX_HIERARCHY_DEPTH) {
            val matrix = current.matrix
            if (!matrix.isIdentity) {
                matrix.mapRect(outRect)
            }
            outRect.offset(current.left.toFloat(), current.top.toFloat())
            current = current.parent as? View
            depth += 1
        }
        return current === ancestor
    }

    /**
     * Computes the tight union of visible, non-empty descendant views inside [root].
     * Returns false when [root] contains no visible content (e.g. zero widgets added).
     */
    fun collectVisibleContentUnion(
        root: ViewGroup,
        outUnion: RectF,
        scratch: RectF,
    ): Boolean {
        outUnion.setEmpty()
        var found = false
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (walkVisible(root, child, outUnion, scratch, depth = 0)) {
                found = true
            }
        }
        return found && !outUnion.isEmpty
    }

    private fun walkVisible(
        root: ViewGroup,
        view: View,
        outUnion: RectF,
        scratch: RectF,
        depth: Int,
    ): Boolean {
        if (depth >= MAX_HIERARCHY_DEPTH) return false
        if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0 || view.alpha <= 0.01f) {
            return false
        }
        if (view is ViewGroup) {
            var childFound = false
            // Include compact tile backgrounds that are narrower than the full-width row.
            if (view.background != null && view.width < root.width * 0.92f) {
                if (mapDescendantBounds(root, view, scratch)) {
                    outUnion.union(scratch)
                    childFound = true
                }
            }
            for (i in 0 until view.childCount) {
                if (walkVisible(root, view.getChildAt(i), outUnion, scratch, depth + 1)) {
                    childFound = true
                }
            }
            return childFound
        }
        if (mapDescendantBounds(root, view, scratch)) {
            outUnion.union(scratch)
            return true
        }
        return false
    }
}
