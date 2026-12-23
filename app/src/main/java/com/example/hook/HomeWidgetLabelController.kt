package com.example.hook

import android.appwidget.AppWidgetHostView
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.example.data.PrefsContract
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Displays widget labels cleanly underneath One UI Home widgets without injecting child views
 * into [com.honeyspace.ui.honeypots.workspace.presentation.WorkspaceCellLayout] or clipping inside
 * [com.honeyspace.ui.common.widget.HoneyAppWidgetHostView].
 *
 * Strategy:
 * 1. Shrinks each widget's uniform scale factor slightly (around 9–18% depending on row span) so
 *    there is dedicated vertical space underneath the widget card inside its own grid cell.
 * 2. Centers the shrunk widget horizontally via an exact `pivotX` so `translationX` stays `0f`
 *    (preventing left-shift if One UI resets `translationX` while dragging/moving widgets); falls
 *    back to `translationX` only if `baseScale > 1f`.
 * 3. Draws a single-line ellipsized label directly onto the parent `WorkspaceCellLayout` canvas
 *    in `dispatchDraw`, styled to match a sibling `IconView` on the same workspace page.
 */
internal class HomeWidgetLabelController {

    @Volatile
    private var enabled: Boolean = PrefsContract.DEFAULT_HOME_WIDGET_LABELS_ENABLED

    @Volatile
    private var widgetClassRef: Class<*>? = null

    @Volatile
    private var iconViewClassRef: Class<*>? = null

    @Volatile
    private var folderIconViewClassRef: Class<*>? = null

