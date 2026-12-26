package com.example.hook

import android.content.Context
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
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import com.example.data.PrefsContract
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.abs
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
        var lastWinX: Int = Int.MIN_VALUE,
        var lastWinY: Int = Int.MIN_VALUE,
        var lastScaleX: Float = 1f,
        var lastScaleY: Float = 1f,
        var lastHadSnapshot: Boolean = false,
        var lastWasOffscreen: Boolean = false,
        var lastRenderedBlur: Boolean = false,
    )

    private class OpenFolderEntry(
        val wrapper: FolderCardBackdropDrawable,
        val preDrawListener: ViewTreeObserver.OnPreDrawListener,
    )

    private val openFolders = WeakHashMap<View, OpenFolderEntry>()
    private val closedFolders = WeakHashMap<View, ClosedFolderState>()
    private val closedRootListeners = WeakHashMap<View, Pair<ViewTreeObserver, ViewTreeObserver.OnPreDrawListener>>()

    private val closedRect = RectF()
    private val closedPath = Path()
    private val closedUnitMatrix = Matrix()
    private val closedShaderMatrix = Matrix()
    private val closedWindowLoc = IntArray(2)
    private val closedScale = FloatArray(2)
    private val closedPreDrawLoc = IntArray(2)
    private val closedPreDrawScale = FloatArray(2)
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
        if (!enabled) {
            closedFolders[view]?.lastRenderedBlur = false
            return
        }
        if (view.width <= 0 || view.height <= 0 || !isEffectiveVisible(view) || isDisallowedActivity(view.context)) {
            closedFolders[view]?.lastRenderedBlur = false
            return
        }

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
        if (view.isAttachedToWindow) {
            ensureClosedFolderPreDrawListener(view)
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
        view.getLocationInWindow(closedWindowLoc)
        computeEffectiveScale(view, closedScale)
        val effScaleX = closedScale[0]
        val effScaleY = closedScale[1]
        state.lastWinX = closedWindowLoc[0]
        state.lastWinY = closedWindowLoc[1]
        state.lastScaleX = effScaleX
        state.lastScaleY = effScaleY
        state.lastWasOffscreen = !isRectOnScreen(
            winX = closedWindowLoc[0],
            winY = closedWindowLoc[1],
            effWidth = view.width * effScaleX,
            effHeight = view.height * effScaleY,
            displayW = displayW,
            displayH = displayH,
        )

        wallpaperProvider.refreshIfWallpaperChanged(view.context)
        val snapshot = wallpaperProvider.getCached(displayW, displayH)
        if (snapshot != null && !snapshot.bitmap.isRecycled) {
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
                if (effScaleX > MIN_SCALE_FOR_MATRIX && effScaleY > MIN_SCALE_FOR_MATRIX &&
                    (abs(effScaleX - 1f) > SCALE_MATRIX_EPSILON || abs(effScaleY - 1f) > SCALE_MATRIX_EPSILON)
                ) {
                    closedShaderMatrix.postScale(1f / effScaleX, 1f / effScaleY)
                }
                state.lastHadSnapshot = true
                state.lastRenderedBlur = true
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

        state.lastHadSnapshot = false
        state.lastRenderedBlur = true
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

    private fun ensureClosedFolderPreDrawListener(view: View) {
        val root = view.rootView ?: return
        val existing = closedRootListeners[root]
        if (existing != null && existing.first.isAlive) return
        val vto = root.viewTreeObserver
        if (!vto.isAlive) return
        val listener = ViewTreeObserver.OnPreDrawListener {
            if (!enabled || closedFolders.isEmpty()) return@OnPreDrawListener true
            var displayW = 0
            var displayH = 0
            var hasSnapshot = false
            var displayResolved = false
            val entries = closedFolders.entries.toList()
            for ((folderView, state) in entries) {
                if (!folderView.isAttachedToWindow ||
                    folderView.width <= 0 ||
                    folderView.height <= 0 ||
                    !isEffectiveVisible(folderView)
                ) {
                    continue
                }
                if (!displayResolved) {
                    val size = BackdropGeometry.readDisplaySize(folderView.context)
                    displayW = size.first
                    displayH = size.second
                    hasSnapshot = wallpaperProvider.getCached(displayW, displayH) != null
                    displayResolved = true
                }
                folderView.getLocationInWindow(closedPreDrawLoc)
                computeEffectiveScale(folderView, closedPreDrawScale)
                val sx = closedPreDrawScale[0]
                val sy = closedPreDrawScale[1]
                val onScreenNow = isRectOnScreen(
                    winX = closedPreDrawLoc[0],
                    winY = closedPreDrawLoc[1],
                    effWidth = folderView.width * sx,
                    effHeight = folderView.height * sy,
                    displayW = displayW,
                    displayH = displayH,
                )
                if (!onScreenNow) continue

                val moved = state.lastWinX == Int.MIN_VALUE ||
                    abs(closedPreDrawLoc[0] - state.lastWinX) >= POSITION_DELTA_PX ||
                    abs(closedPreDrawLoc[1] - state.lastWinY) >= POSITION_DELTA_PX
                val scaled = abs(sx - state.lastScaleX) > SCALE_DELTA_EPSILON ||
                    abs(sy - state.lastScaleY) > SCALE_DELTA_EPSILON
                val snapshotReady = !state.lastHadSnapshot && hasSnapshot
                if (!state.lastRenderedBlur || state.lastWasOffscreen || moved || scaled || snapshotReady) {
                    folderView.invalidate()
                }
            }
            true
        }
        runCatching {
            vto.addOnPreDrawListener(listener)
            closedRootListeners[root] = vto to listener
        }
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
            if (view.background !== existing.wrapper) {
                existing.wrapper.updateUnderlying(view.background)
                view.background = existing.wrapper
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
        val preDrawListener = ViewTreeObserver.OnPreDrawListener {
            if (view.background !== wrapper) {
                wrapper.updateUnderlying(view.background)
                view.background = wrapper
            }
            if (wrapper.needsRedraw()) {
                view.invalidate()
            }
            true
        }
        runCatching {
            val vto = view.viewTreeObserver
            if (vto.isAlive) {
                vto.addOnPreDrawListener(preDrawListener)
            }
        }
        view.background = wrapper
        openFolders[view] = OpenFolderEntry(wrapper = wrapper, preDrawListener = preDrawListener)
        requestWallpaperIfNeeded(view)
        view.invalidate()
    }

    fun detachOpenFolder(view: View) {
        val entry = openFolders.remove(view) ?: return
        runCatching {
            val vto = view.viewTreeObserver
            if (vto.isAlive) {
                vto.removeOnPreDrawListener(entry.preDrawListener)
            }
        }
        if (view.background === entry.wrapper) {
            view.background = entry.wrapper.underlyingDrawable
        }
        entry.wrapper.release()
    }

    fun detachClosedFolder(view: View) {
        closedFolders.remove(view)?.painter?.release()
        if (closedFolders.isEmpty() && closedRootListeners.isNotEmpty()) {
            closedRootListeners.values.toList().forEach { (vto, listener) ->
                runCatching {
                    if (vto.isAlive) vto.removeOnPreDrawListener(listener)
                }
            }
            closedRootListeners.clear()
        }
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
        private val scratchLoc = IntArray(2)
        private val drawScale = FloatArray(2)
        private val scratchScale = FloatArray(2)
        private var drawableAlpha = 255

        @Volatile
        private var lastShouldDraw = false

        @Volatile
        private var lastDrewBlur = false

        @Volatile
        private var lastUsedSnapshot = false

        @Volatile
        private var lastWinX = Int.MIN_VALUE

        @Volatile
        private var lastWinY = Int.MIN_VALUE

        @Volatile
        private var lastScaleX = 1f

        @Volatile
        private var lastScaleY = 1f

        val underlyingDrawable: Drawable?
            get() = underlying

        fun updateUnderlying(newUnderlying: Drawable?) {
            if (newUnderlying === this) return
            underlying = newUnderlying
        }

        fun needsRedraw(): Boolean {
            val host = hostRef.get() ?: return false
            if (host.width <= 0 || host.height <= 0 || !host.isAttachedToWindow) return false
            if (host.background !== this) return true
            if (!isEnabledProvider()) {
                return lastDrewBlur
            }
            val (displayW, displayH) = BackdropGeometry.readDisplaySize(host.context)
            val shouldDrawNow = shouldDrawOpenFolderBlur(host, displayW, displayH)
            if (shouldDrawNow != lastShouldDraw) {
                return true
            }
            if (!shouldDrawNow) return false

            host.getLocationInWindow(scratchLoc)
            computeEffectiveScale(host, scratchScale)
            if (lastWinX == Int.MIN_VALUE ||
                abs(scratchLoc[0] - lastWinX) >= POSITION_DELTA_PX ||
                abs(scratchLoc[1] - lastWinY) >= POSITION_DELTA_PX ||
                abs(scratchScale[0] - lastScaleX) > SCALE_DELTA_EPSILON ||
                abs(scratchScale[1] - lastScaleY) > SCALE_DELTA_EPSILON
            ) {
                return true
            }
            if (!lastUsedSnapshot && wallpaperProvider.getCached(displayW, displayH) != null) {
                return true
            }
            return false
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            underlying?.bounds = bounds
        }

        override fun draw(canvas: Canvas) {
            val host = hostRef.get() ?: return
            if (!isEnabledProvider()) {
                lastShouldDraw = false
                lastDrewBlur = false
                lastUsedSnapshot = false
                underlying?.let { bg ->
                    bg.bounds = bounds
                    bg.draw(canvas)
                }
                return
            }
            if (host.width <= 0 || host.height <= 0 || !host.isAttachedToWindow) {
                lastShouldDraw = false
                lastDrewBlur = false
                return
            }

            val (displayW, displayH) = BackdropGeometry.readDisplaySize(host.context)
            if (!shouldDrawOpenFolderBlur(host, displayW, displayH)) {
                lastShouldDraw = false
                lastDrewBlur = false
                lastUsedSnapshot = false
                underlying?.let { bg ->
                    bg.bounds = bounds
                    bg.draw(canvas)
                }
                return
            }
            lastShouldDraw = true

            val visAlpha = (drawableAlpha / 255f).coerceIn(0f, 1f)
            cardRect.set(0f, 0f, host.width.toFloat(), host.height.toFloat())
            val cornerRadius = min(OPEN_FOLDER_RADIUS_DP * density, min(cardRect.width(), cardRect.height()) * 0.22f)
            val tintColor = BackdropGeometry.blurTintForMode(host.context)
            val fallbackTint = BackdropGeometry.fallbackTintForMode(host.context)
            val strokeColor = BackdropGeometry.strokeForMode(host.context)
            val opacity = opacityProvider().coerceIn(0f, 1f)

            host.getLocationInWindow(windowLoc)
            computeEffectiveScale(host, drawScale)
            val effScaleX = drawScale[0]
            val effScaleY = drawScale[1]
            lastWinX = windowLoc[0]
            lastWinY = windowLoc[1]
            lastScaleX = effScaleX
            lastScaleY = effScaleY

            wallpaperProvider.refreshIfWallpaperChanged(host.context)
            val snapshot = wallpaperProvider.getCached(displayW, displayH)
            var drewBlur = false
            if (snapshot != null && !snapshot.bitmap.isRecycled) {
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
                    if (effScaleX > MIN_SCALE_FOR_MATRIX && effScaleY > MIN_SCALE_FOR_MATRIX &&
                        (abs(effScaleX - 1f) > SCALE_MATRIX_EPSILON || abs(effScaleY - 1f) > SCALE_MATRIX_EPSILON)
                    ) {
                        shaderMatrix.postScale(1f / effScaleX, 1f / effScaleY)
                    }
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
            lastDrewBlur = true
            lastUsedSnapshot = drewBlur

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
        private const val FULL_SCREEN_WIDTH_RATIO = 0.97f
        private const val FULL_SCREEN_HEIGHT_RATIO = 0.82f
        private const val USABLE_SCREEN_WIDTH_RATIO = 0.97f
        private const val USABLE_SCREEN_HEIGHT_RATIO = 0.82f
        private const val POSITION_DELTA_PX = 2
        private const val SCALE_DELTA_EPSILON = 0.01f
        private const val SCALE_MATRIX_EPSILON = 0.005f
        private const val MIN_SCALE_FOR_MATRIX = 0.05f

        private fun isDisallowedActivity(context: Context?): Boolean {
            val activity = HomeDockBackdropController.findActivity(context) ?: return false
            val actName = activity.javaClass.name
            return actName.contains("Recents", ignoreCase = true) ||
                actName.contains("Overview", ignoreCase = true)
        }

        private fun computeEffectiveScale(view: View, out: FloatArray) {
            var sx = 1f
            var sy = 1f
            var current: View? = view
            var depth = 0
            while (current != null && depth < 12) {
                sx *= current.scaleX
                sy *= current.scaleY
                current = current.parent as? View
                depth += 1
            }
            out[0] = sx
            out[1] = sy
        }

        private fun isRectOnScreen(
            winX: Int,
            winY: Int,
            effWidth: Float,
            effHeight: Float,
            displayW: Int,
            displayH: Int,
        ): Boolean {
            if (displayW <= 0 || displayH <= 0) return true
            return winX + effWidth > 0f &&
                winX < displayW.toFloat() &&
                winY + effHeight > 0f &&
                winY < displayH.toFloat()
        }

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

        private fun hasVisibleChild(group: ViewGroup): Boolean {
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
            if (isDisallowedActivity(host.context)) return false
            // Reject full-screen or workspace-sized overlays (including 3-button nav insets)
            // so blur never leaks onto the Home screen.
            if (displayW > 0 && displayH > 0 &&
                host.width >= displayW * FULL_SCREEN_WIDTH_RATIO &&
                host.height >= displayH * FULL_SCREEN_HEIGHT_RATIO
            ) {
                return false
            }
            val (usableW, usableH) = BackdropGeometry.readUsableDisplaySize(host.context)
            if (usableW > 0 && usableH > 0 &&
                host.width >= usableW * USABLE_SCREEN_WIDTH_RATIO &&
                host.height >= usableH * USABLE_SCREEN_HEIGHT_RATIO
            ) {
                return false
            }
            if (host is ViewGroup && !hasVisibleChild(host)) {
                return false
            }
            return true
        }
    }
}
