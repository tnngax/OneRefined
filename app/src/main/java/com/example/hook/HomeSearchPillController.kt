package com.example.hook

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import com.example.data.PrefsContract
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.WeakHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Turns One UI Home's verified [com.honeyspace.ui.common.pageindicator.PageIndicatorView] on
 * `STATE_HOME (0)` into an iOS-style pill that:
 *  - Shows `( [🔍] Tìm kiếm )` / `( [🔍] Search )` while resting on a page.
 *  - Smoothly switches to `( [• • •] )` (centered page indicator dots) while changing pages,
 *    then returns to Search after a short hold.
 *  - Uses a two-layer frosted-glass backdrop (`| Nền mờ | Nền tối/sáng trong suốt |`): a 100%
 *    opaque blurred wallpaper base topped by a dark/light translucent tint layer controlled by
 *    [opacity].
 *
 * Uses zero child views and never calls View.setTag() on Samsung views.
 */
internal class HomeSearchPillController(
    private val wallpaperProvider: WallpaperBlurProvider,
) {
    @Volatile
    private var enabled: Boolean = PrefsContract.DEFAULT_HOME_SEARCH_PILL_ENABLED

    @Volatile
    private var opacity: Float = PrefsContract.DEFAULT_HOME_SEARCH_PILL_OPACITY

    private val mainHandler = Handler(Looper.getMainLooper())
    private val modeInterpolator = DecelerateInterpolator()
    private val trackedIndicators = WeakHashMap<ViewGroup, PillEntry>()

    private class PillEntry(
        val viewRef: WeakReference<ViewGroup>,
        val wrapper: SearchPillDrawable,
        val originalClickable: Boolean,
        val layoutListener: View.OnLayoutChangeListener,
        var tintedMarkers: Boolean = false,
        var lastTintColor: Int = 0,
        var lastActiveMarker: Int = Int.MIN_VALUE,
        var dotsProgress: Float = 0f,
        var modeAnimator: ValueAnimator? = null,
        var exitDotsRunnable: Runnable? = null,
        var downX: Float = 0f,
        var downY: Float = 0f,
        var trackingTap: Boolean = false,
    )

    fun updateSettings(enabled: Boolean, opacity: Float) {
        this.enabled = enabled
        this.opacity = opacity.coerceIn(0f, 1f)
        trackedIndicators.values.toList().forEach { entry ->
            val view = entry.viewRef.get() ?: return@forEach
            syncEntry(view, entry)
        }
    }

    fun invalidateAll() {
        trackedIndicators.values.toList().forEach { entry ->
            val view = entry.viewRef.get() ?: return@forEach
            syncEntry(view, entry)
        }
    }

    fun attachOrRefresh(view: ViewGroup) {
        val existing = trackedIndicators[view]
        if (existing != null) {
            if (view.background !== existing.wrapper) {
                existing.wrapper.updateUnderlying(view.background)
                view.background = existing.wrapper
            }
            syncEntry(view, existing)
            return
        }

        val entryRef = arrayOfNulls<PillEntry>(1)
        val wrapper = SearchPillDrawable(
            indicator = view,
            underlying = view.background,
            wallpaperProvider = wallpaperProvider,
            shouldDrawPillProvider = {
                entryRef[0] != null && isShowingSearchPill(view)
            },
            opacityProvider = { opacity },
            dotsBoundsProvider = { measureVisibleMarkersBounds(readDotsLayout(view)) },
            dotsProgressProvider = { entryRef[0]?.dotsProgress ?: 0f },
            enforceDotsStateProvider = { dotsAlpha ->
                enforceDotsOverlayState(view, dotsAlpha)
            },
        )
        val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            entryRef[0]?.let { syncEntry(view, it) }
        }
        val entry = PillEntry(
            viewRef = WeakReference(view),
            wrapper = wrapper,
            originalClickable = view.isClickable,
            layoutListener = layoutListener,
        )
        entryRef[0] = entry

        view.addOnLayoutChangeListener(layoutListener)
        view.background = wrapper
        trackedIndicators[view] = entry
        requestWallpaperIfNeeded(view)
        syncEntry(view, entry)
    }

    fun onStateChanged(view: ViewGroup) {
        val entry = trackedIndicators[view] ?: run {
            attachOrRefresh(view)
            return
        }
        if (!isShowingSearchPill(view)) {
            cancelDotsMode(entry, resetProgress = true)
        }
        syncEntry(view, entry)
    }

    fun onActiveMarkerChanged(view: ViewGroup, activeIndex: Int = Int.MIN_VALUE) {
        val entry = trackedIndicators[view] ?: run {
            attachOrRefresh(view)
            return
        }
        val prev = entry.lastActiveMarker
        entry.lastActiveMarker = activeIndex
        if (!isShowingSearchPill(view)) {
            syncEntry(view, entry)
            return
        }
        // Skip the very first marker binding on attach so Home starts on `[🔍] Tìm kiếm`.
        if (prev == Int.MIN_VALUE && activeIndex != Int.MIN_VALUE) {
            syncEntry(view, entry)
            return
        }
        if (activeIndex == Int.MIN_VALUE || activeIndex != prev) {
            enterDotsMode(view, entry)
        } else {
            syncEntry(view, entry)
        }
    }

    fun onMarkerColorChanged(view: ViewGroup) {
        val entry = trackedIndicators[view] ?: return
        entry.lastTintColor = 0
        syncEntry(view, entry)
    }

    fun onTouchEvent(view: ViewGroup, event: MotionEvent): Boolean {
        val entry = trackedIndicators[view] ?: return false
        if (!isShowingSearchPill(view)) {
            entry.trackingTap = false
            return false
        }
        val slop = TAP_SLOP_DP * view.resources.displayMetrics.density
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (entry.wrapper.containsTapPoint(event.x, event.y)) {
                    entry.downX = event.x
                    entry.downY = event.y
                    entry.trackingTap = true
                    return true
                }
                entry.trackingTap = false
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (entry.trackingTap) {
                    val dx = event.x - entry.downX
                    val dy = event.y - entry.downY
                    if (dx * dx + dy * dy > slop * slop) {
                        entry.trackingTap = false
                    }
                }
                return entry.trackingTap
            }
            MotionEvent.ACTION_UP -> {
                val shouldLaunch = entry.trackingTap &&
                    entry.wrapper.containsTapPoint(event.x, event.y)
                entry.trackingTap = false
                if (shouldLaunch) {
                    launchFinder(view)
                    return true
                }
                return false
            }
            MotionEvent.ACTION_CANCEL -> {
                val wasTracking = entry.trackingTap
                entry.trackingTap = false
                return wasTracking
            }
        }
        return false
    }

    fun detach(view: ViewGroup) {
        val entry = trackedIndicators.remove(view) ?: return
        cancelDotsMode(entry, resetProgress = true)
        runCatching { view.removeOnLayoutChangeListener(entry.layoutListener) }
        readDotsLayout(view)?.let { dots ->
            dots.visibility = View.VISIBLE
            dots.alpha = 1f
            dots.translationX = 0f
            clearMarkerTint(dots)
        }
        view.isClickable = entry.originalClickable
        if (view.background === entry.wrapper) {
            view.background = entry.wrapper.underlyingDrawable
        }
        entry.wrapper.release()
    }

    private fun enterDotsMode(view: ViewGroup, entry: PillEntry) {
        entry.exitDotsRunnable?.let { mainHandler.removeCallbacks(it) }
        animateDotsProgress(view, entry, target = 1f, durationMs = DOTS_FADE_IN_MS)
        val exitRunnable = Runnable {
            val liveView = entry.viewRef.get() ?: return@Runnable
            entry.exitDotsRunnable = null
            animateDotsProgress(liveView, entry, target = 0f, durationMs = DOTS_FADE_OUT_MS)
        }
        entry.exitDotsRunnable = exitRunnable
        mainHandler.postDelayed(exitRunnable, PAGE_SWITCH_HOLD_MS)
    }

    private fun cancelDotsMode(entry: PillEntry, resetProgress: Boolean) {
        entry.exitDotsRunnable?.let { mainHandler.removeCallbacks(it) }
        entry.exitDotsRunnable = null
        entry.modeAnimator?.cancel()
        entry.modeAnimator = null
        if (resetProgress) {
            entry.dotsProgress = 0f
        }
    }

    private fun animateDotsProgress(
        view: ViewGroup,
        entry: PillEntry,
        target: Float,
        durationMs: Long,
    ) {
        entry.modeAnimator?.cancel()
        val start = entry.dotsProgress
        if (kotlin.math.abs(start - target) < 0.01f) {
            entry.dotsProgress = target
            syncEntry(view, entry)
            return
        }
        val anim = ValueAnimator.ofFloat(start, target).apply {
            duration = durationMs
            interpolator = modeInterpolator
            addUpdateListener { va ->
                val liveView = entry.viewRef.get() ?: return@addUpdateListener
                entry.dotsProgress = va.animatedValue as Float
                syncEntry(liveView, entry)
            }
        }
        entry.modeAnimator = anim
        anim.start()
    }

    private fun syncEntry(view: ViewGroup, entry: PillEntry) {
        val showPill = isShowingSearchPill(view)
        val dots = readDotsLayout(view)
        if (dots != null) {
            if (showPill) {
                val dotsAlpha = computeDotsAlpha(entry.dotsProgress)
                applyDotsState(view, dots, dotsAlpha)
                val inkColor = resolveBlendedInkColor(view.context, opacity)
                if (!entry.tintedMarkers || entry.lastTintColor != inkColor) {
                    applyMarkerTint(dots, inkColor)
                    entry.tintedMarkers = true
                    entry.lastTintColor = inkColor
                }
            } else {
                if (dots.visibility != View.VISIBLE) {
                    dots.visibility = View.VISIBLE
                }
                if (dots.alpha != 1f) {
                    dots.alpha = 1f
                }
                if (dots.translationX != 0f) {
                    dots.translationX = 0f
                }
                if (entry.tintedMarkers) {
                    clearMarkerTint(dots)
                    entry.tintedMarkers = false
                    entry.lastTintColor = 0
                }
            }
        }
        val targetClickable = if (showPill) true else entry.originalClickable
        if (view.isClickable != targetClickable) {
            view.isClickable = targetClickable
        }
        view.invalidate()
    }

    private fun enforceDotsOverlayState(view: ViewGroup, dotsAlpha: Float) {
        val dots = readDotsLayout(view) ?: return
        applyDotsState(view, dots, dotsAlpha)
    }

    private fun applyDotsState(view: ViewGroup, dots: LinearLayout, dotsAlpha: Float) {
        val clamped = dotsAlpha.coerceIn(0f, 1f)
        val targetVis = if (clamped <= 0.01f) View.INVISIBLE else View.VISIBLE
        if (dots.visibility != targetVis) {
            dots.visibility = targetVis
        }
        if (dots.alpha != clamped) {
            dots.alpha = clamped
        }
        val markersBounds = measureVisibleMarkersBounds(dots)
        val targetShift = computeDotsCenterShiftPx(view, dots, markersBounds)
        if (dots.translationX != targetShift) {
            dots.translationX = targetShift
        }
    }

    private fun resolveBlendedInkColor(context: Context, opacity: Float): Int {
        val (displayW, displayH) = BackdropGeometry.readDisplaySize(context)
        val snapshot = wallpaperProvider.getCached(displayW, displayH)
        return resolveInkColor(context, snapshot?.dominantColor ?: Color.TRANSPARENT, opacity)
    }

    private fun computeDotsCenterShiftPx(
        indicator: ViewGroup,
        dots: LinearLayout,
        markersBounds: MarkersBounds?,
    ): Float {
        if (markersBounds == null || markersBounds.width <= 0f || indicator.width <= 0) return 0f
        val viewCenterX = indicator.width * 0.5f
        val currentCenterInIndicator = dots.left.toFloat() + markersBounds.centerX
        return viewCenterX - currentCenterInIndicator
    }

    private fun applyMarkerTint(dots: LinearLayout, tintColor: Int) {
        for (i in 0 until dots.childCount) {
            val marker = dots.getChildAt(i)
            val icon = findMarkerIcon(marker) ?: continue
            icon.setColorFilter(tintColor, PorterDuff.Mode.SRC_IN)
        }
    }

    private fun clearMarkerTint(dots: LinearLayout) {
        for (i in 0 until dots.childCount) {
            val marker = dots.getChildAt(i)
            val icon = findMarkerIcon(marker) ?: continue
            icon.clearColorFilter()
        }
    }

    private fun findMarkerIcon(marker: View): ImageView? {
        if (marker is ImageView) return marker
        if (marker !is ViewGroup) return null
        for (i in 0 until marker.childCount) {
            val child = marker.getChildAt(i)
            if (child is ImageView) return child
        }
        return null
    }

    private fun isShowingSearchPill(view: ViewGroup): Boolean {
        if (!enabled) return false
        if (!view.isShown || view.width <= 0 || view.height <= 0) return false
        val activity = HomeDockBackdropController.findActivity(view.context)
        if (activity != null) {
            val actName = activity.javaClass.name
            if (actName.contains("Recents", ignoreCase = true) ||
                actName.contains("Overview", ignoreCase = true)
            ) {
                return false
            }
        }
        return readState(view) == STATE_HOME
    }

    private fun readState(view: ViewGroup): Int {
        return runCatching {
            XposedHelpers.getIntField(view, FIELD_STATE)
        }.onFailure {
            logReadFailure("state", it)
        }.getOrDefault(-1)
    }

    private fun readDotsLayout(view: ViewGroup): LinearLayout? {
        return runCatching {
            XposedHelpers.getObjectField(view, FIELD_DOTS_CONTAINER) as? LinearLayout
        }.onFailure {
            logReadFailure("pageIndicatorView", it)
        }.getOrNull()
    }

    private fun launchFinder(indicatorView: View) {
        val context = indicatorView.context
        val pm = context.packageManager
        val activity = HomeDockBackdropController.findActivity(context)
        val starter = activity ?: context

        // 1. One UI 6.1 Launcher's built-in Finder SearchActivity (verified in home dump).
        val oneUiSearch = Intent().apply {
            setClassName(PACKAGE_ONE_UI_HOME, CLASS_SEARCH_ACTIVITY)
            if (activity == null) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        if (runCatching { pm.resolveActivity(oneUiSearch, 0) != null }.getOrDefault(false)) {
            val launched = runCatching { starter.startActivity(oneUiSearch) }.isSuccess
            if (launched) return
        }

        // 2. Samsung Galaxy Finder explicit activity or launcher intent (when standalone package exists).
        val galaxyExplicit = Intent().apply {
            setClassName(PACKAGE_GALAXY_FINDER, CLASS_GALAXY_FINDER_ACTIVITY)
            if (activity == null) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        if (runCatching { pm.resolveActivity(galaxyExplicit, 0) != null }.getOrDefault(false)) {
            val launched = runCatching { starter.startActivity(galaxyExplicit) }.isSuccess
            if (launched) return
        }

        val galaxyLaunch = runCatching {
            pm.getLaunchIntentForPackage(PACKAGE_GALAXY_FINDER)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }.getOrNull()
        if (galaxyLaunch != null && runCatching { starter.startActivity(galaxyLaunch) }.isSuccess) {
            return
        }

        // 3. In-process HoneySpace AppsSearchBar click fallback on Launcher's decor view.
        if (activity != null && triggerInProcessSearchBar(activity)) {
            return
        }

        // 4. Galaxy Finder / One UI search action intents.
        val searchIntents = listOf(
            Intent(ACTION_GALAXY_FINDER_SEARCH),
            Intent(Intent.ACTION_SEARCH).setPackage(PACKAGE_ONE_UI_HOME),
            Intent(Intent.ACTION_SEARCH).setPackage(PACKAGE_GALAXY_FINDER),
        )
        for (intent in searchIntents) {
            if (activity == null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { pm.resolveActivity(intent, 0) != null }.getOrDefault(false)) {
                if (runCatching { starter.startActivity(intent) }.isSuccess) {
                    return
                }
            }
        }

        XposedBridge.log("$LOG_TAG: Unable to locate Finder target activity")
    }

    private fun triggerInProcessSearchBar(activity: android.app.Activity): Boolean {
        return runCatching {
            val res = activity.resources
            val searchWrapperId = res.getIdentifier(
                "app_search_edit_text_wrapper",
                "id",
                activity.packageName,
            )
            val decor = activity.window?.decorView ?: return@runCatching false
            val target = if (searchWrapperId != 0) decor.findViewById<View>(searchWrapperId) else null
            target != null && target.performClick()
        }.getOrDefault(false)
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

    private fun logReadFailure(field: String, err: Throwable) {
        if (!loggedFieldFailure) {
            loggedFieldFailure = true
            XposedBridge.log("$LOG_TAG: Unable to read PageIndicatorView.$field: ${err.message}")
        }
    }

    private data class MarkersBounds(
        val left: Float,
        val right: Float,
    ) {
        val width: Float get() = (right - left).coerceAtLeast(0f)
        val centerX: Float get() = (left + right) * 0.5f
    }

    private class SearchPillDrawable(
        indicator: ViewGroup,
        private var underlying: Drawable?,
        private val wallpaperProvider: WallpaperBlurProvider,
        private val shouldDrawPillProvider: () -> Boolean,
        private val opacityProvider: () -> Float,
        private val dotsBoundsProvider: () -> MarkersBounds?,
        private val dotsProgressProvider: () -> Float,
        private val enforceDotsStateProvider: (dotsAlpha: Float) -> Unit,
    ) : Drawable() {

        private val viewRef = WeakReference(indicator)
        private val density = indicator.resources.displayMetrics.density
        private val glassPainter = BackdropGeometry.GlassRoundRectPainter(
            strokeWidthPx = max(1f, density * 0.8f),
        )
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(1f, density * 0.8f)
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 255, 255, 255)
            textSize = LABEL_TEXT_SP * indicator.resources.displayMetrics.scaledDensity
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(230, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = max(1.4f, density * 1.4f)
        }
        private val label: String = resolveSearchLabel(indicator.context)
        private val pillRect = RectF()
        private val shaderMatrix = Matrix()
        private val windowLoc = IntArray(2)
        private var drawableAlpha = 255

        val underlyingDrawable: Drawable?
            get() = underlying

        fun updateUnderlying(newUnderlying: Drawable?) {
            if (newUnderlying === this) return
            underlying = newUnderlying
        }

        fun containsTapPoint(x: Float, y: Float): Boolean {
            if (pillRect.isEmpty) return false
            val touchPad = 6f * density
            return x >= pillRect.left - touchPad &&
                x <= pillRect.right + touchPad &&
                y >= pillRect.top - touchPad &&
                y <= pillRect.bottom + touchPad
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

            val view = viewRef.get() ?: return
            if (!shouldDrawPillProvider()) {
                pillRect.setEmpty()
                return
            }
            val opacity = opacityProvider().coerceIn(0f, 1f)
            val markersBounds = dotsBoundsProvider()
            val dotsProgress = dotsProgressProvider().coerceIn(0f, 1f)
            if (!computePillRect(view, markersBounds, dotsProgress, pillRect)) return

            val visAlpha = (drawableAlpha / 255f).coerceIn(0f, 1f)
            val cornerRadius = pillRect.height() * 0.5f
            val tintColor = BackdropGeometry.blurTintForMode(view.context)
            val fallbackTint = BackdropGeometry.fallbackTintForMode(view.context)
            val strokeColor = BackdropGeometry.strokeForMode(view.context)

            val (displayW, displayH) = BackdropGeometry.readDisplaySize(view.context)
            wallpaperProvider.refreshIfWallpaperChanged(view.context)
            val snapshot = wallpaperProvider.getCached(displayW, displayH)
            var drewBlur = false
            if (snapshot != null && !snapshot.bitmap.isRecycled) {
                view.getLocationInWindow(windowLoc)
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
                    drewBlur = true
                }
            }
            if (!drewBlur) {
                wallpaperProvider.loadAsync(view.context, displayW, displayH) { ready ->
                    if (ready != null) {
                        viewRef.get()?.invalidate()
                    }
                }
                fillPaint.color = BackdropGeometry.scaleColorAlpha(
                    fallbackTint,
                    (0.28f + 0.55f * opacity) * visAlpha,
                )
                canvas.drawRoundRect(pillRect, cornerRadius, cornerRadius, fillPaint)
            }

            val dotsAlpha = computeDotsAlpha(dotsProgress)
            enforceDotsStateProvider(dotsAlpha)
            val searchAlpha = (computeSearchAlpha(dotsProgress) * visAlpha).coerceIn(0f, 1f)
            if (searchAlpha > 0.01f) {
                val dominantColor = snapshot?.dominantColor ?: Color.TRANSPARENT
                drawSearchForeground(view.context, canvas, pillRect, dominantColor, searchAlpha, opacity)
            }
        }

        private fun computePillRect(
            view: View,
            markersBounds: MarkersBounds?,
            dotsProgress: Float,
            out: RectF,
        ): Boolean {
            if (view.width <= 0 || view.height <= 0) return false
            val height = min(view.height.toFloat(), PILL_HEIGHT_DP * density)
            val iconSize = min(ICON_SIZE_DP * density, height * 0.48f)
            val gap = ICON_GAP_DP * density
            val padX = HORIZONTAL_PAD_DP * density

            val searchWidth = max(
                MIN_PILL_WIDTH_DP * density,
                iconSize + gap + textPaint.measureText(label) + padX * 2f,
            )
            val dotsWidth = if (markersBounds != null && markersBounds.width > 0f) {
                max(MIN_DOTS_PILL_WIDTH_DP * density, markersBounds.width + padX * 2f)
            } else {
                searchWidth
            }
            val desiredWidth = searchWidth + (dotsWidth - searchWidth) * dotsProgress
            val width = min(view.width.toFloat() - 8f * density, desiredWidth)
            if (width <= 8f * density || height <= 8f * density) return false

            val left = (view.width - width) * 0.5f
            val top = (view.height - height) * 0.5f
            out.set(left, top, left + width, top + height)
            return true
        }

        private fun drawSearchForeground(
            context: Context,
            canvas: Canvas,
            rect: RectF,
            dominantColor: Int,
            searchAlpha: Float,
            opacity: Float,
        ) {
            val inkRgb = resolveInkColor(context, dominantColor, opacity)
            val contentAlpha = (235f * searchAlpha).roundToInt().coerceIn(0, 255)
            textPaint.color = (inkRgb and 0x00FFFFFF) or (contentAlpha shl 24)
            iconPaint.color = (inkRgb and 0x00FFFFFF) or (contentAlpha shl 24)

            val iconSize = min(ICON_SIZE_DP * density, rect.height() * 0.48f)
            val gap = ICON_GAP_DP * density
            val centerY = rect.centerY()
            val textWidth = textPaint.measureText(label)
            val totalContentWidth = iconSize + gap + textWidth
            val startX = rect.centerX() - totalContentWidth * 0.5f
            drawMagnifierIcon(canvas, startX, centerY, iconSize)
            val fm = textPaint.fontMetrics
            val baseline = centerY - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(label, startX + iconSize + gap, baseline, textPaint)
        }

        private fun drawMagnifierIcon(canvas: Canvas, startX: Float, centerY: Float, iconSize: Float) {
            val circleRadius = iconSize * 0.34f
            val circleCx = startX + circleRadius + 1f * density
            val circleCy = centerY - circleRadius * 0.2f
            canvas.drawCircle(circleCx, circleCy, circleRadius, iconPaint)
            val handleStartX = circleCx + circleRadius * 0.72f
            val handleStartY = circleCy + circleRadius * 0.72f
            val handleLen = iconSize * 0.28f
            canvas.drawLine(
                handleStartX,
                handleStartY,
                handleStartX + handleLen,
                handleStartY + handleLen,
                iconPaint,
            )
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

        private fun resolveSearchLabel(context: Context): String {
            val locale = context.resources.configuration.locales[0] ?: Locale.getDefault()
            return if (locale.language.equals("vi", ignoreCase = true)) {
                "Tìm kiếm"
            } else {
                "Search"
            }
        }
    }

    companion object {
        private const val LOG_TAG = "LockBlurHome"
        private const val STATE_HOME = 0
        private const val FIELD_STATE = "state"
        private const val FIELD_DOTS_CONTAINER = "pageIndicatorView"
        private const val PACKAGE_ONE_UI_HOME = PrefsContract.HOME_PACKAGE
        private const val CLASS_SEARCH_ACTIVITY = "com.sec.android.app.launcher.search.SearchActivity"
        private const val PACKAGE_GALAXY_FINDER = "com.samsung.android.app.galaxyfinder"
        private const val CLASS_GALAXY_FINDER_ACTIVITY =
            "com.samsung.android.app.galaxyfinder.GalaxyFinderActivity"
        private const val ACTION_GALAXY_FINDER_SEARCH =
            "com.samsung.android.app.galaxyfinder.action.SEARCH"
        private const val TAP_SLOP_DP = 12f
        private const val PILL_HEIGHT_DP = 26f
        private const val MIN_PILL_WIDTH_DP = 82f
        private const val MIN_DOTS_PILL_WIDTH_DP = 56f
        private const val HORIZONTAL_PAD_DP = 12f
        private const val ICON_SIZE_DP = 11.5f
        private const val ICON_GAP_DP = 5f
        private const val LABEL_TEXT_SP = 11.5f
        private const val PAGE_SWITCH_HOLD_MS = 1200L
        private const val DOTS_FADE_IN_MS = 180L
        private const val DOTS_FADE_OUT_MS = 240L

        /**
         * Mutually exclusive crossfade so Search label and page indicator dots
         * are never simultaneously visible on top of each other.
         */
        private fun computeSearchAlpha(progress: Float): Float {
            val p = progress.coerceIn(0f, 1f)
            return ((0.38f - p) / 0.38f).coerceIn(0f, 1f)
        }

        private fun computeDotsAlpha(progress: Float): Float {
            val p = progress.coerceIn(0f, 1f)
            return ((p - 0.42f) / 0.58f).coerceIn(0f, 1f)
        }

        @Volatile
        private var loggedFieldFailure = false

        private fun measureVisibleMarkersBounds(dots: LinearLayout?): MarkersBounds? {
            if (dots == null || dots.childCount <= 0) return null
            var minLeft = Float.MAX_VALUE
            var maxRight = -Float.MAX_VALUE
            var count = 0
            for (i in 0 until dots.childCount) {
                val child = dots.getChildAt(i)
                if (child.visibility != View.VISIBLE || child.width <= 0) continue
                minLeft = min(minLeft, child.left.toFloat())
                maxRight = max(maxRight, child.right.toFloat())
                count += 1
            }
            if (count == 0 || maxRight <= minLeft) return null
            return MarkersBounds(left = minLeft, right = maxRight)
        }

        private fun resolveInkColor(context: Context, dominantColor: Int, opacity: Float): Int {
            val t = opacity.coerceIn(0f, 1f)
            val tint = BackdropGeometry.blurTintForMode(context)
            val base = if (dominantColor != Color.TRANSPARENT) {
                dominantColor
            } else {
                BackdropGeometry.fallbackTintForMode(context)
            }
            val br = (base ushr 16) and 0xFF
            val bg = (base ushr 8) and 0xFF
            val bb = base and 0xFF
            val tr = (tint ushr 16) and 0xFF
            val tg = (tint ushr 8) and 0xFF
            val tb = tint and 0xFF
            val r = br + (tr - br) * t
            val g = bg + (tg - bg) * t
            val b = bb + (tb - bb) * t
            val luminance = (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
            return if (luminance > 0.56f) Color.rgb(22, 26, 36) else Color.WHITE
        }
    }
}
