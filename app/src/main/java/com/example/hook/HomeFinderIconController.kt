package com.example.hook

import android.appwidget.AppWidgetHostView
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

/**
 * Applies dark-mode icon transformation to One UI Finder app icons rendered inside
 * `SearchActivity` / `GestureControlView` / `EnterAnimateRecyclerView` (`#card_list`)
 * without altering UI chrome glyphs (search bar, voice mic, 3-dot menu, clear button)
 * or touching widgets/workspace/dock/folder views.
 */
internal class HomeFinderIconController(
    private val darkIconController: HomeDarkIconController,
) {
    @Volatile
    private var gestureControlClassRef: Class<*>? = null

    @Volatile
    private var searchRecyclerClassRef: Class<*>? = null

    private val rawFinderIcons = WeakHashMap<ImageView, Drawable>()
    private val nonAdaptiveFinderIcons = WeakHashMap<ImageView, Drawable>()
    private val pendingUpdates = WeakHashMap<ImageView, Unit>()
    private val finderViewCache = WeakHashMap<View, Boolean>()
    private val excludedContainerIdCache = ConcurrentHashMap<Int, Boolean>()
    private val excludedImageIdCache = ConcurrentHashMap<Int, Boolean>()

    fun setTargetClasses(
        gestureControlClass: Class<*>?,
        searchRecyclerClass: Class<*>?,
    ) {
        gestureControlClassRef = gestureControlClass
        searchRecyclerClassRef = searchRecyclerClass
    }

    fun onDarkIconsChanged() {
        val enabled = darkIconController.isEnabled
        nonAdaptiveFinderIcons.clear()
        rawFinderIcons.entries.toList().forEach { (iv, raw) ->
            iv.post {
                if (!enabled || !isInsideFinderContextOrTree(iv)) {
                    if (iv.drawable !== raw) {
                        iv.setImageDrawable(raw)
                    }
                } else {
                    val replaced = darkIconController.transformDrawable(iv, raw)
                    if (replaced != null && iv.drawable !== replaced) {
                        iv.setImageDrawable(replaced)
                    }
                }
            }
        }
    }

    fun onImageViewSetDrawable(iv: ImageView, incoming: Drawable?): Drawable? {
        if (incoming == null || darkIconController.isDarkIconDrawable(incoming)) return incoming
        if (!isFinderAppIconCandidate(iv, incoming)) return incoming
        rawFinderIcons[iv] = incoming
        if (!darkIconController.isEnabled) return incoming
        return darkIconController.transformDrawable(iv, incoming) ?: incoming
    }

    fun onImageViewSetBitmap(iv: ImageView, incoming: Bitmap?): Bitmap? {
        if (incoming == null || !darkIconController.isEnabled) return incoming
        if (!isFinderAppBitmapCandidate(iv, incoming)) return incoming
        return darkIconController.transformBitmapForView(iv, incoming) ?: incoming
    }

    fun onDispatchDraw(viewGroup: ViewGroup): Boolean {
        val isRecycler = searchRecyclerClassRef?.isInstance(viewGroup) == true
        val isGestureControl = !isRecycler && gestureControlClassRef?.isInstance(viewGroup) == true
        if (!isRecycler && !isGestureControl) return false
        if (!darkIconController.isEnabled) return true

        scanFinderTree(viewGroup, maxDepth = if (isRecycler) 10 else 12)
        return true
    }

    private fun scanFinderTree(view: View, maxDepth: Int) {
        if (view.visibility != View.VISIBLE) return
        if (isExcludedFinderViewOrAncestor(view)) return
        if (view is ImageView) {
            scheduleDarkenIfEligible(view)
            return
        }
        if (maxDepth <= 0 || view !is ViewGroup) return
        if (isExcludedContainerId(view)) return
        for (i in 0 until view.childCount) {
            scanFinderTree(view.getChildAt(i), maxDepth - 1)
        }
    }

    private fun scheduleDarkenIfEligible(iv: ImageView) {
        val current = iv.drawable ?: return
        if (darkIconController.isDarkIconDrawable(current)) return
        if (nonAdaptiveFinderIcons[iv] === current) return
        if (!isFinderAppIconCandidate(iv, current)) return
        if (pendingUpdates.containsKey(iv)) return

        pendingUpdates[iv] = Unit
        iv.post {
            pendingUpdates.remove(iv)
            if (!darkIconController.isEnabled) return@post
            val live = iv.drawable ?: return@post
            if (darkIconController.isDarkIconDrawable(live)) return@post
            if (!isFinderAppIconCandidate(iv, live)) return@post
            rawFinderIcons[iv] = live
            val replaced = darkIconController.transformDrawable(iv, live)
            if (replaced != null && replaced !== live) {
                nonAdaptiveFinderIcons.remove(iv)
                iv.setImageDrawable(replaced)
            } else {
                nonAdaptiveFinderIcons[iv] = live
            }
        }
    }

    private fun isFinderAppIconCandidate(iv: ImageView, drawable: Drawable): Boolean {
        if (!isInsideFinderContextOrTree(iv)) return false
        if (iv.colorFilter != null || iv.imageTintList != null) return false
        if (isExcludedImageViewId(iv)) return false
        val density = iv.resources.displayMetrics.density
        if (!darkIconController.isEligibleAppIconDrawable(drawable, density)) return false
        if (!darkIconController.hasFilledPlateOrChromaticDrawable(drawable)) return false
        if (iv.width > 0 && iv.height > 0) {
            val wDp = iv.width / density
            val hDp = iv.height / density
            if (wDp < MIN_ICON_DP || hDp < MIN_ICON_DP || wDp > MAX_ICON_DP || hDp > MAX_ICON_DP) {
                return false
            }
            if (min(wDp, hDp) / max(wDp, hDp) < 0.80f) return false
        }
        return true
    }

    private fun isFinderAppBitmapCandidate(iv: ImageView, bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return false
        if (!isInsideFinderContextOrTree(iv)) return false
        if (iv.colorFilter != null || iv.imageTintList != null) return false
        if (isExcludedImageViewId(iv)) return false
        if (!darkIconController.hasFilledPlateOrChromaticBitmap(bitmap)) return false
        val density = iv.resources.displayMetrics.density
        val minBmpDp = min(bitmap.width, bitmap.height) / density
        val maxBmpDp = max(bitmap.width, bitmap.height) / density
        if (minBmpDp < MIN_ICON_DP || maxBmpDp > 140f) return false
        if (minBmpDp / maxBmpDp < 0.78f) return false
        if (iv.width > 0 && iv.height > 0) {
            val wDp = iv.width / density
            val hDp = iv.height / density
            if (wDp < MIN_ICON_DP || hDp < MIN_ICON_DP || wDp > MAX_ICON_DP || hDp > MAX_ICON_DP) {
                return false
            }
        }
        return true
    }

    private fun isInsideFinderContextOrTree(iv: ImageView): Boolean {
        val cached = finderViewCache[iv]
        if (cached != null && !cached) return false
        val result = resolveInsideFinder(iv)
        // Only cache positive/attached decisions to avoid stale results for freshly inflated views.
        if (result || iv.isAttachedToWindow) {
            finderViewCache[iv] = result
        }
        return result
    }

    private fun resolveInsideFinder(iv: ImageView): Boolean {
        if (isExcludedFinderViewOrAncestor(iv)) return false
        var current: Any? = iv
        var depth = 0
        var hitFinderAncestor = false
        while (current is View && depth < 24) {
            if (isExcludedFinderViewOrAncestor(current)) return false
            if (isExcludedContainerId(current)) return false
            val clsName = current.javaClass.name
            if (!hitFinderAncestor && (
                    gestureControlClassRef?.isInstance(current) == true ||
                        searchRecyclerClassRef?.isInstance(current) == true ||
                        clsName.startsWith(PREFIX_HONEYSPACE_SEARCH) ||
                        clsName.startsWith(PREFIX_LAUNCHER_SEARCH)
                    )
            ) {
                hitFinderAncestor = true
            }
            current = current.parent
            depth += 1
        }
        if (hitFinderAncestor) return true
        val activity = HomeDockBackdropController.findActivity(iv.context)
        return activity != null && activity.javaClass.name.contains("SearchActivity", ignoreCase = true)
    }

    private fun isExcludedFinderViewOrAncestor(view: View): Boolean {
        if (view is AppWidgetHostView) return true
        val clsName = view.javaClass.name
        return clsName.contains("AppWidget", ignoreCase = true) ||
            clsName.contains("WidgetHost", ignoreCase = true) ||
            clsName.contains("StackedWidget", ignoreCase = true) ||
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
        val excluded = name == "input_layout" ||
            name == "input_area" ||
            name == "appscreen_search_bar_container" ||
            name == "app_search_wrapper" ||
            name == "history_item_layout"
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
        val excluded = lower.contains("menu") ||
            lower.contains("voice") ||
            lower.contains("clear") ||
            lower.contains("search") ||
            lower.contains("more") ||
            lower.contains("back") ||
            lower.contains("close") ||
            lower.contains("arrow") ||
            lower.contains("chevron") ||
            lower.contains("divider") ||
            lower.contains("badge") ||
            lower.contains("wallpaper") ||
            lower.contains("thumb") ||
            lower.contains("preview") ||
            lower.contains("avatar") ||
            lower.contains("contact") ||
            lower.contains("photo") ||
            lower.contains("delete")
        excludedImageIdCache[id] = excluded
        return excluded
    }

    companion object {
        private const val PREFIX_HONEYSPACE_SEARCH = "com.honeyspace.search."
        private const val PREFIX_LAUNCHER_SEARCH = "com.sec.android.app.launcher.search."
        private const val MIN_ICON_DP = 16f
        private const val MAX_ICON_DP = 92f
    }
}
