package com.example.hook

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import android.view.ViewTreeObserver
import android.widget.TextView
import com.example.data.PrefsContract
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Applies live frosted-glass wallpaper blur to closed folders (`FolderIconView`) across both
 * Home screen and App drawer by drawing a One UI squircle behind Samsung's preview icons and
 * original folder plate in `IconView.onDraw` without removing the native folder color.
 *
 * Open folder popup frames (`OpenFolderFRView`) intentionally keep no module blur backdrop.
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
        closedFolders.keys.toList().forEach { view ->
            view.invalidate()
        }
    }

    /**
     * Called when a closed [FolderIconView] attaches or re-attaches (for example after being
     * dragged from App drawer to Home screen) so its PreDraw tracker is always active and its
     * HWUI display list is re-recorded with the frosted squircle backdrop.
     */
    fun attachOrRefreshClosedFolder(view: View) {
        if (!enabled) return
        val density = view.resources.displayMetrics.density
        val strokePx = max(1f, density * 0.85f)
        val state = getOrCreateClosedFolderState(view, strokePx)
        state.lastRenderedBlur = false
        state.lastWinX = Int.MIN_VALUE
        state.lastWinY = Int.MIN_VALUE
        if (view.isAttachedToWindow) {
            ensureClosedFolderPreDrawListener(view)
        }
        view.invalidate()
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
        val density = view.resources.displayMetrics.density
        val strokePx = max(1f, density * 0.85f)
        // Always register the folder so PreDraw can re-invalidate once layout/alpha settles
        // after App drawer <-> Home screen drag transitions.
        val state = getOrCreateClosedFolderState(view, strokePx)
        if (view.isAttachedToWindow) {
            ensureClosedFolderPreDrawListener(view)
        }

        if (view.width <= 0 || view.height <= 0 ||
            !isHierarchyVisible(view) ||
            isDisallowedActivity(view.context)
        ) {
            state.lastRenderedBlur = false
            return
        }

        if (!computeClosedFolderRect(view, closedRect)) {
            state.lastRenderedBlur = false
            return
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

    private fun getOrCreateClosedFolderState(view: View, strokePx: Float): ClosedFolderState {
        // Each closed folder owns its own GlassRoundRectPainter/BitmapShader so HWUI display-list
        // replay never lets one folder's shader.setLocalMatrix() clobber another folder.
        val existingState = closedFolders[view]
        if (existingState != null && existingState.strokePx == strokePx) {
            return existingState
        }
        existingState?.painter?.release()
        return ClosedFolderState(
            painter = BackdropGeometry.GlassRoundRectPainter(strokePx),
            strokePx = strokePx,
        ).also { closedFolders[view] = it }
    }

    private fun ensureClosedFolderPreDrawListener(view: View) {
        val root = view.rootView ?: return
        val vto = root.viewTreeObserver
        if (!vto.isAlive) return
        val existing = closedRootListeners[root]
        if (existing != null && existing.first === vto && existing.first.isAlive) return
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

    companion object {
        private const val METHOD_ICON_SIZE = "iconSize"
        private const val FALLBACK_FOLDER_ICON_RATIO = 0.70f
        private const val MAX_CLOSED_FOLDER_DP = 120f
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

        /**
         * Checks only `View.VISIBLE` along the view hierarchy (without rejecting low alpha or
         * scale during drag/fade transitions) so HWUI display lists and drag snapshots keep the
         * frosted squircle blur while fading smoothly with the folder.
         */
        private fun isHierarchyVisible(view: View): Boolean {
            var current: View? = view
            var depth = 0
            while (current != null && depth < 12) {
                if (current.visibility != View.VISIBLE) {
                    return false
                }
                current = current.parent as? View
                depth += 1
            }
            return true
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
    }
}
