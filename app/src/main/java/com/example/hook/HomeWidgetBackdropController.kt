package com.example.hook

import android.appwidget.AppWidgetHostView
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import com.example.data.PrefsContract
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.max
import kotlin.math.min

/**
 * Applies a frosted-glass backdrop to One UI Home widgets hosted inside verified
 * [com.honeyspace.ui.common.widget.HoneyAppWidgetHostView] instances without adding child views
 * or calling View.setTag() on Samsung views.
 *
 * Uses HoneyAppWidgetHostView's verified `enforcedRectangle`, `enforcedCornerRadius`, and
 * `isForWallPaperPreview` fields from One UI 6.1 HoneySpace, and skips packages listed in
 * [excludedPackages].
 */
internal class HomeWidgetBackdropController(
    private val wallpaperProvider: WallpaperBlurProvider,
) {
    @Volatile
    private var enabled: Boolean = PrefsContract.DEFAULT_HOME_WIDGET_ENABLED

    @Volatile
    private var opacity: Float = PrefsContract.DEFAULT_HOME_WIDGET_OPACITY

    @Volatile
    private var excludedPackages: Set<String> = emptySet()

    private val trackedWidgets = WeakHashMap<View, WidgetBackdropDrawable>()

    fun updateSettings(
        enabled: Boolean,
        opacity: Float,
        excludedPackages: Set<String> = this.excludedPackages,
    ) {
        this.enabled = enabled
        this.opacity = opacity.coerceIn(0f, 1f)
        this.excludedPackages = excludedPackages
        trackedWidgets.keys.toList().forEach { widget ->
            widget.invalidate()
        }
    }

    fun invalidateAll() {
        trackedWidgets.keys.toList().forEach { widget ->
            widget.invalidate()
        }
    }

    fun attachOrRefresh(widget: View) {
        val existing = trackedWidgets[widget]
        if (existing != null) {
            if (widget.background !== existing) {
                existing.updateUnderlying(widget.background)
                widget.background = existing
            }
            widget.invalidate()
            return
        }

        val wrapper = WidgetBackdropDrawable(
            widget = widget,
            underlying = widget.background,
            wallpaperProvider = wallpaperProvider,
            isEnabledProvider = { enabled },
            opacityProvider = { opacity },
            excludedPackagesProvider = { excludedPackages },
        )
        widget.background = wrapper
        trackedWidgets[widget] = wrapper
        requestWallpaperIfNeeded(widget)
        widget.invalidate()
    }

    fun detach(widget: View) {
        val wrapper = trackedWidgets.remove(widget) ?: return
        if (widget.background === wrapper) {
            widget.background = wrapper.underlyingDrawable
        }
        wrapper.release()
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

    private class WidgetBackdropDrawable(
        widget: View,
        private var underlying: Drawable?,
        private val wallpaperProvider: WallpaperBlurProvider,
        private val isEnabledProvider: () -> Boolean,
        private val opacityProvider: () -> Float,
        private val excludedPackagesProvider: () -> Set<String>,
    ) : Drawable() {

        private val widgetRef = WeakReference(widget)
        private val density = widget.resources.displayMetrics.density
        private val glassPainter = BackdropGeometry.GlassRoundRectPainter(
            strokeWidthPx = max(1f, density * 0.85f),
        )
        private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val fallbackStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(1f, density * 0.85f)
        }
        private val targetRect = RectF()
        private val scratchRect = Rect()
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
            underlying?.let { bg ->
                bg.bounds = bounds
                bg.draw(canvas)
            }

            val widget = widgetRef.get() ?: return
            if (!isEnabledProvider()) return
            val (displayW, displayH) = BackdropGeometry.readDisplaySize(widget.context)
            if (!shouldDrawForWidget(widget, displayW, displayH)) return

            if (!resolveWidgetRect(widget, targetRect)) return
            val cornerRadius = resolveWidgetCornerRadius(widget, targetRect)
            val visAlpha = (drawableAlpha / 255f).coerceIn(0f, 1f)
            val tintColor = BackdropGeometry.blurTintForMode(widget.context)
            val fallbackTint = BackdropGeometry.fallbackTintForMode(widget.context)
            val strokeColor = BackdropGeometry.strokeForMode(widget.context)

            wallpaperProvider.refreshIfWallpaperChanged(widget.context)
            val snapshot = wallpaperProvider.getCached(displayW, displayH)
            if (snapshot != null && !snapshot.bitmap.isRecycled) {
                widget.getLocationInWindow(windowLoc)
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
                        rect = targetRect,
                        cornerRadiusPx = cornerRadius,
                        blurredBitmap = snapshot.bitmap,
                        shaderMatrix = shaderMatrix,
                        tintColor = tintColor,
                        strokeColor = strokeColor,
                        tintOpacity = HOME_WIDGET_BLUR_TINT_OPACITY,
                        visibilityAlpha = visAlpha,
                    )
                    return
                }
            }

            wallpaperProvider.loadAsync(widget.context, displayW, displayH) { ready ->
                if (ready != null) {
                    widgetRef.get()?.invalidate()
                }
            }
            fallbackPaint.color = BackdropGeometry.scaleColorAlpha(
                fallbackTint,
                (0.28f + 0.55f * HOME_WIDGET_BLUR_TINT_OPACITY) * visAlpha,
            )
            canvas.drawRoundRect(targetRect, cornerRadius, cornerRadius, fallbackPaint)
        }

        private fun shouldDrawForWidget(widget: View, displayW: Int, displayH: Int): Boolean {
            if (!widget.isShown || widget.width <= 0 || widget.height <= 0) return false
            if (!isEffectiveVisible(widget)) return false
            if (displayW > 0 && displayH > 0 &&
                widget.width >= displayW * FULL_SCREEN_WIDTH_RATIO &&
                widget.height >= displayH * FULL_SCREEN_HEIGHT_RATIO
            ) {
                return false
            }
            val (usableW, usableH) = BackdropGeometry.readUsableDisplaySize(widget.context)
            if (usableW > 0 && usableH > 0 &&
                widget.width >= usableW * USABLE_SCREEN_WIDTH_RATIO &&
                widget.height >= usableH * USABLE_SCREEN_HEIGHT_RATIO
            ) {
                return false
            }
            val activity = HomeDockBackdropController.findActivity(widget.context)
            if (activity != null) {
                val actName = activity.javaClass.name
                if (actName.contains("Recents", ignoreCase = true) ||
                    actName.contains("Overview", ignoreCase = true)
                ) {
                    return false
                }
            }
            val isWallpaperPreview = runCatching {
                XposedHelpers.getBooleanField(widget, FIELD_IS_WALLPAPER_PREVIEW)
            }.getOrDefault(false)
            if (isWallpaperPreview) return false

            val excluded = excludedPackagesProvider()
            if (excluded.isNotEmpty()) {
                val providerPkg = (widget as? AppWidgetHostView)
                    ?.appWidgetInfo
                    ?.provider
                    ?.packageName
                if (providerPkg != null && excluded.contains(providerPkg)) {
                    return false
                }
            }
            return true
        }

        private fun resolveWidgetRect(widget: View, out: RectF): Boolean {
            val minDim = BackdropGeometry.MIN_TARGET_DIM_DP * density
            val enforcedRect = runCatching {
                XposedHelpers.getObjectField(widget, FIELD_ENFORCED_RECT) as? Rect
            }.getOrNull()
            if (enforcedRect != null && !enforcedRect.isEmpty &&
                enforcedRect.right <= widget.width + 2 &&
                enforcedRect.bottom <= widget.height + 2
            ) {
                val l = enforcedRect.left.toFloat().coerceAtLeast(0f)
                val t = enforcedRect.top.toFloat().coerceAtLeast(0f)
                val r = enforcedRect.right.toFloat().coerceAtMost(widget.width.toFloat())
                val b = enforcedRect.bottom.toFloat().coerceAtMost(widget.height.toFloat())
                if (r - l >= minDim && b - t >= minDim) {
                    out.set(l, t, r, b)
                    return true
                }
            }

            // Fallback to verified RoundedCornerEnforcement.Companion when enforcedRectangle is empty.
            val rceCompanion = getRoundedCornerCompanion(widget.javaClass.classLoader)
            if (rceCompanion != null) {
                val computed = runCatching {
                    val bgView = XposedHelpers.callMethod(
                        rceCompanion,
                        METHOD_FIND_BACKGROUND,
                        widget,
                    ) as? View ?: return@runCatching false
                    val optedOut = XposedHelpers.callMethod(
                        rceCompanion,
                        METHOD_HAS_OPTED_OUT,
                        bgView,
                    ) as? Boolean ?: false
                    if (optedOut) return@runCatching false
                    scratchRect.setEmpty()
                    XposedHelpers.callMethod(
                        rceCompanion,
                        METHOD_COMPUTE_ROUNDED_RECT,
                        widget,
                        bgView,
                        scratchRect,
                    )
                    !scratchRect.isEmpty &&
                        scratchRect.right <= widget.width + 2 &&
                        scratchRect.bottom <= widget.height + 2
                }.getOrDefault(false)
                if (computed) {
                    val l = scratchRect.left.toFloat().coerceAtLeast(0f)
                    val t = scratchRect.top.toFloat().coerceAtLeast(0f)
                    val r = scratchRect.right.toFloat().coerceAtMost(widget.width.toFloat())
                    val b = scratchRect.bottom.toFloat().coerceAtMost(widget.height.toFloat())
                    if (r - l >= minDim && b - t >= minDim) {
                        out.set(l, t, r, b)
                        return true
                    }
                }
            }

            val l = widget.paddingLeft.toFloat()
            val t = widget.paddingTop.toFloat()
            val r = (widget.width - widget.paddingRight).toFloat()
            val b = (widget.height - widget.paddingBottom).toFloat()
            if (r - l < minDim || b - t < minDim) return false
            out.set(l, t, r, b)
            return true
        }

        private fun resolveWidgetCornerRadius(widget: View, rect: RectF): Float {
            val maxAllowed = min(rect.width(), rect.height()) * 0.5f
            val enforced = runCatching {
                XposedHelpers.getFloatField(widget, FIELD_ENFORCED_CORNER_RADIUS)
            }.getOrDefault(0f)
            if (enforced > 0f && enforced.isFinite()) {
                return min(enforced, maxAllowed)
            }

            val rceCompanion = getRoundedCornerCompanion(widget.javaClass.classLoader)
            if (rceCompanion != null) {
                val systemRadius = runCatching {
                    XposedHelpers.callMethod(
                        rceCompanion,
                        METHOD_COMPUTE_ENFORCED_RADIUS,
                        widget.context,
                    ) as? Float ?: 0f
                }.getOrDefault(0f)
                if (systemRadius > 0f && systemRadius.isFinite()) {
                    return min(systemRadius, maxAllowed)
                }
            }

            return BackdropGeometry.computeTileCornerRadius(rect.width(), rect.height(), density)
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
        private const val FIELD_ENFORCED_RECT = "enforcedRectangle"
        private const val FIELD_ENFORCED_CORNER_RADIUS = "enforcedCornerRadius"
        private const val FIELD_IS_WALLPAPER_PREVIEW = "isForWallPaperPreview"
        private const val CLASS_ROUNDED_CORNER_ENFORCEMENT =
            "com.honeyspace.ui.common.widget.RoundedCornerEnforcement"
        private const val FIELD_COMPANION = "Companion"
        private const val METHOD_FIND_BACKGROUND = "findBackground"
        private const val METHOD_HAS_OPTED_OUT = "hasAppWidgetOptedOut"
        private const val METHOD_COMPUTE_ROUNDED_RECT = "computeRoundedRectangle"
        private const val METHOD_COMPUTE_ENFORCED_RADIUS = "computeEnforcedRadius"
        private const val FULL_SCREEN_WIDTH_RATIO = 0.96f
        private const val FULL_SCREEN_HEIGHT_RATIO = 0.68f
        private const val USABLE_SCREEN_WIDTH_RATIO = 0.94f
        private const val USABLE_SCREEN_HEIGHT_RATIO = 0.68f
        private const val HOME_WIDGET_BLUR_TINT_OPACITY = 0.28f

        private fun isEffectiveVisible(view: View): Boolean {
            var current: View? = view
            var depth = 0
            while (current != null && depth < 10) {
                if (current.visibility != View.VISIBLE || current.alpha <= 0.05f) {
                    return false
                }
                current = current.parent as? View
                depth += 1
            }
            return true
        }

        @Volatile
        private var cachedRceResolved = false

        @Volatile
        private var cachedRceCompanion: Any? = null

        private fun getRoundedCornerCompanion(classLoader: ClassLoader?): Any? {
            if (cachedRceResolved) return cachedRceCompanion
            if (classLoader == null) return null
            cachedRceCompanion = runCatching {
                val cls = XposedHelpers.findClassIfExists(CLASS_ROUNDED_CORNER_ENFORCEMENT, classLoader)
                    ?: return@runCatching null
                XposedHelpers.getStaticObjectField(cls, FIELD_COMPANION)
            }.getOrNull()
            cachedRceResolved = true
            return cachedRceCompanion
        }
    }
}