    private val baseScales = WeakHashMap<View, Float>()
    private val trackedCellLayouts = WeakHashMap<ViewGroup, Boolean>()
    private val labelCache = LruCache<String, String>(96)
    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Color.WHITE
        setShadowLayer(2f, 0f, 1f, DEFAULT_SHADOW_COLOR)
    }

    private var hasCachedIconStyle = false
    private var cachedTextSizePx = 0f
    private var cachedTypeface: Typeface? = null
    private var cachedTextColor = Color.WHITE
    private var cachedShadowRadius = 2f
    private var cachedShadowDx = 0f
    private var cachedShadowDy = 1f
    private var cachedShadowColor = DEFAULT_SHADOW_COLOR
    private var cachedLetterSpacing = 0f

    fun setTargetClasses(
        widgetClass: Class<*>?,
        iconViewClass: Class<*>?,
        folderIconViewClass: Class<*>?,
    ) {
        widgetClassRef = widgetClass
        iconViewClassRef = iconViewClass
        folderIconViewClassRef = folderIconViewClass
    }

    fun updateSettings(enabled: Boolean) {
        val changed = this.enabled != enabled
        this.enabled = enabled
        if (changed) {
            baseScales.keys.toList().forEach { widget ->
                widget.post {
                    applyScale(widget)
                    (widget.parent as? View)?.invalidate()
                }
            }
            trackedCellLayouts.keys.toList().forEach { layout ->
                layout.invalidate()
            }
        }
    }

    fun onResizeScaleResult(widget: View, resizeResult: Any?) {
        val scale = extractScaleToResize(resizeResult)
        if (scale != null && scale > 0.05f && scale.isFinite()) {
            baseScales[widget] = scale
        }
        applyScale(widget)
    }

    fun applyScale(widget: View) {
        if (isWallpaperPreview(widget)) return
        if (widget.width <= 0 || widget.height <= 0) return

        val baseScale = baseScales[widget]
            ?: resolveBaseScaleFromField(widget)?.also { baseScales[widget] = it }
            ?: run {
                // Avoid recording a shrunk scale if we never saw the native resize result.
                if (enabled) return
                widget.scaleX.takeIf { it > 0.05f && it.isFinite() } ?: return
            }

        val density = widget.resources.displayMetrics.density
        val targetScale: Float
        val targetPivotX: Float
        val targetTranslationX: Float
        if (enabled) {
            val slotW = widget.width * baseScale
            val slotH = widget.height * baseScale
            val reservedPx = density * RESERVED_LABEL_HEIGHT_DP
            val scaleFactor = if (slotH > reservedPx * 1.5f) {
                ((slotH - reservedPx) / slotH).coerceIn(MIN_SCALE_FACTOR, 1f)
            } else {
                1f
            }
            targetScale = baseScale * scaleFactor
            if (baseScale <= 1f && targetScale < 0.999f) {
                targetPivotX = ((widget.width * 0.5f) * (baseScale - targetScale) / (1f - targetScale))
                    .coerceIn(0f, widget.width.toFloat())
                targetTranslationX = 0f
            } else {
                targetPivotX = 0f
                targetTranslationX = (slotW - widget.width * targetScale) * 0.5f
            }
        } else {
            targetScale = baseScale
            targetPivotX = 0f
            targetTranslationX = 0f
        }

        if (abs(widget.pivotX - targetPivotX) > TRANSLATION_EPSILON) {
            widget.pivotX = targetPivotX
        }
        if (abs(widget.pivotY) > TRANSLATION_EPSILON) {
            widget.pivotY = 0f
        }
        // Guard against recursive requestLayout() loops: HoneyAppWidgetHostView overrides
        // setScaleX/setScaleY and unconditionally calls requestLayout().
        if (abs(widget.scaleX - targetScale) > SCALE_EPSILON) {
            widget.scaleX = targetScale
        }
        if (abs(widget.scaleY - targetScale) > SCALE_EPSILON) {
            widget.scaleY = targetScale
        }
        if (abs(widget.translationX - targetTranslationX) > TRANSLATION_EPSILON) {
            widget.translationX = targetTranslationX
        }
        if (abs(widget.translationY) > TRANSLATION_EPSILON) {
            widget.translationY = 0f
        }
    }

    fun drawLabelsForCellLayout(cellLayout: ViewGroup, canvas: Canvas) {
        trackedCellLayouts[cellLayout] = true
        if (!enabled) return
        val widgetCls = widgetClassRef ?: return
        val childCount = cellLayout.childCount
        if (childCount <= 0) return

        captureSiblingIconStyleIfPresent(cellLayout)
        configureLabelPaint(cellLayout.resources.displayMetrics.density)
        val baseAlpha = Color.alpha(cachedTextColor)
        val fontMetrics = labelPaint.fontMetrics
        val textHeight = fontMetrics.descent - fontMetrics.ascent
        val density = cellLayout.resources.displayMetrics.density
        val gapPx = density * LABEL_TOP_GAP_DP
        val sidePadPx = density * LABEL_SIDE_PADDING_DP

        for (i in 0 until childCount) {
            val child = cellLayout.getChildAt(i) ?: continue
            if (!widgetCls.isInstance(child)) continue
            if (child.visibility != View.VISIBLE || child.alpha <= 0.05f) continue
            if (child.width <= 0 || child.height <= 0) continue
            if (isWallpaperPreview(child)) continue

            val label = resolveWidgetLabel(child) ?: continue
            if (label.isEmpty()) continue

            val baseScale = baseScales[child]
                ?: resolveBaseScaleFromField(child)
                ?: child.scaleX.coerceAtLeast(0.1f)
            val slotW = child.width * baseScale
            val slotBottom = child.top + child.height * baseScale

            val visualLeft = child.left + child.translationX + child.pivotX * (1f - child.scaleX)
            val visualWidth = child.width * child.scaleX
            val visualCenterX = visualLeft + visualWidth * 0.5f
            val enforcedBottom = resolveVisualBottom(child)
            val visualBottom = child.top + child.translationY + enforcedBottom * child.scaleY

            val stripTop = visualBottom + gapPx
            val availableStrip = (slotBottom - stripTop).coerceAtLeast(textHeight)
            val centerY = stripTop + availableStrip * 0.5f
            val baselineY = (centerY - (fontMetrics.ascent + fontMetrics.descent) * 0.5f)
                .coerceAtMost(slotBottom - fontMetrics.descent - density * 1f)

            val maxTextWidth = max(24f, slotW - sidePadPx * 2f)
            val displayText = TextUtils.ellipsize(
                label,
                labelPaint,
                maxTextWidth,
                TextUtils.TruncateAt.END,
            ).toString()

            labelPaint.alpha = (baseAlpha * child.alpha).roundToInt().coerceIn(0, 255)
            canvas.drawText(displayText, visualCenterX, baselineY, labelPaint)
        }
        labelPaint.alpha = baseAlpha
    }

    fun detachWidget(widget: View) {
        baseScales.remove(widget)
    }

    fun detachCellLayout(cellLayout: ViewGroup) {
        trackedCellLayouts.remove(cellLayout)
    }

    private fun captureSiblingIconStyleIfPresent(cellLayout: ViewGroup) {
        val iconCls = iconViewClassRef ?: return
        val folderCls = folderIconViewClassRef
        for (i in 0 until cellLayout.childCount) {
            val child = cellLayout.getChildAt(i) ?: continue
            if (!iconCls.isInstance(child)) continue
            if (folderCls != null && folderCls.isInstance(child)) continue
            val textView = child as? TextView ?: continue
            if (textView.textSize <= 0f) continue
            if (textView.visibility != View.VISIBLE) continue

            cachedTextSizePx = textView.textSize
            cachedTypeface = textView.typeface
            cachedTextColor = textView.currentTextColor
            cachedShadowRadius = textView.shadowRadius
            cachedShadowDx = textView.shadowDx
            cachedShadowDy = textView.shadowDy
            cachedShadowColor = textView.shadowColor
            cachedLetterSpacing = textView.letterSpacing
            hasCachedIconStyle = true
            return
        }
    }

    private fun configureLabelPaint(density: Float) {
        if (hasCachedIconStyle) {
            labelPaint.textSize = cachedTextSizePx
            labelPaint.typeface = cachedTypeface
            labelPaint.color = cachedTextColor
            labelPaint.letterSpacing = cachedLetterSpacing
            if (cachedShadowRadius > 0f && cachedShadowColor != 0) {
                labelPaint.setShadowLayer(
                    cachedShadowRadius,
                    cachedShadowDx,
                    cachedShadowDy,
                    cachedShadowColor,
                )
            } else {
                labelPaint.clearShadowLayer()
            }
        } else {
            val scaledDensity = density
            labelPaint.textSize = DEFAULT_LABEL_TEXT_DP * scaledDensity
            labelPaint.typeface = Typeface.DEFAULT
            labelPaint.color = Color.WHITE
            labelPaint.letterSpacing = 0f
            labelPaint.setShadowLayer(2f * density, 0f, 1f * density, DEFAULT_SHADOW_COLOR)
        }
    }

    private fun resolveWidgetLabel(widget: View): String? {
        val hostView = widget as? AppWidgetHostView ?: return null
        val info = hostView.appWidgetInfo ?: return null
        val providerPkg = info.provider?.packageName.orEmpty()
        val cacheKey = "${hostView.appWidgetId}:$providerPkg:${info.label.orEmpty()}"
        labelCache.get(cacheKey)?.let { return it }

        val pm = widget.context.packageManager
        val rawLabel = runCatching { info.loadLabel(pm) }.getOrNull()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: runCatching {
                val appInfo = pm.getApplicationInfo(providerPkg, 0)
                pm.getApplicationLabel(appInfo).toString().trim()
            }.getOrNull()?.takeIf { it.isNotEmpty() }
            ?: return null

        labelCache.put(cacheKey, rawLabel)
        return rawLabel
    }

    private fun resolveVisualBottom(widget: View): Float {
        val enforcedRect = runCatching {
            XposedHelpers.getObjectField(widget, FIELD_ENFORCED_RECT) as? Rect
        }.getOrNull()
        if (enforcedRect != null && !enforcedRect.isEmpty &&
            enforcedRect.bottom > 0 &&
            enforcedRect.bottom <= widget.height + 2
        ) {
            return enforcedRect.bottom.toFloat()
        }
        return (widget.height - widget.paddingBottom).toFloat().coerceAtLeast(widget.height * 0.5f)
    }

    private fun resolveBaseScaleFromField(widget: View): Float? {
        val resizeResult = runCatching {
            XposedHelpers.getObjectField(widget, FIELD_RESIZE_RESULT)
        }.getOrNull() ?: return null
        return extractScaleToResize(resizeResult)
    }

    private fun extractScaleToResize(resizeResult: Any?): Float? {
        if (resizeResult == null) return null
        return runCatching {
            val value = XposedHelpers.callMethod(resizeResult, METHOD_GET_SCALE_TO_RESIZE) as? Float
            value?.takeIf { it > 0.05f && it.isFinite() }
        }.getOrNull()
    }

    private fun isWallpaperPreview(widget: View): Boolean {
        return runCatching {
            XposedHelpers.getBooleanField(widget, FIELD_IS_WALLPAPER_PREVIEW)
        }.getOrDefault(false)
    }

    companion object {
        private const val FIELD_RESIZE_RESULT = "resizeResult"
        private const val FIELD_ENFORCED_RECT = "enforcedRectangle"
        private const val FIELD_IS_WALLPAPER_PREVIEW = "isForWallPaperPreview"
        private const val METHOD_GET_SCALE_TO_RESIZE = "getScaleToResize"

        private const val RESERVED_LABEL_HEIGHT_DP = 21f
        private const val LABEL_TOP_GAP_DP = 2.5f
        private const val LABEL_SIDE_PADDING_DP = 4f
        private const val DEFAULT_LABEL_TEXT_DP = 12.5f
        private const val MIN_SCALE_FACTOR = 0.72f
        private const val SCALE_EPSILON = 0.002f
        private const val TRANSLATION_EPSILON = 0.5f
        private const val DEFAULT_SHADOW_COLOR = 0x99000000.toInt()
    }
}
