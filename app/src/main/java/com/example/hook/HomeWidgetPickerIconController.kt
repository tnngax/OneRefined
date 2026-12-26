package com.example.hook

import android.appwidget.AppWidgetHostView
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

/**
 * Applies dark-mode icon transformation to app header icons inside One UI Home's Widget picker
 * (`com.honeyspace.ui.honeypots.widgetlist.*` / `WidgetList` / `AddWidget`) while leaving widget
 * preview thumbnails, `AppWidgetHostView` instances, and UI chrome glyphs untouched.
 */
internal class HomeWidgetPickerIconController(
    private val darkIconController: HomeDarkIconController,
) {
    @Volatile
    private var widgetListContainerClassRef: Class<*>? = null

    @Volatile
    private var listHeaderContainerClassRef: Class<*>? = null

    @Volatile
    private var listExpandContainerClassRef: Class<*>? = null

    @Volatile
    private var addWidgetViewClassRef: Class<*>? = null

    private val rawPickerIcons = WeakHashMap<ImageView, Drawable>()
    private val nonAdaptivePickerIcons = WeakHashMap<ImageView, Drawable>()
    private val pendingUpdates = WeakHashMap<ImageView, Unit>()
    private val pickerViewCache = WeakHashMap<View, Boolean>()
    private val dispatchTargetClassCache = ConcurrentHashMap<Class<*>, Boolean>()
    private val excludedContainerIdCache = ConcurrentHashMap<Int, Boolean>()
    private val excludedImageIdCache = ConcurrentHashMap<Int, Boolean>()

    fun setTargetClasses(
        widgetListContainerClass: Class<*>? = null,
        listHeaderContainerClass: Class<*>? = null,
        listExpandContainerClass: Class<*>? = null,
        addWidgetViewClass: Class<*>? = null,
    ) {
        widgetListContainerClassRef = widgetListContainerClass
        listHeaderContainerClassRef = listHeaderContainerClass
        listExpandContainerClassRef = listExpandContainerClass
        addWidgetViewClassRef = addWidgetViewClass
        dispatchTargetClassCache.clear()
    }

    fun onDarkIconsChanged() {
        val enabled = darkIconController.isEnabled
        val entries = synchronized(this) {
            nonAdaptivePickerIcons.clear()
            rawPickerIcons.entries.toList()
        }
        entries.forEach { (iv, raw) ->
            iv.post {
                if (!enabled || !isInsideWidgetPickerContextOrTree(iv)) {
                    if (iv.drawable !== raw && darkIconController.isDarkIconDrawable(iv.drawable)) {
                        iv.setImageDrawable(raw)
                    }
                } else {
                    val replaced = darkIconController.transformDrawable(
                        view = iv,
                        incoming = raw,
                        labelHint = extractWidgetRowLabelHint(iv),
                        componentHint = extractWidgetRowComponentHint(iv),
                    )
                    if (replaced != null && iv.drawable !== replaced) {
                        iv.setImageDrawable(replaced)
                    }
                }
            }
        }
    }

    fun onImageViewSetDrawable(iv: ImageView, incoming: Drawable?): Drawable? {
        if (incoming == null || darkIconController.isDarkIconDrawable(incoming)) return incoming
        if (!isWidgetPickerAppIconCandidate(iv, incoming)) return incoming
        if (!darkIconController.isEnabled) return incoming
        val replaced = darkIconController.transformDrawable(
            view = iv,
            incoming = incoming,
            labelHint = extractWidgetRowLabelHint(iv),
            componentHint = extractWidgetRowComponentHint(iv),
        ) ?: return incoming
        if (replaced !== incoming) {
            synchronized(this) {
                rawPickerIcons[iv] = incoming
                nonAdaptivePickerIcons.remove(iv)
            }
            return replaced
        }
        return incoming
    }

    fun onImageViewSetBitmap(iv: ImageView, incoming: Bitmap?): Bitmap? {
        if (incoming == null || !darkIconController.isEnabled) return incoming
        if (!isWidgetPickerAppBitmapCandidate(iv, incoming)) return incoming
        return darkIconController.transformBitmapForView(iv, incoming) ?: incoming
    }

    fun onDispatchDraw(viewGroup: ViewGroup): Boolean {
        if (!isDispatchScanTarget(viewGroup)) return false
        if (!darkIconController.isEnabled) return true
        scanWidgetPickerTree(viewGroup, maxDepth = MAX_SCAN_DEPTH)
        return true
    }

    private fun isDispatchScanTarget(viewGroup: ViewGroup): Boolean {
        val cls = viewGroup.javaClass
        dispatchTargetClassCache[cls]?.let { return it }
        val isTarget = when {
            widgetListContainerClassRef?.isInstance(viewGroup) == true -> true
            listHeaderContainerClassRef?.isInstance(viewGroup) == true -> true
            listExpandContainerClassRef?.isInstance(viewGroup) == true -> true
            addWidgetViewClassRef?.isInstance(viewGroup) == true -> true
            else -> {
                val clsName = cls.name
                clsName.length >= 16 && (
                    (clsName.startsWith(PREFIX_HONEYSPACE_WIDGETLIST) &&
                        !isExcludedClassName(clsName)) ||
                        (clsName.startsWith(PREFIX_LAUNCHER_WIDGET) &&
                            !isExcludedClassName(clsName)) ||
                        (isWidgetPickerNameMatch(clsName) && !isExcludedClassName(clsName))
                    )
            }
        }
        dispatchTargetClassCache[cls] = isTarget
        return isTarget
    }

    private fun scanWidgetPickerTree(view: View, maxDepth: Int) {
        if (view.visibility != View.VISIBLE) return
        if (isExcludedWidgetPickerViewOrAncestor(view)) return
        if (view is ImageView) {
            scheduleDarkenIfEligible(view)
            return
        }
        if (maxDepth <= 0 || view !is ViewGroup) return
        if (isExcludedContainerId(view)) return
        for (i in 0 until view.childCount) {
            val child = view.getChildAt(i) ?: continue
            scanWidgetPickerTree(child, maxDepth - 1)
        }
    }

    private fun scheduleDarkenIfEligible(iv: ImageView) {
        val current = iv.drawable ?: return
        if (darkIconController.isDarkIconDrawable(current)) return
        synchronized(this) {
            if (nonAdaptivePickerIcons[iv] === current) return
            if (pendingUpdates.containsKey(iv)) return
        }
        if (!isWidgetPickerAppIconCandidate(iv, current)) return

        synchronized(this) {
            if (pendingUpdates.containsKey(iv)) return
            pendingUpdates[iv] = Unit
        }
        iv.post {
            synchronized(this) {
                pendingUpdates.remove(iv)
            }
            if (!darkIconController.isEnabled) return@post
            val live = iv.drawable ?: return@post
            if (darkIconController.isDarkIconDrawable(live)) return@post
            if (!isWidgetPickerAppIconCandidate(iv, live)) return@post
            val replaced = darkIconController.transformDrawable(
                view = iv,
                incoming = live,
                labelHint = extractWidgetRowLabelHint(iv),
                componentHint = extractWidgetRowComponentHint(iv),
            )
            if (replaced != null && replaced !== live) {
                synchronized(this) {
                    rawPickerIcons[iv] = live
                    nonAdaptivePickerIcons.remove(iv)
                }
                iv.setImageDrawable(replaced)
            } else {
                synchronized(this) {
                    nonAdaptivePickerIcons[iv] = live
                }
            }
        }
    }

    private fun isWidgetPickerAppIconCandidate(iv: ImageView, drawable: Drawable): Boolean {
        if (!isInsideWidgetPickerContextOrTree(iv)) return false
        if (iv.colorFilter != null || iv.imageTintList != null) return false
        if (isExcludedImageViewId(iv)) return false
        val density = iv.resources.displayMetrics.density
        if (!darkIconController.isEligibleAppIconDrawable(drawable, density)) return false
        val iw = drawable.intrinsicWidth
        val ih = drawable.intrinsicHeight
        if (iw > 0 && ih > 0 && max(iw, ih) / density > MAX_DRAWABLE_DP) {
            return false
        }
        if (!darkIconController.hasFilledPlateOrChromaticDrawable(drawable)) return false
        if (!isIconSizeWithinBounds(iv, density)) return false
        return true
    }

    private fun isWidgetPickerAppBitmapCandidate(iv: ImageView, bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return false
        if (!isInsideWidgetPickerContextOrTree(iv)) return false
        if (iv.colorFilter != null || iv.imageTintList != null) return false
        if (isExcludedImageViewId(iv)) return false
        if (!darkIconController.hasFilledPlateOrChromaticBitmap(bitmap)) return false
        val density = iv.resources.displayMetrics.density
        val minBmpDp = min(bitmap.width, bitmap.height) / density
        val maxBmpDp = max(bitmap.width, bitmap.height) / density
        if (minBmpDp < MIN_ICON_DP || maxBmpDp > MAX_DRAWABLE_DP) return false
        if (minBmpDp / maxBmpDp < MIN_ASPECT_RATIO) return false
        if (!isIconSizeWithinBounds(iv, density)) return false
        return true
    }

    private fun isIconSizeWithinBounds(iv: ImageView, density: Float): Boolean {
        val w = if (iv.width > 0) iv.width else iv.layoutParams?.width ?: 0
        val h = if (iv.height > 0) iv.height else iv.layoutParams?.height ?: 0
        if (w <= 0 || h <= 0) return true
        val wDp = w / density
        val hDp = h / density
        if (wDp < MIN_ICON_DP || hDp < MIN_ICON_DP || wDp > MAX_ICON_DP || hDp > MAX_ICON_DP) {
            return false
        }
        return min(wDp, hDp) / max(wDp, hDp) >= MIN_ASPECT_RATIO
    }

    private fun isInsideWidgetPickerContextOrTree(iv: ImageView): Boolean {
        val cached = pickerViewCache[iv]
        if (cached != null && !cached) return false
        val result = resolveInsideWidgetPicker(iv)
        if (result || iv.isAttachedToWindow) {
            pickerViewCache[iv] = result
        }
        return result
    }

    private fun resolveInsideWidgetPicker(iv: ImageView): Boolean {
        if (isExcludedWidgetPickerViewOrAncestor(iv)) return false
        var current: Any? = iv
        var depth = 0
        var hitPickerAncestor = false
        while (current is View && depth < 24) {
            if (isExcludedWidgetPickerViewOrAncestor(current)) return false
            if (isExcludedContainerId(current)) return false
            val clsName = current.javaClass.name
            if (!hitPickerAncestor && (
                    widgetListContainerClassRef?.isInstance(current) == true ||
                        listHeaderContainerClassRef?.isInstance(current) == true ||
                        listExpandContainerClassRef?.isInstance(current) == true ||
                        addWidgetViewClassRef?.isInstance(current) == true ||
                        clsName.startsWith(PREFIX_HONEYSPACE_WIDGETLIST) ||
                        clsName.startsWith(PREFIX_LAUNCHER_WIDGET) ||
                        isWidgetPickerNameMatch(clsName)
                    )
            ) {
                hitPickerAncestor = true
            }
            current = current.parent
            depth += 1
        }
        if (hitPickerAncestor) return true
        val activity = HomeDockBackdropController.findActivity(iv.context)
        val actName = activity?.javaClass?.name ?: return false
        return isWidgetPickerNameMatch(actName)
    }

    private fun isWidgetPickerNameMatch(clsName: String): Boolean {
        return clsName.contains("WidgetList", ignoreCase = true) ||
            clsName.contains("WidgetPicker", ignoreCase = true) ||
            clsName.contains("AddWidget", ignoreCase = true) ||
            clsName.contains("ListHeaderContainer", ignoreCase = true)
    }

    private fun isExcludedWidgetPickerViewOrAncestor(view: View): Boolean {
        if (view is AppWidgetHostView) return true
        return isExcludedClassName(view.javaClass.name)
    }

    private fun isExcludedClassName(clsName: String): Boolean {
        return clsName.contains("AppWidgetHost", ignoreCase = true) ||
            clsName.contains("AppWidgetView", ignoreCase = true) ||
            clsName.contains("StackedWidget", ignoreCase = true) ||
            clsName.contains("WidgetPreview", ignoreCase = true) ||
            clsName.contains("PreviewContainer", ignoreCase = true) ||
            clsName.contains("ListExpandCell", ignoreCase = true) ||
            clsName.contains("WidgetCell", ignoreCase = true) ||
            clsName.contains("ExpandCell", ignoreCase = true) ||
            clsName.contains("Workspace", ignoreCase = true) ||
            clsName.contains("Hotseat", ignoreCase = true) ||
            clsName.contains("CellLayout", ignoreCase = true) ||
            clsName.contains("FolderIcon", ignoreCase = true) ||
            clsName.contains("OpenFolder", ignoreCase = true) ||
            clsName.contains("IconView", ignoreCase = true) ||
            clsName.contains("TaskList", ignoreCase = true) ||
            clsName.contains("TaskScene", ignoreCase = true) ||
            clsName.contains("TaskIcon", ignoreCase = true) ||
            clsName.contains("PageIndicator", ignoreCase = true) ||
            clsName.contains("Applist", ignoreCase = true) ||
            clsName.contains("AppsEdge", ignoreCase = true)
    }

    private fun isExcludedContainerId(view: View): Boolean {
        val id = view.id
        if (id == View.NO_ID) return false
        excludedContainerIdCache[id]?.let { return it }
        val name = runCatching { view.resources.getResourceEntryName(id) }.getOrNull()
            ?: return false
        val lower = name.lowercase()
        val excluded = lower.contains("preview") ||
            lower.contains("expand_cell") ||
            lower.contains("widget_cell") ||
            lower.contains("search_bar") ||
            lower.contains("search_wrapper") ||
            lower.contains("remote_view") ||
            lower.contains("template")
        excludedContainerIdCache[id] = excluded
        return excluded
    }

    private fun isExcludedImageViewId(iv: ImageView): Boolean {
        val id = iv.id
        if (id == View.NO_ID) return false
        excludedImageIdCache[id]?.let { return it }
        val name = runCatching { iv.resources.getResourceEntryName(id) }.getOrNull()
            ?: return false
        val lower = name.lowercase()
        val excluded = lower.contains("preview") ||
            lower.contains("thumb") ||
            lower.contains("arrow") ||
            lower.contains("chevron") ||
            lower.contains("expand") ||
            lower.contains("collapse") ||
            lower.contains("menu") ||
            lower.contains("voice") ||
            lower.contains("clear") ||
            lower.contains("search") ||
            lower.contains("more") ||
            lower.contains("back") ||
            lower.contains("close") ||
            lower.contains("divider") ||
            lower.contains("badge") ||
            lower.contains("wallpaper") ||
            lower.contains("avatar") ||
            lower.contains("contact") ||
            lower.contains("photo") ||
            lower.contains("delete") ||
            lower.contains("dot") ||
            lower.contains("indicator") ||
            lower.contains("handle") ||
            lower.contains("grab") ||
            lower.contains("check") ||
            lower.contains("radio") ||
            lower.contains("switch") ||
            lower.contains("cancel")
        excludedImageIdCache[id] = excluded
        return excluded
    }

    /**
     * Widget picker header rows commonly hold `[appIcon, appName, widgetCount, expandArrow]`,
     * so standard multi-item container guards would stop before reading the sibling app name.
     * Collect the primary non-numeric sibling TextView inside the row before reaching a RecyclerView/ListView.
     */
    private fun extractWidgetRowLabelHint(iv: ImageView): String? {
        var current: View? = iv.parent as? ViewGroup ?: return null
        var depth = 0
        while (current is ViewGroup && depth < 3) {
            if (isListContainer(current)) break
            for (i in 0 until current.childCount) {
                val child = current.getChildAt(i)
                if (child is TextView) {
                    val text = child.text?.toString()?.trim()
                    if (!text.isNullOrEmpty() && !isNumericBadgeText(text)) {
                        return text
                    }
                }
            }
            current = current.parent as? ViewGroup
            depth += 1
        }
        return null
    }

    private fun extractWidgetRowComponentHint(iv: ImageView): Any? {
        iv.tag?.let { return it }
        var current: View? = iv.parent as? ViewGroup ?: return null
        var depth = 0
        while (current is ViewGroup && depth < 3) {
            if (isListContainer(current)) break
            current.tag?.let { return it }
            current = current.parent as? ViewGroup
            depth += 1
        }
        return null
    }

    private fun isListContainer(viewGroup: ViewGroup): Boolean {
        val name = viewGroup.javaClass.name
        return name.contains("RecyclerView", ignoreCase = true) ||
            name.contains("ListView", ignoreCase = true) ||
            name.contains("GridLayout", ignoreCase = true) ||
            name.contains("ViewPager", ignoreCase = true) ||
            name.contains("WidgetListContainer", ignoreCase = true)
    }

    private fun isNumericBadgeText(text: String): Boolean {
        if (text.length > 4) return false
        return text.all { it.isDigit() }
    }

    companion object {
        private const val PREFIX_HONEYSPACE_WIDGETLIST = "com.honeyspace.ui.honeypots.widgetlist."
        private const val PREFIX_LAUNCHER_WIDGET = "com.sec.android.app.launcher.widget."
        private const val MIN_ICON_DP = 16f
        private const val MAX_ICON_DP = 76f
        private const val MAX_DRAWABLE_DP = 140f
        private const val MIN_ASPECT_RATIO = 0.82f
        private const val MAX_SCAN_DEPTH = 10
    }
}
