package com.example.hook

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.View
import android.view.ViewTreeObserver
import com.example.data.BlurConfig
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

/**
 * Renders pixel-aligned frosted-glass blurred-wallpaper backdrops for lockscreen
 * [NotificationBackgroundView] instances belonging to [ExpandableNotificationRow].
 *
 * Strictly preserves Samsung's `NotificationBackgroundView.mBackground` (`RippleDrawable` whose
 * layer 0 is directly cast to `GradientDrawable` in One UI 6.1) — never replaces or mutates it.
 * Instead, [NotificationHooks] invokes [drawIfActive] before `NotificationBackgroundView.onDraw`
 * and skips the native fill when `true` is returned, restoring Samsung's exact native card
 * immediately when disabled, pulling down the shade, unlocking, entering AOD, or expanding.
 */
internal class NotificationBackdropController(
    private val wallpaperProvider: WallpaperBlurProvider,
) {
    internal data class DrawParams(
        val background: Drawable,
        val onKeyguard: Boolean,
        val dimmed: Boolean,
        val isPinned: Boolean,
        val expandAnimationRunning: Boolean,
        val clipTop: Int,
        val clipBottom: Int,
        val actualHeight: Int,
        val actualWidth: Int,
        val bottomIsRounded: Boolean,
        val bottomAmountClips: Boolean,
        val cornerRadii: FloatArray?,
        val tintColor: Int,
        val bgTint: Int,
        val drawableAlpha: Int,
    )

    private class ViewState(
        var isOnKeyguard: Boolean = false,
        var lastDrawnActive: Boolean = false,
        var hasLastMatrix: Boolean = false,
        val lastMatrix: FloatArray = FloatArray(9),
        var painter: BackdropGeometry.GlassRoundRectPainter? = null,
        var painterDensity: Float = -1f,
    )

    private val trackedViews = WeakHashMap<View, ViewState>()
    private var hostContextRef: WeakReference<Context>? = null
    private var preDrawAttachedTo: WeakReference<ViewTreeObserver>? = null

    private var config: BlurConfig = BlurConfig()
    private var isKeyguardState: Boolean = true
    private var isAodOrHiddenState: Boolean = false
    private var isDozing: Boolean = false
    private var isBlurReduced: Boolean = false
    private var isWhiteWallpaper: Boolean = false
    private var darkAmount: Float = 0f

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val pressedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val cardRect = RectF()
    private val cardPath = Path()
    private val resolvedRadii = FloatArray(8)
    private val localToWindow = Matrix()
    private val windowToLocal = Matrix()
    private val bitmapToWindow = Matrix()
    private val shaderMatrix = Matrix()
    private val scratchMatrix = Matrix()
    private val scratchValues = FloatArray(9)

    private val loggedFirstDraw = AtomicBoolean(false)
    private val loggedUndimmedKeyguard = AtomicBoolean(false)

    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            trackedViews[v]?.hasLastMatrix = false
            updatePreDrawSubscription()
            if (isGloballyActive()) {
                v.invalidate()
            }
        }

        override fun onViewDetachedFromWindow(v: View) {
            trackedViews[v]?.let { state ->
                state.hasLastMatrix = false
                state.lastDrawnActive = false
                state.painter?.release()
                state.painter = null
            }
            updatePreDrawSubscription()
        }
    }

    private val preDrawListener = ViewTreeObserver.OnPreDrawListener {
        try {
            if (!isGloballyActive()) {
                detachPreDraw()
                return@OnPreDrawListener true
            }
            val snapshot = trackedViews.entries.toList()
            for ((view, state) in snapshot) {
                if (!state.lastDrawnActive ||
                    !view.isAttachedToWindow ||
                    view.visibility != View.VISIBLE ||
                    view.width <= 0 ||
                    view.height <= 0
                ) {
                    continue
                }
                scratchMatrix.reset()
                view.transformMatrixToGlobal(scratchMatrix)
                scratchMatrix.getValues(scratchValues)
                if (!state.hasLastMatrix || !transformsNearlyEqual(scratchValues, state.lastMatrix)) {
                    System.arraycopy(scratchValues, 0, state.lastMatrix, 0, 9)
                    state.hasLastMatrix = true
                    view.invalidate()
                }
            }
        } catch (_: Throwable) {
            // Never disrupt SystemUI rendering.
        }
        true
    }

    fun setHostContext(context: Context) {
        hostContextRef = WeakReference(context)
    }

    fun hasAttachedViews(): Boolean = trackedViews.keys.any { it.isAttachedToWindow }

    fun isGloballyActive(): Boolean {
        return config.notificationBlurEnabled &&
            isKeyguardState &&
            !isAodOrHiddenState &&
            !isDozing &&
            darkAmount <= BackdropGeometry.AOD_DARK_AMOUNT_THRESHOLD
    }

    fun updateConfig(newConfig: BlurConfig) {
        val changed = config.notificationBlurEnabled != newConfig.notificationBlurEnabled ||
            abs(config.notificationBlurOpacity - newConfig.notificationBlurOpacity) > 0.002f
        config = newConfig
        if (changed) {
            invalidateAll(requestWallpaperIfMissing = isGloballyActive())
        }
    }

    fun updateKeyguardState(onKeyguard: Boolean) {
        if (isKeyguardState != onKeyguard) {
            isKeyguardState = onKeyguard
            invalidateAll(requestWallpaperIfMissing = onKeyguard && isGloballyActive())
        }
    }

    fun updateDarkAmount(amount: Float) {
        val wasAod = darkAmount > BackdropGeometry.AOD_DARK_AMOUNT_THRESHOLD
        val nowAod = amount > BackdropGeometry.AOD_DARK_AMOUNT_THRESHOLD
        darkAmount = amount
        if (wasAod != nowAod) {
            invalidateAll(requestWallpaperIfMissing = !nowAod && isGloballyActive())
        }
    }

    fun updateDozing(dozing: Boolean) {
        if (isDozing != dozing) {
            isDozing = dozing
            invalidateAll(requestWallpaperIfMissing = !dozing && isGloballyActive())
        }
    }

    fun updatePageState(aodOrHidden: Boolean) {
        if (isAodOrHiddenState != aodOrHidden) {
            isAodOrHiddenState = aodOrHidden
            invalidateAll(requestWallpaperIfMissing = !aodOrHidden && isGloballyActive())
        }
    }

    fun updateBlurReduced(reduced: Boolean) {
        if (isBlurReduced != reduced) {
            isBlurReduced = reduced
            invalidateAll(requestWallpaperIfMissing = !reduced && isGloballyActive())
        }
    }

    fun updateWhiteWallpaper(whiteWallpaper: Boolean) {
        if (isWhiteWallpaper != whiteWallpaper) {
            isWhiteWallpaper = whiteWallpaper
            invalidateAll(requestWallpaperIfMissing = false)
        }
    }

    private val preDrawUpdatePending = java.util.concurrent.atomic.AtomicBoolean(false)

    fun registerView(view: View, onKeyguard: Boolean? = null, deferPreDrawUpdate: Boolean = false) {
        val existing = trackedViews[view]
        val state = if (existing != null) {
            existing
        } else {
            val created = ViewState()
            trackedViews[view] = created
            view.addOnAttachStateChangeListener(attachListener)
            created
        }
        if (onKeyguard != null) {
            state.isOnKeyguard = onKeyguard
        }
        if (deferPreDrawUpdate) {
            schedulePreDrawSubscription(view)
        } else {
            updatePreDrawSubscription()
        }
    }

    private fun schedulePreDrawSubscription(anchor: View) {
        if (!preDrawUpdatePending.compareAndSet(false, true)) return
        anchor.post {
            preDrawUpdatePending.set(false)
            runCatching { updatePreDrawSubscription() }
        }
    }

    fun invalidateView(view: View?) {
        if (view == null) return
        if (view.isAttachedToWindow) {
            view.invalidate()
        }
    }

    fun markInactiveIfTracked(view: View) {
        if (trackedViews.isEmpty()) return
        trackedViews[view]?.let { state ->
            state.lastDrawnActive = false
            state.hasLastMatrix = false
        }
    }

    fun invalidateAll(requestWallpaperIfMissing: Boolean) {
        val active = isGloballyActive()
        val entries = trackedViews.entries.toList()
        if (!active) {
            detachPreDraw()
            for ((_, state) in entries) {
                state.lastDrawnActive = false
                state.hasLastMatrix = false
            }
        }
        var anyAttached = false
        for ((view, _) in entries) {
            if (view.isAttachedToWindow) {
                anyAttached = true
                view.invalidate()
            }
        }
        if (active) {
            updatePreDrawSubscription()
            if (anyAttached && requestWallpaperIfMissing && !isBlurReduced) {
                val hostCtx = hostContextRef?.get() ?: entries.firstOrNull()?.key?.context
                if (hostCtx != null) {
                    val (displayW, displayH) = BackdropGeometry.readDisplaySize(hostCtx)
                    if (displayW > 0 && displayH > 0 &&
                        wallpaperProvider.getCached(displayW, displayH) == null
                    ) {
                        wallpaperProvider.loadAsync(hostCtx, displayW, displayH) { loaded ->
                            if (loaded != null && isGloballyActive()) {
                                invalidateAll(requestWallpaperIfMissing = false)
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Draws the frosted-glass notification backdrop when active on the lockscreen.
     * Returns `true` when drawn so the caller can skip the native `mBackground.draw(canvas)`.
     */
    fun drawIfActive(view: View, canvas: Canvas, params: DrawParams): Boolean {
        if (!isGloballyActive() ||
            !params.onKeyguard ||
            params.isPinned ||
            params.expandAnimationRunning
        ) {
            markInactiveIfTracked(view)
            return false
        }
        if (!params.dimmed) {
            if (loggedUndimmedKeyguard.compareAndSet(false, true)) {
                XposedBridge.log(
                    "$LOG_TAG: Skipping undimmed notification on keyguard " +
                        "(shade_locked/expanded; w=${view.width}, h=${view.height})",
                )
            }
            markInactiveIfTracked(view)
            return false
        }

        val actualHeight = if (params.actualHeight > -1) params.actualHeight else view.height
        if (actualHeight <= 0 || params.clipTop + params.clipBottom >= actualHeight) {
            markInactiveIfTracked(view)
            return false
        }
        var bottom = actualHeight
        if (params.bottomIsRounded && params.bottomAmountClips) {
            bottom -= params.clipBottom
        }
        if (bottom <= 0) {
            markInactiveIfTracked(view)
            return false
        }
        val viewWidth = view.width
        val targetWidth = if (params.actualWidth > -1) params.actualWidth else viewWidth
        if (viewWidth <= 0 || targetWidth <= 0) {
            markInactiveIfTracked(view)
            return false
        }
        val isRtl = view.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val left = if (isRtl) viewWidth - targetWidth else 0
        val right = if (isRtl) viewWidth else targetWidth
        if (right <= left) {
            markInactiveIfTracked(view)
            return false
        }

        registerView(view, onKeyguard = true, deferPreDrawUpdate = true)
        val state = trackedViews[view]
        val density = view.resources.displayMetrics.density
        val painter = obtainPainter(state, density)
        val opacity = config.notificationBlurOpacity.coerceIn(0f, 1f)

        resolveCornerRadii(params.cornerRadii, params.background, density, resolvedRadii)
        cardRect.set(left.toFloat(), 0f, right.toFloat(), bottom.toFloat())
        cardPath.reset()
        cardPath.addRoundRect(cardRect, resolvedRadii, Path.Direction.CW)

        // Keep native RippleDrawable bounds in sync without invoking redundant invalidations.
        val prevBounds = params.background.bounds
        if (prevBounds.left != left || prevBounds.top != 0 ||
            prevBounds.right != right || prevBounds.bottom != bottom
        ) {
            params.background.setBounds(left, 0, right, bottom)
        }

        val hostCtx = hostContextRef?.get() ?: view.context
        val blurTintBase = BackdropGeometry.blurTintForMode(hostCtx)
        val fallbackTintBase = BackdropGeometry.fallbackTintForMode(hostCtx)
        val strokeBase = BackdropGeometry.strokeForMode(hostCtx)

        val (displayW, displayH) = BackdropGeometry.readDisplaySize(hostCtx)
        val snapshot = if (isBlurReduced) null else wallpaperProvider.getCached(displayW, displayH)
        val bmp = snapshot?.bitmap?.takeIf { !it.isRecycled && snapshot.isPreBlurred }

        var drewPreBlurred = false
        val saveCount = canvas.save()
        try {
            canvas.clipRect(
                0f,
                params.clipTop.toFloat(),
                viewWidth.toFloat(),
                (actualHeight - params.clipBottom).toFloat(),
            )
            if (bmp != null && snapshot != null) {
                val refW = snapshot.displayWidth.takeIf { it > 0 } ?: displayW
                val refH = snapshot.displayHeight.takeIf { it > 0 } ?: displayH
                localToWindow.reset()
                view.transformMatrixToGlobal(localToWindow)
                if (localToWindow.invert(windowToLocal) &&
                    BackdropGeometry.computeCenterCropMatrix(
                        bitmapWidth = bmp.width,
                        bitmapHeight = bmp.height,
                        displayWidth = refW,
                        displayHeight = refH,
                        winX = 0f,
                        winY = 0f,
                        outMatrix = bitmapToWindow,
                    )
                ) {
                    shaderMatrix.set(bitmapToWindow)
                    shaderMatrix.postConcat(windowToLocal)
                    painter.drawPath(
                        canvas = canvas,
                        path = cardPath,
                        blurredBitmap = bmp,
                        shaderMatrix = shaderMatrix,
                        tintColor = blurTintBase,
                        strokeColor = strokeBase,
                        tintOpacity = opacity,
                        visibilityAlpha = 1f,
                    )
                    if (state != null) {
                        localToWindow.getValues(state.lastMatrix)
                        state.hasLastMatrix = true
                    }
                    drewPreBlurred = true
                }
            }

            if (!drewPreBlurred) {
                fillPaint.color = BackdropGeometry.scaleColorAlpha(fallbackTintBase, 0.28f + 0.55f * opacity)
                canvas.drawPath(cardPath, fillPaint)
                if (state != null) {
                    state.hasLastMatrix = false
                }
                if (!isBlurReduced && snapshot == null && displayW > 0 && displayH > 0) {
                    wallpaperProvider.loadAsync(hostCtx, displayW, displayH) { loaded ->
                        if (loaded != null && isGloballyActive()) {
                            invalidateAll(requestWallpaperIfMissing = false)
                        }
                    }
                }
            }

            if (isPressedState(view, params.background)) {
                pressedPaint.color = PRESSED_LIGHT_CARD
                canvas.drawPath(cardPath, pressedPaint)
            }
        } finally {
            canvas.restoreToCount(saveCount)
        }

        if (state != null) {
            state.lastDrawnActive = true
        }
        if (preDrawAttachedTo?.get()?.isAlive != true) {
            schedulePreDrawSubscription(view)
        }

        if (loggedFirstDraw.compareAndSet(false, true)) {
            XposedBridge.log(
                "$LOG_TAG: Notification blur applied (${right - left}x$bottom, " +
                    "onKeyguard=${params.onKeyguard}, dimmed=${params.dimmed}, " +
                    "bgTint=0x${Integer.toHexString(params.bgTint)}, " +
                    "tintColor=0x${Integer.toHexString(params.tintColor)}, " +
                    "nativeAlpha=${params.drawableAlpha}, " +
                    "radii=${resolvedRadii[0].toInt()}/${resolvedRadii[4].toInt()}, " +
                    "opacity=$opacity, tintAlpha=${BackdropGeometry.opacityToAlpha(opacity)}, " +
                    "lightCard=true, preBlurred=$drewPreBlurred)",
            )
        }
        return true
    }

    private fun obtainPainter(
        state: ViewState?,
        density: Float,
    ): BackdropGeometry.GlassRoundRectPainter {
        val strokeWidth = max(1f, density)
        strokePaint.strokeWidth = strokeWidth
        if (state == null) {
            return BackdropGeometry.GlassRoundRectPainter(strokeWidth)
        }
        val current = state.painter
        if (current != null && abs(state.painterDensity - density) <= 0.01f) {
            return current
        }
        current?.release()
        state.painterDensity = density
        return BackdropGeometry.GlassRoundRectPainter(strokeWidth).also { state.painter = it }
    }

    private fun resolveCornerRadii(
        fieldRadii: FloatArray?,
        background: Drawable,
        density: Float,
        out: FloatArray,
    ) {
        if (fieldRadii != null && fieldRadii.size == 8 && hasPositiveRadius(fieldRadii)) {
            System.arraycopy(fieldRadii, 0, out, 0, 8)
            return
        }
        val gd = extractGradientDrawable(background)
        val gdRadii = gd?.cornerRadii
        if (gdRadii != null && gdRadii.size == 8 && hasPositiveRadius(gdRadii)) {
            System.arraycopy(gdRadii, 0, out, 0, 8)
            return
        }
        val uniform = gd?.cornerRadius?.takeIf { it > 0.01f } ?: (DEFAULT_CORNER_RADIUS_DP * density)
        out.fill(uniform)
    }

    private fun hasPositiveRadius(radii: FloatArray): Boolean {
        for (i in radii.indices) {
            if (radii[i] > 0.01f) return true
        }
        return false
    }

    private fun extractGradientDrawable(background: Drawable): GradientDrawable? {
        val layer = background as? LayerDrawable ?: return background as? GradientDrawable
        if (layer.numberOfLayers <= 0) return null
        return layer.getDrawable(0) as? GradientDrawable
    }

    private fun isPressedState(view: View, background: Drawable): Boolean {
        if (view.isPressed) return true
        if (!background.isStateful) return false
        val states = background.state
        for (i in states.indices) {
            if (states[i] == android.R.attr.state_pressed) return true
        }
        return false
    }

    private fun updatePreDrawSubscription() {
        if (!isGloballyActive()) {
            detachPreDraw()
            return
        }
        val existing = preDrawAttachedTo?.get()
        if (existing != null && existing.isAlive) {
            if (!hasAttachedViews()) {
                detachPreDraw()
            }
            return
        }
        val anchor = trackedViews.keys.firstOrNull { it.isAttachedToWindow } ?: return
        val vto = anchor.viewTreeObserver
        if (vto.isAlive) {
            vto.addOnPreDrawListener(preDrawListener)
            preDrawAttachedTo = WeakReference(vto)
        }
    }

    private fun detachPreDraw() {
        val vto = preDrawAttachedTo?.get()
        if (vto != null && vto.isAlive) {
            vto.removeOnPreDrawListener(preDrawListener)
        }
        preDrawAttachedTo = null
    }

    private fun transformsNearlyEqual(a: FloatArray, b: FloatArray): Boolean {
        return abs(a[Matrix.MTRANS_X] - b[Matrix.MTRANS_X]) <= 0.5f &&
            abs(a[Matrix.MTRANS_Y] - b[Matrix.MTRANS_Y]) <= 0.5f &&
            abs(a[Matrix.MSCALE_X] - b[Matrix.MSCALE_X]) <= 0.002f &&
            abs(a[Matrix.MSCALE_Y] - b[Matrix.MSCALE_Y]) <= 0.002f &&
            abs(a[Matrix.MSKEW_X] - b[Matrix.MSKEW_X]) <= 0.002f &&
            abs(a[Matrix.MSKEW_Y] - b[Matrix.MSKEW_Y]) <= 0.002f
    }

    companion object {
        private const val LOG_TAG = "LockBlur"
        private const val DEFAULT_CORNER_RADIUS_DP = 24f
        private val PRESSED_LIGHT_CARD = Color.argb(26, 0, 0, 0)
    }
}
