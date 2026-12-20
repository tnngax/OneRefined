package com.example.hook

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import android.widget.TextView
import com.example.data.PrefsContract
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.max
import kotlin.math.min

/**
 * Applies live frosted-glass wallpaper blur to both:
 * - Closed folders (`FolderIconView`) by drawing a One UI squircle behind Samsung's preview icons
 *   and original folder plate in `IconView.onDraw` without removing the native folder color.
 * - Open folder popup card (`OpenFolderFRView`) via a lightweight wrapper [Drawable] that renders
 *   the frosted blur+tint backdrop underneath the original folder color drawable (`underlying`)
 *   without injecting child views or calling `View.setTag()`.
 */
internal class HomeFolderBackdropController(
    private val wallpaperProvider: WallpaperBlurProvider,
) {
    @Volatile
    private var enabled: Boolean = PrefsContract.DEFAULT_HOME_FOLDER_BLUR_ENABLED

    @Volatile
    private var opacity: Float = PrefsContract.DEFAULT_HOME_FOLDER_OPACITY

    private class ClosedFolderState(
        val painter: BackdropGeometry.GlassRoundRectPainter,
        val strokePx: Float,
    )

    private val openFolders = WeakHashMap<View, FolderCardBackdropDrawable>()
    private val closedFolders = WeakHashMap<View, ClosedFolderState>()

    private val closedRect = RectF()
    private val closedPath = Path()
    private val closedUnitMatrix = Matrix()
    private val closedShaderMatrix = Matrix()
    private val closedWindowLoc = IntArray(2)
    private val closedFallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val closedFallbackStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    internal val isEnabled: Boolean
        get() = enabled

    fun updateSettings(enabled: Boolean, opacity: Float) {
        val clamped = opacity.coerceIn(0f, 1f)
        val changed = this.enabled != enabled || this.opacity != clamped
        this.enabled = enabled
        this.opacity = clamped
        if (!changed) return
        invalidateAll()
    }

    fun invalidateAll() {
        openFolders.keys.toList().forEach { view ->
            view.invalidate()
        }
        closedFolders.keys.toList().forEach { view ->
            view.invalidate()
        }
    }

    /**
     * Draws a live frosted-glass One UI squircle behind a closed [FolderIconView]'s native
     * folder background and mini app icons.
     */
    fun drawClosedFolderBlur(view: View, canvas: Canvas) {
        if (!enabled) return
        if (view.width <= 0 || view.height <= 0 || !view.isShown || view.alpha <= 0.05f) return

        if (!computeClosedFolderRect(view, closedRect)) return

        val density = view.resources.displayMetrics.density
        val strokePx = max(1f, density * 0.85f)
        // Each closed folder owns its own GlassRoundRectPainter/BitmapShader so HWUI display-list
        // replay never lets one folder's shader.setLocalMatrix() clobber another folder.
        val existingState = closedFolders[view]
        val state = if (existingState != null && existingState.strokePx == strokePx) {
            existingState
        } else {
            existingState?.painter?.release()
            ClosedFolderState(
                painter = BackdropGeometry.GlassRoundRectPainter(strokePx),
                strokePx = strokePx,
            ).also { closedFolders[view] = it }
        }
        val painter = state.painter
        closedFallbackStrokePaint.strokeWidth = strokePx

        BackdropGeometry.mapUnitPathToRect(
            unitPath = BackdropGeometry.getOneUiIconMaskUnitPath(),
            rect = closedRect,
            outPath = closedPath,
            scratchMatrix = closedUnitMatrix,
        )

        val tintColor = BackdropGeometry.blurTintForMode(view.context)
        val fallbackTint = BackdropGeometry.fallbackTintForMode(view.context)
        val strokeColor = BackdropGeometry.strokeForMode(view.context)
        val opacity = this.opacity.coerceIn(0f, 1f)

        val (displayW, displayH) = BackdropGeometry.readDisplaySize(view.context)
        wallpaperProvider.refreshIfWallpaperChanged(view.context)
        val snapshot = wallpaperProvider.getCached(displayW, displayH)
        if (snapshot != null && !snapshot.bitmap.isRecycled) {
            view.getLocationInWindow(closedWindowLoc)
            val mapped = BackdropGeometry.computeCenterCropMatrix(
                bitmapWidth = snapshot.bitmap.width,
                bitmapHeight = snapshot.bitmap.height,
                displayWidth = displayW,
                displayHeight = displayH,
                winX = closedWindowLoc[0].toFloat(),
                winY = closedWindowLoc[1].toFloat(),
                outMatrix = closedShaderMatrix,
            )
            if (mapped) {
                painter.drawPath(
                    canvas = canvas,
                    path = closedPath,
                    blurredBitmap = snapshot.bitmap,
                    shaderMatrix = closedShaderMatrix,
                    tintColor = tintColor,
                    strokeColor = strokeColor,
                    tintOpacity = opacity,
                    visibilityAlpha = 1f,
                )
                return
            }
        }

        wallpaperProvider.loadAsync(view.context, displayW, displayH) { ready ->
            if (ready != null) {
                invalidateAll()
            }
        }
        closedFallbackPaint.color = BackdropGeometry.scaleColorAlpha(
            fallbackTint,
            0.28f + 0.55f * opacity,
        )
        canvas.drawPath(closedPath, closedFallbackPaint)
    }

    private fun computeClosedFolderRect(view: View, out: RectF): Boolean {
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        val rawIconSize = runCatching {
            XposedHelpers.callMethod(view, METHOD_ICON_SIZE) as? Int ?: 0
        }.getOrDefault(0)
        val size = if (rawIconSize > 0) {
            rawIconSize.toFloat().coerceAtMost(min(w, h))
        } else {
            min(w, h) * FALLBACK_FOLDER_ICON_RATIO
        }
        val density = view.resources.displayMetrics.density
        val maxFolderSize = MAX_CLOSED_FOLDER_DP * density
        if (size <= 4f || size > maxFolderSize) return false

        val left = (w - size) * 0.5f
        val top = if (view is TextView) {
            val topDrawable = view.compoundDrawables.getOrNull(1)
            val drawableH = topDrawable?.bounds?.height()?.takeIf { it > 0 }?.toFloat() ?: size
            view.paddingTop.toFloat() + (drawableH - size) * 0.5f
        } else {
            (h - size) * 0.5f
        }.coerceIn(0f, max(0f, h - size))

        out.set(left, top, left + size, top + size)
        return true
    }

    fun attachOrRefreshOpenFolder(view: View) {
        val existing = openFolders[view]
        if (existing != null) {
            if (view.background !== existing) {
                existing.updateUnderlying(view.background)
                view.background = existing
            }
            view.invalidate()
            return
        }
        val wrapper = FolderCardBackdropDrawable(
            host = view,
            underlying = view.background,
            wallpaperProvider = wallpaperProvider,
            isEnabledProvider = { enabled },
            opacityProvider = { opacity },
        )
        view.background = wrapper
        openFolders[view] = wrapper
        requestWallpaperIfNeeded(view)
        view.invalidate()
    }

    fun detachOpenFolder(view: View) {
        val wrapper = openFolders.remove(view) ?: return
        if (view.background === wrapper) {
            view.background = wrapper.underlyingDrawable
        }
        wrapper.release()
    }

    fun detachClosedFolder(view: View) {
        closedFolders.remove(view)?.painter?.release()
    }

    private fun requestWallpaperIfNeeded(view: View) {
        val (displayW, displayH) = BackdropGeometry.readDisplaySize(view.context)
        if (wallpaperProvider.getCached(displayW, displayH) == null) {
            wallpaperProvider.loadAsync(view.context, displayW, displayH) { snapshot ->
                if (snapshot != null) {
                    invalidateAll()
                }
            }
        }
    }

    private class FolderCardBackdropDrawable(
        host: View,
        private var underlying: Drawable?,
        private val wallpaperProvider: WallpaperBlurProvider,
        private val isEnabledProvider: () -> Boolean,
        private val opacityProvider: () -> Float,
    ) : Drawable() {

        private val hostRef = WeakReference(host)
        private val density = host.resources.displayMetrics.density
        private val glassPainter = BackdropGeometry.GlassRoundRectPainter(
            strokeWidthPx = max(1f, density * 1.0f),
        )
        private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val fallbackStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(1f, density * 1.0f)
        }
        private val cardRect = RectF()
        private val shaderMatrix = Matrix()
        private val windowLoc = IntArray(2)
        private var drawableAlpha = 255

        val underlyingDrawable: Drawable?
            get() = underlying

        fun updateUnderlying(newUnderlying: Drawable?) {
            if (newUnderlying === this) return
            underlying = newUnderlying
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            underlying?.bounds = bounds
        }

        override fun draw(canvas: Canvas) {
            val host = hostRef.get() ?: return
            if (!isEnabledProvider()) {
                underlying?.let { bg ->
                    bg.bounds = bounds
                    bg.draw(canvas)
                }
                return
            }
            if (host.width <= 0 || host.height <= 0 || !host.isAttachedToWindow) return

            val (displayW, displayH) = BackdropGeometry.readDisplaySize(host.context)
            if (!shouldDrawOpenFolderBlur(host, displayW, displayH)) {
                underlying?.let { bg ->
                    bg.bounds = bounds
                    bg.draw(canvas)
                }
                return
            }

            val visAlpha = (drawableAlpha / 255f).coerceIn(0f, 1f)
            cardRect.set(0f, 0f, host.width.toFloat(), host.height.toFloat())
            val cornerRadius = min(OPEN_FOLDER_RADIUS_DP * density, min(cardRect.width(), cardRect.height()) * 0.22f)
            val tintColor = BackdropGeometry.blurTintForMode(host.context)
            val fallbackTint = BackdropGeometry.fallbackTintForMode(host.context)
            val strokeColor = BackdropGeometry.strokeForMode(host.context)
            val opacity = opacityProvider().coerceIn(0f, 1f)

            wallpaperProvider.refreshIfWallpaperChanged(host.context)
            val snapshot = wallpaperProvider.getCached(displayW, displayH)
            var drewBlur = false
            if (snapshot != null && !snapshot.bitmap.isRecycled) {
                host.getLocationInWindow(windowLoc)
                val mapped = BackdropGeometry.computeCenterCropMatrix(
                    bitmapWidth = snapshot.bitmap.width,
                    bitmapHeight = snapshot.bitmap.height,
                    displayWidth = displayW,
                    displayHeight = displayH,
                    winX = windowLoc[0].toFloat(),
                    winY = windowLoc[1].toFloat(),
                    outMatrix = shaderMatrix,
                )
                if (mapped) {
                    glassPainter.draw(
                        canvas = canvas,
                        rect = cardRect,
                        cornerRadiusPx = cornerRadius,
                        blurredBitmap = snapshot.bitmap,
                        shaderMatrix = shaderMatrix,
                        tintColor = tintColor,
                        strokeColor = strokeColor,
                        tintOpacity = opacity,
                        visibilityAlpha = visAlpha,
                    )
                    drewBlur = true
                }
            }

            if (!drewBlur) {
                wallpaperProvider.loadAsync(host.context, displayW, displayH) { ready ->
                    if (ready != null) {
                        hostRef.get()?.invalidate()
                    }
                }
                fallbackPaint.color = BackdropGeometry.scaleColorAlpha(
                    fallbackTint,
                    (0.28f + 0.55f * opacity) * visAlpha,
                )
                canvas.drawRoundRect(cardRect, cornerRadius, cornerRadius, fallbackPaint)
            }

            underlying?.let { bg ->
                bg.bounds = bounds
                bg.draw(canvas)
            }
        }

        override fun setAlpha(alpha: Int) {
            drawableAlpha = alpha.coerceIn(0, 255)
            underlying?.alpha = alpha
            invalidateSelf()
        }

        override fun getAlpha(): Int = drawableAlpha

        override fun setColorFilter(colorFilter: ColorFilter?) {
            underlying?.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        override fun getPadding(padding: Rect): Boolean {
            return underlying?.getPadding(padding) ?: false
        }

        fun release() {
            glassPainter.release()
            underlying = null
        }
    }

    companion object {
        private const val METHOD_ICON_SIZE = "iconSize"
        private const val FALLBACK_FOLDER_ICON_RATIO = 0.70f
        private const val OPEN_FOLDER_RADIUS_DP = 28f
        private const val MAX_CLOSED_FOLDER_DP = 120f
        private const val FULL_SCREEN_WIDTH_RATIO = 0.98f
        private const val FULL_SCREEN_HEIGHT_RATIO = 0.85f

        private fun isEffectiveVisible(view: View): Boolean {
            if (!view.isShown) return false
            var current: View? = view
            var depth = 0
            while (current != null && depth < 12) {
                if (current.visibility != View.VISIBLE ||
                    current.alpha <= 0.05f ||
                    current.scaleX <= 0.05f ||
                    current.scaleY <= 0.05f
                ) {
                    return false
                }
                current = current.parent as? View
                depth += 1
            }
            return true
        }

        private fun hasVisibleChild(group: android.view.ViewGroup): Boolean {
            for (i in 0 until group.childCount) {
                val child = group.getChildAt(i) ?: continue
                if (child.visibility == View.VISIBLE &&
                    child.width > 0 &&
                    child.height > 0 &&
                    child.alpha > 0.05f
                ) {
                    return true
                }
            }
            return false
        }

        private fun shouldDrawOpenFolderBlur(host: View, displayW: Int, displayH: Int): Boolean {
            if (!isEffectiveVisible(host)) return false
            val activity = HomeDockBackdropController.findActivity(host.context)
            if (activity != null) {
                val actName = activity.javaClass.name
                if (actName.contains("Recents", ignoreCase = true) ||
                    actName.contains("Overview", ignoreCase = true)
                ) {
                    return false
                }
            }
            // Reject full-screen or workspace-sized overlays so blur never leaks onto Home screen.
            if (displayW > 0 && displayH > 0 &&
                host.width >= displayW * FULL_SCREEN_WIDTH_RATIO &&
                host.height >= displayH * FULL_SCREEN_HEIGHT_RATIO
            ) {
                return false
            }
            if (host is android.view.ViewGroup && !hasVisibleChild(host)) {
                return false
            }
            return true
        }
    }
}
