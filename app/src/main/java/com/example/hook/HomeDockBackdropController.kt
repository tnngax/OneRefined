package com.example.hook

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import com.example.data.PrefsContract
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Applies an iOS 18-style frosted-glass pill backdrop to One UI Home's verified
 * [com.honeyspace.ui.honeypots.hotseat.presentation.HotseatContainer] without adding child views
 * or calling View.setTag() on Samsung views.
 *
 * Strictly guards against drawing inside RecentsActivity / overview / app drawer / Finder states
 * by inspecting both the host Activity name and verified field HotseatViewModel.m0 (HoneyState).
 */
internal class HomeDockBackdropController(
    private val wallpaperProvider: WallpaperBlurProvider,
) {
    @Volatile
    private var enabled: Boolean = PrefsContract.DEFAULT_HOME_DOCK_ENABLED

    @Volatile
    private var opacity: Float = PrefsContract.DEFAULT_HOME_DOCK_OPACITY

    private val trackedContainers = WeakHashMap<ViewGroup, DockEntry>()

    private class DockEntry(
        val containerRef: WeakReference<ViewGroup>,
        val wrapper: DockBackdropDrawable,
        val layoutListener: View.OnLayoutChangeListener,
        val preDrawListener: ViewTreeObserver.OnPreDrawListener,
        val reconcileCallbacks: MutableList<Runnable> = ArrayList(3),
    )

    fun updateSettings(enabled: Boolean, opacity: Float) {
        val clamped = opacity.coerceIn(0f, 1f)
        this.enabled = enabled
        this.opacity = clamped
        snapshotContainers().forEach { entry ->
            val view = entry.containerRef.get() ?: return@forEach
            entry.wrapper.syncVisibility()
            view.invalidate()
        }
    }

    fun invalidateAll() {
        snapshotContainers().forEach { entry ->
            val view = entry.containerRef.get() ?: return@forEach
            entry.wrapper.syncVisibility()
            view.invalidate()
        }
    }

    fun invalidateIfNeeded(container: ViewGroup) {
        val entry = trackedContainers[container] ?: return
        if (container.background !== entry.wrapper) {
            entry.wrapper.updateUnderlying(container.background)
            container.background = entry.wrapper
        }
        if (entry.wrapper.needsRedraw()) {
            entry.wrapper.syncVisibility()
            container.invalidate()
        }
    }

    fun onExternalTransition() {
        snapshotContainers().forEach { entry ->
            val view = entry.containerRef.get() ?: return@forEach
            cancelReconcileCallbacks(view, entry)
            if (view.background !== entry.wrapper) {
                entry.wrapper.updateUnderlying(view.background)
                view.background = entry.wrapper
            }
            entry.wrapper.syncVisibility()
            view.invalidate()
            if (!entry.wrapper.isRenderedVisible || entry.wrapper.needsRedraw()) {
                for (delayMs in RECONCILE_DELAYS_MS) {
                    val runnable = Runnable {
                        val live = entry.containerRef.get() ?: return@Runnable
                        if (trackedContainers[live] !== entry || !live.isAttachedToWindow) {
                            return@Runnable
                        }
                        if (live.background !== entry.wrapper) {
                            entry.wrapper.updateUnderlying(live.background)
                            live.background = entry.wrapper
                        }
                        if (!entry.wrapper.isRenderedVisible || entry.wrapper.needsRedraw()) {
                            entry.wrapper.syncVisibility()
                            live.invalidate()
                        }
                    }
                    entry.reconcileCallbacks.add(runnable)
                    view.postDelayed(runnable, delayMs)
                }
            }
        }
    }

    fun attach(container: ViewGroup) {
        val existing = trackedContainers[container]
        if (existing != null) {
            if (container.background !== existing.wrapper) {
                existing.wrapper.updateUnderlying(container.background)
                container.background = existing.wrapper
            }
            existing.wrapper.syncVisibility()
            container.invalidate()
            return
        }

        val wrapper = DockBackdropDrawable(
            container = container,
            underlying = container.background,
            wallpaperProvider = wallpaperProvider,
            isEnabledProvider = { enabled },
            opacityProvider = { opacity },
        )
        val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            wrapper.syncVisibility()
            container.invalidate()
        }
        val preDrawListener = ViewTreeObserver.OnPreDrawListener {
            if (container.background !== wrapper) {
                wrapper.updateUnderlying(container.background)
                container.background = wrapper
            }
            if (wrapper.needsRedraw()) {
                wrapper.syncVisibility()
                container.invalidate()
            }
            true
        }
        container.addOnLayoutChangeListener(layoutListener)
        runCatching {
            val vto = container.viewTreeObserver
            if (vto.isAlive) {
                vto.addOnPreDrawListener(preDrawListener)
            }
        }
        container.background = wrapper
        trackedContainers[container] = DockEntry(
            containerRef = WeakReference(container),
            wrapper = wrapper,
            layoutListener = layoutListener,
            preDrawListener = preDrawListener,
        )
        requestWallpaperIfNeeded(container)
        wrapper.syncVisibility()
        container.invalidate()
    }

    fun refresh(container: ViewGroup) {
        val existing = trackedContainers[container]
        if (existing == null) {
            attach(container)
            return
        }
        if (container.background !== existing.wrapper) {
            existing.wrapper.updateUnderlying(container.background)
            container.background = existing.wrapper
        }
        existing.wrapper.syncVisibility()
        container.invalidate()
    }

    fun detach(container: ViewGroup) {
        val entry = trackedContainers.remove(container) ?: return
        cancelReconcileCallbacks(container, entry)
        runCatching { container.removeOnLayoutChangeListener(entry.layoutListener) }
        runCatching {
            val vto = container.viewTreeObserver
            if (vto.isAlive) {
                vto.removeOnPreDrawListener(entry.preDrawListener)
            }
        }
        if (container.background === entry.wrapper) {
            container.background = entry.wrapper.underlyingDrawable
        }
        entry.wrapper.release()
    }

    private fun cancelReconcileCallbacks(view: View, entry: DockEntry) {
        if (entry.reconcileCallbacks.isEmpty()) return
        for (callback in entry.reconcileCallbacks) {
            view.removeCallbacks(callback)
        }
        entry.reconcileCallbacks.clear()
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

    private fun snapshotContainers(): List<DockEntry> {
        return trackedContainers.values.toList()
    }

    private class DockBackdropDrawable(
        container: ViewGroup,
        private var underlying: Drawable?,
        private val wallpaperProvider: WallpaperBlurProvider,
        private val isEnabledProvider: () -> Boolean,
        private val opacityProvider: () -> Float,
    ) : Drawable() {

        private val containerRef = WeakReference(container)
        private val density = container.resources.displayMetrics.density
        private val glassPainter = BackdropGeometry.GlassRoundRectPainter(
            strokeWidthPx = max(1f, density * 0.9f),
        )
        private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val fallbackStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(1f, density * 0.9f)
        }
        private val pillRect = RectF()
        private val unionRect = RectF()
        private val scratchRect = RectF()
        private val shaderMatrix = Matrix()
        private val windowLoc = IntArray(2)
        private var drawableAlpha = 255
        private var blockedSinceMs = 0L

        @Volatile
        private var lastRenderedVisible = false

        @Volatile
        private var lastDrawAttemptedBlocked = false

        @Volatile
        private var lastRenderedNativeAlpha = 0f

        @Volatile
        private var lastUsedSnapshot = false

        val isRenderedVisible: Boolean
            get() = lastRenderedVisible

        val underlyingDrawable: Drawable?
            get() = underlying

        fun updateUnderlying(newUnderlying: Drawable?) {
            if (newUnderlying === this) return
            underlying = newUnderlying
        }

        fun syncVisibility() {
            val container = containerRef.get() ?: return
            if (!isEnabledProvider()) {
                blockedSinceMs = 0L
                return
            }
            val viewModel = readHotseatViewModel(container)
            if (viewModel == null || !isBlockedHoneyState(viewModel)) {
                blockedSinceMs = 0L
            }
        }

        fun needsRedraw(): Boolean {
            val container = containerRef.get() ?: return false
            if (container.width <= 0 || container.height <= 0 || !container.isAttachedToWindow) {
                return false
            }
            if (container.background !== this) return true
            if (!isEnabledProvider()) {
                return lastRenderedVisible
            }
            if (!container.isShown || isDisallowedActivity(container)) {
                return lastRenderedVisible
            }
            val ancestorAlpha = computeEffectiveAncestorAlpha(container)
            val cellLayout = findHotseatCellLayout(container)
            val contentAlpha = computeHotseatContentAlpha(cellLayout)
            if (ancestorAlpha <= MIN_VISIBLE_ALPHA || contentAlpha <= MIN_VISIBLE_ALPHA) {
                return lastRenderedVisible
            }
            val viewModel = readHotseatViewModel(container)
            if (viewModel != null && isTaskbarOrDocked(viewModel)) {
                return lastRenderedVisible
            }
            val isBlockedState = viewModel != null && isBlockedHoneyState(viewModel)
            if (isBlockedState != lastDrawAttemptedBlocked) {
                return true
            }
            if (!isBlockedState && blockedSinceMs != 0L) {
                return true
            }
            val nativeEffectiveAlpha = ancestorAlpha * contentAlpha
            val isNativeFading = nativeEffectiveAlpha < NATIVE_FADE_THRESHOLD
            val shouldDrawNow = if (isBlockedState && !isNativeFading) {
                val startMs = blockedSinceMs
                startMs == 0L || computeBlockedStateAlpha(SystemClock.uptimeMillis() - startMs) > 0.01f
            } else {
                true
            }
            if (shouldDrawNow != lastRenderedVisible) {
                return true
            }
            if (lastRenderedVisible && abs(nativeEffectiveAlpha - lastRenderedNativeAlpha) > 0.02f) {
                return true
            }
            if (lastRenderedVisible && !lastUsedSnapshot) {
                val (displayW, displayH) = BackdropGeometry.readDisplaySize(container.context)
                if (wallpaperProvider.getCached(displayW, displayH) != null) {
                    return true
                }
            }
            return false
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            underlying?.bounds = bounds
        }

        override fun draw(canvas: Canvas) {
            underlying?.let { bg ->
                bg.bounds = bounds
                bg.draw(canvas)
            }

            lastRenderedVisible = false
            val container = containerRef.get() ?: return
            if (!isEnabledProvider()) {
                blockedSinceMs = 0L
                lastDrawAttemptedBlocked = false
                lastRenderedNativeAlpha = 0f
                return
            }
            if (container.width <= 0 || container.height <= 0 || !container.isShown) {
                lastDrawAttemptedBlocked = false
                lastRenderedNativeAlpha = 0f
                return
            }
            if (isDisallowedActivity(container)) {
                blockedSinceMs = 0L
                lastDrawAttemptedBlocked = false
                lastRenderedNativeAlpha = 0f
                return
            }
            val ancestorAlpha = computeEffectiveAncestorAlpha(container)
            val viewModel = readHotseatViewModel(container)
            val isBlockedState = viewModel != null && isBlockedHoneyState(viewModel)
            if (ancestorAlpha <= MIN_VISIBLE_ALPHA) {
                blockedSinceMs = 0L
                lastDrawAttemptedBlocked = isBlockedState
                lastRenderedNativeAlpha = 0f
                return
            }

            if (viewModel != null && isTaskbarOrDocked(viewModel)) {
                blockedSinceMs = 0L
                lastDrawAttemptedBlocked = false
                lastRenderedNativeAlpha = 0f
                return
            }

            val cellLayout = findHotseatCellLayout(container)
            val contentAlpha = computeHotseatContentAlpha(cellLayout)
            if (contentAlpha <= MIN_VISIBLE_ALPHA) {
                blockedSinceMs = 0L
                lastDrawAttemptedBlocked = isBlockedState
                lastRenderedNativeAlpha = 0f
                return
            }

            val nativeEffectiveAlpha = ancestorAlpha * contentAlpha
            val isNativeFading = nativeEffectiveAlpha < NATIVE_FADE_THRESHOLD
            val nowMs = SystemClock.uptimeMillis()
            val blockedResult = if (isBlockedState && !isNativeFading) {
                val startMs = if (blockedSinceMs == 0L) nowMs else blockedSinceMs
                blockedSinceMs = startMs
                computeBlockedStateAlpha(nowMs - startMs)
            } else {
                blockedSinceMs = 0L
                1f
            }
            lastDrawAttemptedBlocked = isBlockedState
            lastRenderedNativeAlpha = nativeEffectiveAlpha
            if (blockedResult <= 0.01f) return
            if (isBlockedState && !isNativeFading) {
                container.postInvalidateOnAnimation()
            }

            if (!computeDockPillRect(container, cellLayout, pillRect)) return

            val opacity = opacityProvider().coerceIn(0f, 1f)
            // Do not multiply ancestorAlpha/container.alpha here; Android applies view alpha once to background + children.
            val visAlpha = ((drawableAlpha / 255f) * contentAlpha * blockedResult).coerceIn(0f, 1f)
            if (visAlpha <= 0.01f) return
            val cornerRadius = min(pillRect.height() * 0.42f, MAX_PILL_RADIUS_DP * density)
            val tintColor = BackdropGeometry.blurTintForMode(container.context)
            val fallbackTint = BackdropGeometry.fallbackTintForMode(container.context)
            val strokeColor = BackdropGeometry.strokeForMode(container.context)

            val (displayW, displayH) = BackdropGeometry.readDisplaySize(container.context)
            wallpaperProvider.refreshIfWallpaperChanged(container.context)
            val snapshot = wallpaperProvider.getCached(displayW, displayH)
            if (snapshot != null && !snapshot.bitmap.isRecycled) {
                container.getLocationInWindow(windowLoc)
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
                        rect = pillRect,
                        cornerRadiusPx = cornerRadius,
                        blurredBitmap = snapshot.bitmap,
                        shaderMatrix = shaderMatrix,
                        tintColor = tintColor,
                        strokeColor = strokeColor,
                        tintOpacity = opacity,
                        visibilityAlpha = visAlpha,
                    )
                    lastRenderedVisible = true
                    lastUsedSnapshot = true
                    return
                }
            }

            wallpaperProvider.loadAsync(container.context, displayW, displayH) { ready ->
                if (ready != null) {
                    containerRef.get()?.invalidate()
                }
            }
            fallbackPaint.color = BackdropGeometry.scaleColorAlpha(
                fallbackTint,
                (0.28f + 0.55f * opacity) * visAlpha,
            )
            canvas.drawRoundRect(pillRect, cornerRadius, cornerRadius, fallbackPaint)
            lastRenderedVisible = true
            lastUsedSnapshot = false
        }

        private fun computeDockPillRect(
            container: ViewGroup,
            cellLayout: ViewGroup?,
            out: RectF,
        ): Boolean {
            val minDim = BackdropGeometry.MIN_TARGET_DIM_DP * density
            val hasContent = if (cellLayout != null && cellLayout.width > 0 && cellLayout.height > 0) {
                collectHotseatIconBounds(container, cellLayout, unionRect)
            } else {
                BackdropGeometry.collectVisibleContentUnion(
                    root = container,
                    outUnion = unionRect,
                    scratch = scratchRect,
                )
            }
            if (!hasContent) return false
            if (unionRect.width() < minDim || unionRect.height() < minDim) return false

            val padX = HORIZONTAL_PAD_DP * density
            val padY = VERTICAL_PAD_DP * density
            val sideInset = SIDE_MARGIN_DP * density
            val verticalInset = VERTICAL_MARGIN_DP * density
            val left = max(sideInset, unionRect.left - padX)
            val top = max(verticalInset, unionRect.top - padY)
            val right = min(container.width.toFloat() - sideInset, unionRect.right + padX)
            val bottom = min(container.height.toFloat() - verticalInset, unionRect.bottom + padY)
            if (right - left < minDim || bottom - top < minDim) return false
            if (bottom - top > MAX_DOCK_PILL_HEIGHT_DP * density) return false
            out.set(left, top, right, bottom)
            return true
        }

        /**
         * Tightly wraps the drawn squircle icons inside One UI's [HotseatCellLayout], stripping
         * each cell's oversized internal [IconStyle.iconPadding] so the dock pill maintains even,
         * iOS 18-style spacing around the actual icons rather than the full cell grid.
         */
        private fun collectHotseatIconBounds(
            container: ViewGroup,
            cellLayout: ViewGroup,
            outUnion: RectF,
        ): Boolean {
            outUnion.setEmpty()
            val layoutIconSize = readHotseatIconSize(cellLayout)
            var found = false
            for (i in 0 until cellLayout.childCount) {
                val child = cellLayout.getChildAt(i)
                if (child.visibility != View.VISIBLE ||
                    child.width <= 0 ||
                    child.height <= 0 ||
                    child.alpha <= 0.01f
                ) {
                    continue
                }
                val perChildSize = readChildIconSize(child)
                val iconSize = when {
                    perChildSize > 0 -> perChildSize.toFloat()
                    layoutIconSize > 0 -> layoutIconSize.toFloat()
                    else -> min(child.width, child.height).toFloat() * FALLBACK_ICON_RATIO
                }.coerceAtMost(min(child.width, child.height).toFloat())

                val left = (child.width - iconSize) * 0.5f
                val top = (child.height - iconSize) * 0.5f
                scratchRect.set(left, top, left + iconSize, top + iconSize)
                if (mapRectFromDescendantToAncestor(container, child, scratchRect)) {
                    outUnion.union(scratchRect)
                    found = true
                }
            }
            if (found && !outUnion.isEmpty) return true

            // Safe fallback if HotseatCellLayout has an unexpected child layout.
            val cellHasChildren = BackdropGeometry.collectVisibleContentUnion(
                root = cellLayout,
                outUnion = outUnion,
                scratch = scratchRect,
            )
            return cellHasChildren && mapRectFromDescendantToAncestor(container, cellLayout, outUnion)
        }

        private fun readHotseatIconSize(cellLayout: ViewGroup): Int {
            return runCatching {
                XposedHelpers.callMethod(cellLayout, METHOD_GET_ICON_SIZE) as? Int ?: 0
            }.getOrDefault(0)
        }

        private fun readChildIconSize(child: View): Int {
            return runCatching {
                XposedHelpers.callMethod(child, METHOD_ICON_SIZE) as? Int ?: 0
            }.getOrDefault(0)
        }

        private fun findHotseatCellLayout(root: ViewGroup): ViewGroup? {
            for (i in 0 until root.childCount) {
                val child = root.getChildAt(i) as? ViewGroup ?: continue
                if (child.javaClass.name == CLASS_HOTSEAT_CELL_LAYOUT) return child
                val nested = findHotseatCellLayout(child)
                if (nested != null) return nested
            }
            return null
        }

        private fun mapRectFromDescendantToAncestor(
            ancestor: ViewGroup,
            descendant: View,
            rect: RectF,
        ): Boolean {
            var current: View? = descendant
            var depth = 0
            while (current != null && current !== ancestor && depth < 10) {
                val m = current.matrix
                if (!m.isIdentity) {
                    m.mapRect(rect)
                }
                rect.offset(current.left.toFloat(), current.top.toFloat())
                current = current.parent as? View
                depth += 1
            }
            return current === ancestor
        }

        private fun isDisallowedActivity(container: ViewGroup): Boolean {
            val activity = findActivity(container.context) ?: return false
            val actName = activity.javaClass.name
            return actName.contains("Recents", ignoreCase = true) ||
                actName.contains("Overview", ignoreCase = true)
        }

        private fun computeEffectiveAncestorAlpha(container: ViewGroup): Float {
            var current: View? = container
            var depth = 0
            var alpha = 1f
            while (current != null && depth < MAX_ANCESTOR_DEPTH) {
                if (current.visibility != View.VISIBLE) return 0f
                alpha *= current.alpha.coerceIn(0f, 1f)
                if (alpha <= MIN_VISIBLE_ALPHA) return 0f
                current = current.parent as? View
                depth += 1
            }
            return alpha
        }

        private fun computeHotseatContentAlpha(cellLayout: ViewGroup?): Float {
            if (cellLayout == null) return 1f
            if (cellLayout.visibility != View.VISIBLE) return 0f
            val layoutAlpha = cellLayout.alpha.coerceIn(0f, 1f)
            if (layoutAlpha <= MIN_VISIBLE_ALPHA) return 0f
            if (cellLayout.childCount <= 0) return 0f
            var maxChildAlpha = 0f
            for (i in 0 until cellLayout.childCount) {
                val child = cellLayout.getChildAt(i) ?: continue
                if (child.visibility == View.VISIBLE && child.width > 0 && child.height > 0) {
                    val childAlpha = child.alpha.coerceIn(0f, 1f)
                    if (childAlpha > maxChildAlpha) {
                        maxChildAlpha = childAlpha
                    }
                }
            }
            return (layoutAlpha * maxChildAlpha).coerceIn(0f, 1f)
        }

        private fun isBlockedHoneyState(viewModel: Any): Boolean {
            val stateName = readHoneyStateName(viewModel) ?: return false
            return isBlockedHoneyStateName(stateName)
        }

        private fun readHotseatViewModel(container: ViewGroup): Any? {
            return runCatching {
                XposedHelpers.getObjectField(container, FIELD_VIEW_MODEL)
            }.onFailure {
                if (!loggedStateReadFailure) {
                    loggedStateReadFailure = true
                    XposedBridge.log("$LOG_TAG: Unable to read HotseatContainer.e: ${it.message}")
                }
            }.getOrNull()
        }

        private fun isTaskbarOrDocked(viewModel: Any): Boolean {
            val isTaskbarChild = runCatching {
                XposedHelpers.getBooleanField(viewModel, FIELD_IS_TASKBAR_CHILD)
            }.getOrDefault(false)
            if (isTaskbarChild) return true
            return runCatching {
                XposedHelpers.callMethod(viewModel, METHOD_IS_DOCKED_TASKBAR) as? Boolean ?: false
            }.getOrDefault(false)
        }

        private fun readHoneyStateName(viewModel: Any): String? {
            return runCatching {
                val honeyState = XposedHelpers.getObjectField(viewModel, FIELD_HONEY_STATE) ?: return null
                honeyState.javaClass.name
            }.onFailure {
                if (!loggedStateReadFailure) {
                    loggedStateReadFailure = true
                    XposedBridge.log("$LOG_TAG: Unable to read HotseatViewModel.m0: ${it.message}")
                }
            }.getOrNull()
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
            blockedSinceMs = 0L
            glassPainter.release()
            underlying = null
        }
    }

    companion object {
        private const val LOG_TAG = "LockBlurHome"
        private const val CLASS_HOTSEAT_CELL_LAYOUT =
            "com.honeyspace.ui.honeypots.hotseat.presentation.HotseatCellLayout"
        private const val FIELD_VIEW_MODEL = "e"
        private const val FIELD_HONEY_STATE = "m0"
        private const val FIELD_IS_TASKBAR_CHILD = "W"
        private const val METHOD_IS_DOCKED_TASKBAR = "Q"
        private const val METHOD_GET_ICON_SIZE = "getGetIconSize"
        private const val METHOD_ICON_SIZE = "iconSize"
        private const val FALLBACK_ICON_RATIO = 0.72f
        private const val HORIZONTAL_PAD_DP = 12f
        private const val VERTICAL_PAD_DP = 10f
        private const val SIDE_MARGIN_DP = 12f
        private const val VERTICAL_MARGIN_DP = 2f
        private const val MAX_PILL_RADIUS_DP = 30f
        private const val MAX_DOCK_PILL_HEIGHT_DP = 128f
        private const val MAX_ANCESTOR_DEPTH = 10
        private const val MIN_VISIBLE_ALPHA = 0.02f
        private const val NATIVE_FADE_THRESHOLD = 0.99f
        internal const val BLOCKED_FADE_DELAY_MS = 50L
        internal const val BLOCKED_FADE_DURATION_MS = 180L
        private val RECONCILE_DELAYS_MS = longArrayOf(80L, 200L, 360L)

        @Volatile
        private var loggedStateReadFailure = false

        internal fun isBlockedHoneyStateName(stateName: String): Boolean {
            return stateName.contains("Recents", ignoreCase = true) ||
                stateName.contains("Overview", ignoreCase = true) ||
                stateName.contains("AppScreen", ignoreCase = true) ||
                stateName.contains("FinderScreen", ignoreCase = true) ||
                stateName.contains("Finder", ignoreCase = true) ||
                stateName.contains("Search", ignoreCase = true) ||
                (stateName.contains("Folder", ignoreCase = true) &&
                    !stateName.contains("PopupFolderMode", ignoreCase = true))
        }

        internal fun computeBlockedStateAlpha(elapsedMs: Long): Float {
            if (elapsedMs <= BLOCKED_FADE_DELAY_MS) return 1f
            val fadeElapsed = (elapsedMs - BLOCKED_FADE_DELAY_MS).toFloat()
            val progress = (fadeElapsed / BLOCKED_FADE_DURATION_MS.toFloat()).coerceIn(0f, 1f)
            // Ease-out quadratic curve matching One UI Home fade timing.
            val inv = 1f - progress
            return (inv * inv).coerceIn(0f, 1f)
        }

        internal fun findActivity(context: Context?): Activity? {
            var current = context
            var depth = 0
            while (current != null && depth < 8) {
                if (current is Activity) return current
                current = (current as? ContextWrapper)?.baseContext
                depth += 1
            }
            return null
        }
    }
}
