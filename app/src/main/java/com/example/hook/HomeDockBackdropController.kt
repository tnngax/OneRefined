package com.example.hook

import android.animation.ValueAnimator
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
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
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
        container.addOnLayoutChangeListener(layoutListener)
        container.background = wrapper
        trackedContainers[container] = DockEntry(
            containerRef = WeakReference(container),
            wrapper = wrapper,
            layoutListener = layoutListener,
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
        runCatching { container.removeOnLayoutChangeListener(entry.layoutListener) }
        if (container.background === entry.wrapper) {
            container.background = entry.wrapper.underlyingDrawable
        }
        entry.wrapper.release()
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
        private var currentVisible = false

        val underlyingDrawable: Drawable?
            get() = underlying

        fun updateUnderlying(newUnderlying: Drawable?) {
            if (newUnderlying === this) return
            underlying = newUnderlying
        }

        private var lastAllowedContext = true
        private var hideAnimator: ValueAnimator? = null

        fun syncVisibility() {
            val container = containerRef.get() ?: return
            val allowed = isEnabledProvider() && isAllowedHomeDockContext(container)
            if (allowed != lastAllowedContext) {
                lastAllowedContext = allowed
                hideAnimator?.cancel()
                container.alpha = if (allowed) 1f else 0f
            }
            currentVisible = allowed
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

            val container = containerRef.get() ?: return
            if (!isEnabledProvider()) return
            if (!isAllowedHomeDockContext(container)) return
            if (container.width <= 0 || container.height <= 0 || !container.isShown) return

            if (!computeDockPillRect(container, pillRect)) return

            val opacity = opacityProvider().coerceIn(0f, 1f)
            val visAlpha = (drawableAlpha / 255f).coerceIn(0f, 1f)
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
        }

        private fun computeDockPillRect(container: ViewGroup, out: RectF): Boolean {
            val minDim = BackdropGeometry.MIN_TARGET_DIM_DP * density
            val cellLayout = findHotseatCellLayout(container)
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

        private fun isAllowedHomeDockContext(container: ViewGroup): Boolean {
            if (container.alpha <= 0.05f) return false
            val activity = findActivity(container.context)
            if (activity != null) {
                val actName = activity.javaClass.name
                if (actName.contains("Recents", ignoreCase = true) ||
                    actName.contains("Overview", ignoreCase = true)
                ) {
                    return false
                }
            }
            val viewModel = readHotseatViewModel(container) ?: return true
            if (isTaskbarOrDocked(viewModel)) return false
            val stateName = readHoneyStateName(viewModel)
            if (stateName != null) {
                val isBlocked = stateName.contains("Recents", ignoreCase = true) ||
                    stateName.contains("Overview", ignoreCase = true) ||
                    stateName.contains("AppScreen", ignoreCase = true) ||
                    stateName.contains("FinderScreen", ignoreCase = true) ||
                    stateName.contains("Finder", ignoreCase = true) ||
                    stateName.contains("Search", ignoreCase = true) ||
                    (stateName.contains("Folder", ignoreCase = true) &&
                        !stateName.contains("PopupFolderMode", ignoreCase = true))
                if (isBlocked) return false
            }
            return true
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

        @Volatile
        private var loggedStateReadFailure = false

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
