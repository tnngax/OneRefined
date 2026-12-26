package com.example.hook

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.util.LruCache
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.PathInterpolator
import android.widget.Checkable
import android.widget.ImageView
import android.widget.TextView
import com.example.data.PrefsContract
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.IdentityHashMap
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Transforms One UI Home's Recents screen (`TaskListContainerView`) into an iOS-style overlapping
 * card stack and applies dark icons to `TaskIconView` headers without hardcoding obfuscated
 * inner ViewGroup names (such as `ie.j0`).
 *
 * Key fixes for One UI 6.1 `RecentsActivity`:
 * 1. Intercepts `dispatchDraw` on BOTH `TaskListContainerView` AND its inner task-list
 *    `ViewGroup` (`ie.j0`), because horizontal scrolling invalidates the inner list directly.
 * 2. Never calls `ImageView.setImageDrawable` synchronously inside `dispatchDraw` — posts
 *    fallback icon darkening onto the view queue to prevent mid-draw layout/invalidation glitches.
 * 3. Uses subtle pixel-level `translationZ` (0..4 px) instead of 20dp+ so cards stay strictly
 *    underneath `clearAllContainer` (Clear All button) and `searchContainer`.
 * 4. Skips horizontal stacking transforms while a card is being swiped vertically to close.
 */
internal class HomeRecentsStackController(
    private val darkIconController: HomeDarkIconController,
) {
    @Volatile
    private var stackEnabled: Boolean = PrefsContract.DEFAULT_HOME_RECENTS_STACK_ENABLED

    @Volatile
    private var taskListContainerClassRef: Class<*>? = null

    @Volatile
    private var taskSceneViewClassRef: Class<*>? = null

    @Volatile
    private var taskIconViewClassRef: Class<*>? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mapLock = Any()
    private val modifiedCards = WeakHashMap<View, SavedCardState>()
    private val cachedListToContainer = WeakHashMap<ViewGroup, WeakReference<ViewGroup>>()
    private val cachedContainerToList = WeakHashMap<ViewGroup, WeakReference<ViewGroup>>()
    private val interestingFieldsCache = WeakHashMap<Class<*>, Array<Field>>()
    private val taskAccessorCache = WeakHashMap<Class<*>, TaskAccessor>()
    private val lockProbeCache = WeakHashMap<Class<*>, LockClassProbe>()
    private val resEntryNameCache = HashMap<Int, String>()
    private val rawTaskIcons = WeakHashMap<ImageView, Drawable>()
    private val pendingIconUpdates = WeakHashMap<ImageView, Unit>()
    private val pkgLabelCache = LruCache<String, String>(64)
    @Volatile
    private var installedAppLabels: InstalledLabelIndex? = null

    @Volatile
    private var installedAppLabelsBuiltAtMs: Long = 0L

    private val labelExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OneRefined-RecentsLabel").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }
    }
    private val loggedAttach = AtomicBoolean(false)
    private val loggedLabelMiss = AtomicBoolean(false)
    private val loggedHeaderProbe = AtomicBoolean(false)

    // Per-frame deduplication because dispatchDraw fires on both container and inner task list.
    private var lastFrameTaskListRef: WeakReference<ViewGroup>? = null
    private var lastFrameContainerRef: WeakReference<ViewGroup>? = null
    private var lastFrameDrawingTime: Long = -1L
    private var lastFrameScrollX: Int = Int.MIN_VALUE
    private var lastFrameListTransX: Float = Float.NaN
    private var lastFrameChildCount: Int = -1
    private var lastFrameViewportW: Int = -1
    private var lastFrameViewportH: Int = -1

    private var cachedMetricsTextSize: Float = -1f
    private var cachedShadowOffsetY: Float = 0f
    private var cachedBaselineOffset: Float = 0f

    private class InstalledLabelIndex(
        val exactLowerSet: Set<String>,
        val prefixesDesc: List<String>,
    )

    private class TaskAccessor(
        val getTask: Method?,
        val taskField: Field?,
        val getTasks: Method?,
        val tasksField: Field?,
        val getTaskList: Method?,
        val taskListField: Field?,
        val getTaskData: Method?,
        val taskDataField: Field?,
        val getPackageName: Method?,
        val getComponent: Method?,
        val getTopComponent: Method?,
        val getValue: Method?,
        val keyField: Field?,
        val componentFields: Array<Field>,
    )

    private class LockClassProbe(
        val lockBoolMethods: Array<Method>,
        val lockBoolFields: Array<Field>,
        val lockValueFields: Array<Field>,
        val childTaskMethods: Array<Method>,
        val childTaskFields: Array<Field>,
    )

    private class TabHitRegion(
        var card: View,
        val bounds: RectF = RectF(),
        var z: Float = 0f,
    )

    private val headerIconRect = RectF()
    private val headerSceneRect = RectF()
    private val hitTestRect = RectF()
    private val hitListBoundsRect = RectF()
    private val hitTestPoint = FloatArray(2)
    private val activePreDrawListeners = WeakHashMap<ViewGroup, ViewTreeObserver.OnPreDrawListener>()
    private val hookedFinderClasses = HashSet<Class<*>>()
    private val tabHitRegions = ArrayList<TabHitRegion>()
    private val tabHitRegionPool = ArrayList<TabHitRegion>()
    private var cachedRegionsListRef: WeakReference<ViewGroup>? = null
    private var cachedRegionsDrawingTime: Long = Long.MIN_VALUE

    private var activeDismissCardRef: WeakReference<View>? = null
    private var activeDismissListRef: WeakReference<ViewGroup>? = null
    private var activeDismissPrevChildCount: Int = -1
    private var activeDismissFadedAtMs: Long = 0L
    private var activeDismissCardRawLeft: Int = Int.MIN_VALUE
    private var prevActiveListRef: WeakReference<ViewGroup>? = null
    private var prevActiveChildCount: Int = -1
    private var prevFrameSequence: Long = 0L
    private val prevVisibleCards = ArrayList<WeakReference<View>>()
    private val stackEaseInterpolator = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)
    private var compactAnimActive: Boolean = false
    private var openAnimActive: Boolean = false
    private var stackAnimStartMs: Long = 0L
    private var animScrollAnchorX: Int = 0
    private val openAnimDoneLists = WeakHashMap<ViewGroup, Boolean>()
    private val attachedSessionListeners = WeakHashMap<ViewGroup, View.OnAttachStateChangeListener>()
    private val focusListeners = WeakHashMap<ViewGroup, ViewTreeObserver.OnWindowFocusChangeListener>()
    private var activeGestureCardRef: WeakReference<View>? = null
    private var gestureContainerRef: WeakReference<ViewGroup>? = null
    private var isCardGestureActive: Boolean = false
    private var lastUpwardGestureTimeMs: Long = 0L
    private var gestureDownY: Float = 0f
    private var gestureMovedUp: Boolean = false
    private var clearAllDismissActive: Boolean = false
    private var clearAllStartMs: Long = 0L
    private var clearAllPeakShiftY: Float = 0f
    private var clearAllMinFade: Float = 1f
    private val clearAllDrivenCards = WeakHashMap<View, Unit>()
    private var lastHandledContainerEventRef: WeakReference<MotionEvent>? = null
    private var lastHandledEventAction: Int = -1
    private var lastHandledEventTime: Long = -1L
    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    // Lightweight offset shadow avoids HWUI regenerating Gaussian blur masks per card per frame.
    private val shadowPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HEADER_SHADOW_COLOR
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private class SavedIconState(
        val viewRef: WeakReference<View>,
        val translationX: Float,
        val translationY: Float,
        val scaleX: Float,
        val scaleY: Float,
        val pivotX: Float,
        val pivotY: Float,
    )

    private class SavedCardState(
        val translationX: Float,
        val translationY: Float,
        val scaleX: Float,
        val scaleY: Float,
        val alpha: Float,
        val elevation: Float,
        val translationZ: Float,
        var appliedTranslationX: Float = Float.NaN,
        var appliedTranslationY: Float = Float.NaN,
        var appliedScale: Float = Float.NaN,
        var appliedAlpha: Float = Float.NaN,
        var appliedZ: Float = Float.NaN,
        var wasStacked: Boolean = false,
        var restingSceneTop: Float = Float.NaN,
        var savedIcon: SavedIconState? = null,
        var cachedIconViewRef: WeakReference<View>? = null,
        var cachedSceneViewRef: WeakReference<View>? = null,
        var cachedDarkImageViewRef: WeakReference<ImageView>? = null,
        var lastCheckedRawDrawableRef: WeakReference<Drawable>? = null,
        var cachedLabel: String? = null,
        var labelSourceDesc: CharSequence? = null,
        var labelSourceIconDrawableRef: WeakReference<Drawable>? = null,
        var labelSourcePkg: String? = null,
        var labelRetryAtMs: Long = 0L,
        var lastLabelDescTried: CharSequence? = null,
        var cachedEllipsizedLabel: String? = null,
        var cachedEllipsizedSource: String? = null,
        var cachedEllipsizedWidth: Float = -1f,
        var cachedEllipsizedTextSize: Float = -1f,
        var lastHeaderSceneLeft: Float = Float.NaN,
        var lastHeaderSceneTop: Float = Float.NaN,
        var lastHeaderSceneRight: Float = Float.NaN,
        var lastHeaderSceneW: Float = Float.NaN,
        var lastHeaderIconW: Int = -1,
        var lastHeaderIconH: Int = -1,
        var lastRawSceneLeft: Int = Int.MIN_VALUE,
        var lastRawSceneTop: Int = Int.MIN_VALUE,
        var lastRawSceneRight: Int = Int.MIN_VALUE,
        var lastRawSceneBottom: Int = Int.MIN_VALUE,
        var lastRawSceneTransX: Float = Float.NaN,
        var lastRawSceneTransY: Float = Float.NaN,
        var labelResolveInFlight: Boolean = false,
        var targetIconScale: Float = 1f,
        var targetIconPivotX: Float = 0f,
        var targetIconPivotY: Float = 0f,
        var targetIconTransX: Float = 0f,
        var targetIconTransY: Float = 0f,
        var headerLabelX: Float = 0f,
        var headerTargetCenterY: Float = 0f,
        var headerLabelBaselineY: Float = 0f,
        var headerMaxLabelWidth: Float = 0f,
        var headerLabelAlpha: Float = 0f,
        var hasHeaderLabel: Boolean = false,
        var lockedVisualCenterX: Float = Float.NaN,
        var lockedBackScale: Float = Float.NaN,
        var lockedBackAlpha: Float = Float.NaN,
        var lockedBackZ: Float = Float.NaN,
        var lockedLabelAlpha: Float = Float.NaN,
        var lastAppliedViewportCenterX: Float = Float.NaN,
        var lastAppliedLabelAlpha: Float = Float.NaN,
        var animFromCenterX: Float = Float.NaN,
        var animFromScale: Float = Float.NaN,
        var animFromAlpha: Float = Float.NaN,
        var animFromZ: Float = Float.NaN,
        var animFromLabelAlpha: Float = Float.NaN,
        var animDelayFraction: Float = 0f,
        var lastDrawnLabelAlpha: Float = Float.NaN,
        var lastDrawnLabelText: String? = null,
        var lastDrawnLabelX: Float = Float.NaN,
        var lastDrawnLabelBaselineY: Float = Float.NaN,
        var cachedIsLocked: Boolean = false,
        var lockCheckAtMs: Long = 0L,
        var lastSeenListRef: WeakReference<ViewGroup>? = null,
        var lastSeenFrameSeq: Long = -1L,
        var lastRawCardLeft: Int = Int.MIN_VALUE,
    )

    private data class BackCardPose(
        val centerX: Float,
        val scale: Float,
        val alpha: Float,
        val z: Float,
        val labelAlpha: Float,
    )

    fun setTargetClasses(
        taskListContainerClass: Class<*>?,
        taskSceneViewClass: Class<*>?,
        taskIconViewClass: Class<*>?,
    ) {
        taskListContainerClassRef = taskListContainerClass
        taskSceneViewClassRef = taskSceneViewClass
        taskIconViewClassRef = taskIconViewClass
    }

    fun updateSettings(stackEnabled: Boolean) {
        val changed = this.stackEnabled != stackEnabled
        this.stackEnabled = stackEnabled
        invalidateFrameCache()
        if (changed && !stackEnabled) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                restoreAllModifiedCards()
            } else {
                mainHandler.post { restoreAllModifiedCards() }
            }
        }
    }

    private fun invalidateFrameCache() {
        lastFrameDrawingTime = -1L
        lastFrameTaskListRef = null
        lastFrameContainerRef = null
    }

    fun onDarkIconsChanged() {
        val darkEnabled = darkIconController.isEnabled
        if (Looper.myLooper() == Looper.getMainLooper()) {
            invalidateFrameCache()
            modifiedCards.values.forEach { it.lastCheckedRawDrawableRef = null }
        } else {
            mainHandler.post {
                invalidateFrameCache()
                modifiedCards.values.forEach { it.lastCheckedRawDrawableRef = null }
            }
        }
        val snapshot = synchronized(mapLock) { rawTaskIcons.entries.toList() }
        snapshot.forEach { (imageView, raw) ->
            imageView.post {
                if (!darkEnabled) {
                    if (imageView.drawable !== raw) {
                        imageView.setImageDrawable(raw)
                    }
                } else {
                    val replaced = darkIconController.transformDrawable(imageView, raw)
                    if (replaced != null && imageView.drawable !== replaced) {
                        imageView.setImageDrawable(replaced)
                    }
                }
            }
        }
    }

    fun recordRawTaskIcon(imageView: ImageView, incoming: Drawable?) {
        if (incoming == null || darkIconController.isDarkIconDrawable(incoming)) return
        synchronized(mapLock) {
            rawTaskIcons[imageView] = incoming
        }
    }

    fun onTaskIconSetDrawable(imageView: ImageView, incoming: Drawable?): Drawable? {
        if (incoming == null) return null
        if (darkIconController.isDarkIconDrawable(incoming)) return incoming
        synchronized(mapLock) {
            rawTaskIcons[imageView] = incoming
        }
        lastFrameDrawingTime = -1L
        if (!darkIconController.isEnabled) return incoming
        return darkIconController.transformDrawable(imageView, incoming)
    }

    fun onTaskIconSetBitmap(view: View, incoming: android.graphics.Bitmap?): android.graphics.Bitmap? {
        if (incoming == null || !darkIconController.isEnabled) return incoming
        return darkIconController.transformBitmapForView(view, incoming)
    }

    fun isTaskListContainer(viewGroup: ViewGroup): Boolean {
        val cls = taskListContainerClassRef ?: return false
        return cls.isInstance(viewGroup)
    }

    /**
     * Handles `ViewGroup.dispatchDraw` `beforeHookedMethod` for both `TaskListContainerView`
     * and its inner scrolling task list `ViewGroup` (e.g. `ie.j0`), returning `true` if matched.
     */
    fun onDispatchDraw(viewGroup: ViewGroup): Boolean {
        if (!stackEnabled && !darkIconController.isEnabled && modifiedCards.isEmpty()) {
            return false
        }
        val activeList = lastFrameTaskListRef?.get()
        if (activeList === viewGroup) {
            val activeContainer = lastFrameContainerRef?.get()
            if (activeContainer != null && activeContainer.isAttachedToWindow) {
                applyStack(container = activeContainer, taskListGroup = viewGroup)
                return true
            }
        }
        val containerCls = taskListContainerClassRef ?: return false
        if (containerCls.isInstance(viewGroup)) {
            val taskListGroup = cachedContainerToList[viewGroup]?.get()
                ?.takeIf { it.isAttachedToWindow && it.childCount >= 0 }
                ?: findTaskListGroup(viewGroup)?.also {
                    cachedContainerToList[viewGroup] = WeakReference(it)
                    cachedListToContainer[it] = WeakReference(viewGroup)
                }
                ?: return true
            applyStack(container = viewGroup, taskListGroup = taskListGroup)
            return true
        }

        val cachedContainer = cachedListToContainer[viewGroup]?.get()
        if (cachedContainer != null && cachedContainer.isAttachedToWindow) {
            applyStack(container = cachedContainer, taskListGroup = viewGroup)
            return true
        }

        val parent = viewGroup.parent as? ViewGroup ?: return false
        if (containerCls.isInstance(parent)) {
            val sceneCls = taskSceneViewClassRef ?: return false
            if (hasTaskCardChild(viewGroup, sceneCls)) {
                cachedListToContainer[viewGroup] = WeakReference(parent)
                cachedContainerToList[parent] = WeakReference(viewGroup)
                applyStack(container = parent, taskListGroup = viewGroup)
                return true
            }
        }
        return false
    }

    private fun isKnownTaskListGroup(viewGroup: ViewGroup): Boolean {
        return lastFrameTaskListRef?.get() === viewGroup || cachedListToContainer.containsKey(viewGroup)
    }

    private fun resolveTaskListGroup(view: ViewGroup): ViewGroup? {
        if (isTaskListContainer(view)) {
            return cachedContainerToList[view]?.get()
                ?.takeIf { it.isAttachedToWindow }
                ?: lastFrameTaskListRef?.get()?.takeIf { it.isAttachedToWindow }
                ?: findTaskListGroup(view)
        }
        if (isKnownTaskListGroup(view)) return view
        return null
    }

    private fun resetSessionAnimationState(taskListGroup: ViewGroup?) {
        if (taskListGroup != null) {
            openAnimDoneLists.remove(taskListGroup)
            if (prevActiveListRef?.get() === taskListGroup) {
                prevActiveChildCount = -1
                prevVisibleCards.clear()
            }
            if (activeDismissListRef?.get() === taskListGroup) {
                activeDismissCardRef = null
                activeDismissListRef = null
                activeDismissPrevChildCount = -1
                activeDismissFadedAtMs = 0L
                activeDismissCardRawLeft = Int.MIN_VALUE
            }
            clearCardAnimSnapshots(taskListGroup)
            clearLockedSnapshots(taskListGroup)
        } else {
            openAnimDoneLists.clear()
            prevActiveChildCount = -1
            prevVisibleCards.clear()
            activeDismissCardRef = null
            activeDismissListRef = null
            activeDismissPrevChildCount = -1
            activeDismissFadedAtMs = 0L
            activeDismissCardRawLeft = Int.MIN_VALUE
        }
        openAnimActive = false
        compactAnimActive = false
        clearAllDismissActive = false
        clearAllPeakShiftY = 0f
        clearAllMinFade = 1f
        clearAllDrivenCards.clear()
    }

    private fun buildTabHitRegions(taskListGroup: ViewGroup): List<TabHitRegion> {
        val drawingTime = taskListGroup.drawingTime
        if (cachedRegionsListRef?.get() === taskListGroup &&
            cachedRegionsDrawingTime == drawingTime &&
            tabHitRegions.isNotEmpty()
        ) {
            return tabHitRegions
        }
        val density = taskListGroup.resources.displayMetrics.density
        val headerSlopPx = HEADER_HIT_SLOP_DP * density
        val sceneCls = taskSceneViewClassRef

        tabHitRegions.clear()
        var poolIndex = 0
        for (i in 0 until taskListGroup.childCount) {
            val card = taskListGroup.getChildAt(i) ?: continue
            if (card.visibility != View.VISIBLE || card.alpha <= 0.05f || card.width <= 0 || card.height <= 0) {
                continue
            }
            val scene = if (sceneCls != null && card is ViewGroup) {
                modifiedCards[card]?.cachedSceneViewRef?.get()
                    ?.takeIf { it.isAttachedToWindow && it.width > 0 && it.height > 0 }
                    ?: findFirstDescendantOfClass(card, sceneCls, maxDepth = 4)
            } else {
                null
            }
            val mappedOk = if (scene != null && BackdropGeometry.mapDescendantBounds(taskListGroup, scene, hitTestRect)) {
                hitTestRect.top -= headerSlopPx
                true
            } else {
                BackdropGeometry.mapDescendantBounds(taskListGroup, card, hitTestRect)
            }
            if (!mappedOk || hitTestRect.isEmpty) continue

            val region = if (poolIndex < tabHitRegionPool.size) {
                tabHitRegionPool[poolIndex].also {
                    it.card = card
                    it.bounds.set(hitTestRect)
                    it.z = modifiedCards[card]?.appliedZ ?: card.z
                }
            } else {
                TabHitRegion(card = card, z = modifiedCards[card]?.appliedZ ?: card.z).also {
                    it.bounds.set(hitTestRect)
                    tabHitRegionPool.add(it)
                }
            }
            poolIndex += 1
            tabHitRegions.add(region)
        }
        if (tabHitRegions.size > 1) {
            tabHitRegions.sortWith { a, b -> b.z.compareTo(a.z) }
        }
        cachedRegionsListRef = WeakReference(taskListGroup)
        cachedRegionsDrawingTime = drawingTime
        return tabHitRegions
    }

    private fun resolveTopTabAt(taskListGroup: ViewGroup, xInList: Float, yInList: Float): View? {
        val regions = buildTabHitRegions(taskListGroup)
        for (i in 0 until regions.size) {
            val region = regions[i]
            if (region.bounds.contains(xInList, yInList)) {
                return region.card
            }
        }
        return null
    }

    /**
     * Pins per-tab hit regions on `ACTION_DOWN` across `TaskListContainerView` / `taskListGroup`
     * so stacked back tabs cannot steal touches during taps, scrolls, or swipe-up dismissals.
     */
    fun trackContainerTouchEvent(view: ViewGroup, event: MotionEvent) {
        if (!stackEnabled) return

        val isContainer = isTaskListContainer(view)
        val isList = !isContainer && isKnownTaskListGroup(view)
        if (!isContainer && !isList) return

        val action = event.actionMasked
        val eventTime = event.eventTime
        if (isList &&
            lastHandledContainerEventRef?.get() === event &&
            lastHandledEventAction == action &&
            lastHandledEventTime == eventTime
        ) {
            return
        }
        if (isContainer) {
            lastHandledContainerEventRef = WeakReference(event)
            lastHandledEventAction = action
            lastHandledEventTime = eventTime
        }

        val taskListGroup = resolveTaskListGroup(view) ?: return

        val upSlopPx = 6f * view.resources.displayMetrics.density
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                activeGestureCardRef = null
                gestureContainerRef = null
                isCardGestureActive = true
                gestureDownY = event.y
                gestureMovedUp = false

                val hitCard = if (isContainer) {
                    if (!BackdropGeometry.mapDescendantBounds(view, taskListGroup, hitListBoundsRect) ||
                        !hitListBoundsRect.contains(event.x, event.y)
                    ) {
                        return
                    }
                    val sx = if (taskListGroup.width > 0) hitListBoundsRect.width() / taskListGroup.width else 1f
                    val sy = if (taskListGroup.height > 0) hitListBoundsRect.height() / taskListGroup.height else 1f
                    if (sx <= 0.01f || sy <= 0.01f) return
                    val xInList = (event.x - hitListBoundsRect.left) / sx + taskListGroup.scrollX
                    val yInList = (event.y - hitListBoundsRect.top) / sy + taskListGroup.scrollY
                    resolveTopTabAt(taskListGroup, xInList, yInList)
                } else {
                    resolveTopTabAt(taskListGroup, event.x + taskListGroup.scrollX, event.y + taskListGroup.scrollY)
                } ?: return

                activeGestureCardRef = WeakReference(hitCard)
                gestureContainerRef = WeakReference(view)
            }

            MotionEvent.ACTION_MOVE -> {
                if (gestureDownY - event.y > upSlopPx) {
                    gestureMovedUp = true
                    lastUpwardGestureTimeMs = SystemClock.uptimeMillis()
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (gestureMovedUp || gestureDownY - event.y > upSlopPx || activeDismissCardRef?.get() != null) {
                    lastUpwardGestureTimeMs = SystemClock.uptimeMillis()
                }
                gestureMovedUp = false
                isCardGestureActive = false
                if (gestureContainerRef?.get() === view) {
                    activeGestureCardRef = null
                    gestureContainerRef = null
                }
            }
        }
    }

    /**
     * Enforces per-tab visual Z-order inside `ViewGroup.isTransformedTouchPointInView` so that
     * overlapping back cards never match points covered by a front card, and transparent card
     * margins on a front card never shadow an exposed peek strip on a back card.
     */
    fun shouldAllowTransformedChildTouch(
        viewGroup: ViewGroup,
        x: Float,
        y: Float,
        child: View,
    ): Boolean {
        if (!stackEnabled) return true
        if (!isKnownTaskListGroup(viewGroup)) return true
        if (!modifiedCards.containsKey(child)) return true

        val pinned = activeGestureCardRef?.get()?.takeIf {
            it.parent === viewGroup && it.visibility == View.VISIBLE && it.alpha > 0.05f
        }
        if (pinned != null) {
            return child === pinned
        }
        val topCard = resolveTopTabAt(viewGroup, x + viewGroup.scrollX, y + viewGroup.scrollY)
        return topCard == null || topCard === child
    }

    /**
     * Blocks touch events on occluded back cards when a higher-Z front card visually covers the
     * touched coordinate, preventing swipes/taps from falling through to cards underneath.
     */
    fun shouldBlockCardTouchEvent(view: ViewGroup, event: MotionEvent): Boolean {
        if (!stackEnabled) return false
        val parentList = view.parent as? ViewGroup ?: return false
        if (!isKnownTaskListGroup(parentList)) return false

        val pinned = activeGestureCardRef?.get()?.takeIf {
            it.parent === parentList && it.visibility == View.VISIBLE && it.alpha > 0.05f
        }
        if (event.actionMasked != MotionEvent.ACTION_DOWN) {
            if (event.actionMasked != MotionEvent.ACTION_CANCEL && pinned != null && pinned !== view) {
                return true
            }
            return false
        }
        if (pinned != null) {
            return pinned !== view
        }

        hitTestPoint[0] = event.x
        hitTestPoint[1] = event.y
        val viewMatrix = view.matrix
        if (!viewMatrix.isIdentity) {
            viewMatrix.mapPoints(hitTestPoint)
        }
        val px = hitTestPoint[0] + view.left
        val py = hitTestPoint[1] + view.top

        val topCard = resolveTopTabAt(parentList, px, py)
        return topCard != null && topCard !== view
    }

    /**
     * Handles `ViewGroup.dispatchDraw` `afterHookedMethod` inside each stacked card (`TaskView`)
     * so its `[Icon] App Name` title lives inside the card's own `RenderNode` and moves/scales/fades
     * in lockstep with the card and icon during swipe-up dismissals and horizontal stack scrolling.
     */
    fun onDispatchDrawAfter(viewGroup: ViewGroup, canvas: Canvas) {
        if (!stackEnabled) return
        val saved = modifiedCards[viewGroup] ?: return
        if (viewGroup.visibility != View.VISIBLE || viewGroup.alpha <= 0.02f) return
        if (!saved.hasHeaderLabel) return
        val label = saved.cachedLabel ?: return
        val labelAlpha = saved.headerLabelAlpha.coerceIn(0f, 1f)
        if (labelAlpha <= 0.02f) return
        val maxLabelWidth = saved.headerMaxLabelWidth
        if (maxLabelWidth <= 12f) return

        val dm = viewGroup.resources.displayMetrics
        val density = dm.density
        val baseTextSizePx = HEADER_TEXT_SP * dm.scaledDensity
        if (abs(baseTextSizePx - cachedMetricsTextSize) > 0.25f) {
            labelPaint.textSize = baseTextSizePx
            shadowPaint.textSize = baseTextSizePx
            val fm = labelPaint.fontMetrics
            cachedBaselineOffset = -(fm.ascent + fm.descent) * 0.5f
            cachedMetricsTextSize = baseTextSizePx
            cachedShadowOffsetY = density
        }
        if (abs(labelPaint.textSize - baseTextSizePx) > 0.25f) {
            labelPaint.textSize = baseTextSizePx
            shadowPaint.textSize = baseTextSizePx
        }

        val displayText = if (
            saved.cachedEllipsizedLabel != null &&
            saved.cachedEllipsizedSource == label &&
            abs(saved.cachedEllipsizedWidth - maxLabelWidth) <= 1f &&
            abs(saved.cachedEllipsizedTextSize - baseTextSizePx) <= 0.25f
        ) {
            saved.cachedEllipsizedLabel!!
        } else {
            TextUtils.ellipsize(
                label,
                labelPaint,
                maxLabelWidth,
                TextUtils.TruncateAt.END,
            ).toString().also {
                saved.cachedEllipsizedLabel = it
                saved.cachedEllipsizedSource = label
                saved.cachedEllipsizedWidth = maxLabelWidth
                saved.cachedEllipsizedTextSize = baseTextSizePx
            }
        }
        if (displayText.isEmpty()) return

        val labelX = saved.headerLabelX
        val labelBaselineY = saved.headerLabelBaselineY
        labelPaint.alpha = (labelAlpha * 255f).roundToInt().coerceIn(0, 255)
        if (labelAlpha >= 0.35f) {
            shadowPaint.alpha = ((HEADER_SHADOW_ALPHA_F * labelAlpha) * 255f).roundToInt().coerceIn(0, 255)
            canvas.drawText(
                displayText,
                labelX,
                labelBaselineY + cachedShadowOffsetY,
                shadowPaint,
            )
        }
        canvas.drawText(displayText, labelX, labelBaselineY, labelPaint)
        labelPaint.alpha = 255
        shadowPaint.alpha = (HEADER_SHADOW_ALPHA_F * 255f).roundToInt()
    }

    private fun ensurePreDrawAttached(container: ViewGroup, taskListGroup: ViewGroup) {
        if (activePreDrawListeners.containsKey(taskListGroup)) return
        val vto = taskListGroup.viewTreeObserver
        if (!vto.isAlive) return
        val containerRef = WeakReference(container)
        val listRef = WeakReference(taskListGroup)
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val liveList = listRef.get()
                val liveContainer = containerRef.get()
                if (liveList == null || !liveList.isAttachedToWindow) {
                    val liveVto = liveList?.viewTreeObserver ?: vto
                    if (liveVto.isAlive) {
                        liveVto.removeOnPreDrawListener(this)
                    }
                    if (liveList != null) activePreDrawListeners.remove(liveList)
                    return true
                }
                if (liveContainer != null && liveContainer.isAttachedToWindow) {
                    if (stackEnabled || darkIconController.isEnabled || modifiedCards.isNotEmpty()) {
                        applyStack(liveContainer, liveList, fromPreDraw = true)
                    }
                }
                return true
            }
        }
        vto.addOnPreDrawListener(listener)
        activePreDrawListeners[taskListGroup] = listener
    }

    private fun ensureSessionListeners(container: ViewGroup, taskListGroup: ViewGroup) {
        if (!attachedSessionListeners.containsKey(taskListGroup)) {
            val containerRef = WeakReference(container)
            val listRef = WeakReference(taskListGroup)
            val listener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    val liveList = listRef.get() ?: return
                    openAnimDoneLists.remove(liveList)
                    if (prevActiveListRef?.get() === liveList) {
                        prevActiveChildCount = -1
                    }
                    if (activeDismissListRef?.get() === liveList) {
                        activeDismissCardRef = null
                        activeDismissListRef = null
                        activeDismissPrevChildCount = -1
                    }
                    val liveContainer = containerRef.get()
                    focusListeners.remove(liveContainer)?.let { fl ->
                        val cVto = liveContainer?.viewTreeObserver
                        if (cVto != null && cVto.isAlive) {
                            cVto.removeOnWindowFocusChangeListener(fl)
                        }
                    }
                    attachedSessionListeners.remove(liveList)
                }
            }
            taskListGroup.addOnAttachStateChangeListener(listener)
            attachedSessionListeners[taskListGroup] = listener
        }
        if (!focusListeners.containsKey(container)) {
            val containerRef = WeakReference(container)
            val listRef = WeakReference(taskListGroup)
            val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
                if (!hasFocus) {
                    mainHandler.postDelayed({
                        val liveContainer = containerRef.get() ?: return@postDelayed
                        val liveList = listRef.get() ?: return@postDelayed
                        if (liveContainer.windowVisibility != View.VISIBLE || !liveContainer.isShown || liveContainer.alpha <= 0.05f) {
                            resetSessionAnimationState(liveList)
                        }
                    }, OPEN_RESET_FOCUS_DELAY_MS)
                }
            }
            val vto = container.viewTreeObserver
            if (vto.isAlive) {
                vto.addOnWindowFocusChangeListener(focusListener)
                focusListeners[container] = focusListener
            }
        }
    }

    private fun computeBackPose(
        depth: Float,
        cardW: Float,
        viewportCenterX: Float,
        density: Float,
    ): BackCardPose {
        val clamped = depth.coerceIn(0f, MAX_BACK_DEPTH)
        val scale = (1f - BACK_SCALE_STEP * clamped).coerceAtLeast(MIN_BACK_SCALE)
        val frontLeft = viewportCenterX - cardW * 0.5f
        val maxSafePeekPx = (frontLeft - SAFE_LEFT_MARGIN_DP * density)
            .coerceIn(0f, MAX_LEFT_PEEK_DP * density)
        val leftEdgePeekPx = maxSafePeekPx * (clamped / (clamped + LEFT_PEEK_CURVE_K))
        val desiredLeft = frontLeft - leftEdgePeekPx
        val desiredCenterX = desiredLeft + cardW * scale * 0.5f
        val alpha = computeBackAlpha(clamped)
        val z = (BACK_MAX_Z_PX - clamped * BACK_Z_SLOPE_PX).coerceIn(0.5f, BACK_MAX_Z_PX)
        val labelAlpha = (1f - (clamped - LABEL_FADE_START_NORM) / LABEL_FADE_SPAN_NORM).coerceIn(0f, 1f)
        return BackCardPose(
            centerX = desiredCenterX,
            scale = scale,
            alpha = alpha,
            z = z,
            labelAlpha = labelAlpha,
        )
    }

    private fun clearCardAnimSnapshots(taskListGroup: ViewGroup) {
        for (i in 0 until taskListGroup.childCount) {
            val c = taskListGroup.getChildAt(i) ?: continue
            modifiedCards[c]?.let { st ->
                st.animFromCenterX = Float.NaN
                st.animFromScale = Float.NaN
                st.animFromAlpha = Float.NaN
                st.animFromZ = Float.NaN
                st.animFromLabelAlpha = Float.NaN
                st.animDelayFraction = 0f
            }
        }
    }

    private fun clearLockedSnapshots(taskListGroup: ViewGroup) {
        for (i in 0 until taskListGroup.childCount) {
            val c = taskListGroup.getChildAt(i) ?: continue
            modifiedCards[c]?.let { st ->
                st.lockedVisualCenterX = Float.NaN
                st.lockedBackScale = Float.NaN
                st.lockedBackAlpha = Float.NaN
                st.lockedBackZ = Float.NaN
                st.lockedLabelAlpha = Float.NaN
            }
        }
    }

    private fun resetRecycledCardState(saved: SavedCardState) {
        saved.appliedTranslationX = Float.NaN
        saved.appliedTranslationY = Float.NaN
        saved.appliedScale = Float.NaN
        saved.appliedAlpha = Float.NaN
        saved.appliedZ = Float.NaN
        saved.wasStacked = false
        saved.restingSceneTop = Float.NaN
        saved.lastHeaderSceneTop = Float.NaN
        saved.lastRawCardLeft = Int.MIN_VALUE
        saved.lastAppliedViewportCenterX = Float.NaN
        saved.lastAppliedLabelAlpha = Float.NaN
        saved.lockedVisualCenterX = Float.NaN
        saved.lockedBackScale = Float.NaN
        saved.lockedBackAlpha = Float.NaN
        saved.lockedBackZ = Float.NaN
        saved.lockedLabelAlpha = Float.NaN
        saved.animFromCenterX = Float.NaN
        saved.animFromScale = Float.NaN
        saved.animFromAlpha = Float.NaN
        saved.animFromZ = Float.NaN
        saved.animFromLabelAlpha = Float.NaN
        saved.animDelayFraction = 0f
    }

    private fun hasAnyCandidateShiftedFromLocked(
        taskListGroup: ViewGroup,
        viewportCenterX: Float,
        listLeftOffset: Float,
        density: Float,
    ): Boolean {
        val centerThresholdPx = 1.2f * density
        val childCount = taskListGroup.childCount
        for (i in 0 until childCount) {
            val c = taskListGroup.getChildAt(i) ?: continue
            if (c.visibility != View.VISIBLE || c.width <= 0 || c.height <= 0) continue
            val st = modifiedCards[c] ?: continue
            val lockedCenterX = st.lockedVisualCenterX
            if (lockedCenterX.isNaN()) continue
            val cardCenterX = listLeftOffset + c.left.toFloat() + c.width * 0.5f
            val norm = (cardCenterX - viewportCenterX) / c.width.toFloat()
            if (norm > 0.35f) continue
            val targetPose = if (norm < 0f) {
                computeBackPose(-norm, c.width.toFloat(), viewportCenterX, density)
            } else {
                BackCardPose(viewportCenterX, 1f, 1f, BASE_Z_PX, 1f)
            }
            val lockedScale = st.lockedBackScale.takeIf { !it.isNaN() } ?: c.scaleX
            val lockedAlpha = st.lockedBackAlpha.takeIf { !it.isNaN() } ?: c.alpha
            if (abs(targetPose.centerX - lockedCenterX) > centerThresholdPx ||
                abs(targetPose.scale - lockedScale) > 0.008f ||
                abs(targetPose.alpha - lockedAlpha) > 0.05f
            ) {
                return true
            }
        }
        return false
    }

    private fun startCompactAnimationFromSnapshots(
        taskListGroup: ViewGroup,
        viewportCenterX: Float,
        listLeftOffset: Float,
        density: Float,
        nowMs: Long,
        useLocked: Boolean,
        allowSyntheticEntry: Boolean = false,
    ): Boolean {
        var anyAnimated = false
        val childCount = taskListGroup.childCount
        val centerThresholdPx = 1.2f * density
        // Sort surviving candidates front-to-back for subtle cascading stagger.
        val ranks = ArrayList<Pair<View, Float>>(childCount)
        for (i in 0 until childCount) {
            val c = taskListGroup.getChildAt(i) ?: continue
            if (c.visibility != View.VISIBLE || c.width <= 0 || c.height <= 0) continue
            val cardW = c.width.toFloat()
            val cardCenterX = listLeftOffset + c.left.toFloat() + cardW * 0.5f
            val norm = (cardCenterX - viewportCenterX) / cardW
            if (norm > 0.35f) continue

            val existing = modifiedCards[c]
            val lockedCenter = if (useLocked) existing?.lockedVisualCenterX ?: Float.NaN else Float.NaN
            val appliedCenter = existing?.lastAppliedViewportCenterX ?: Float.NaN
            val baseFromCenter = if (!lockedCenter.isNaN()) lockedCenter else appliedCenter

            val targetPose = if (norm < 0f) {
                computeBackPose(-norm, cardW, viewportCenterX, density)
            } else {
                BackCardPose(viewportCenterX, 1f, 1f, BASE_Z_PX, 1f)
            }

            if (!baseFromCenter.isNaN()) {
                val st = existing ?: continue
                val fromScale = (if (!lockedCenter.isNaN()) st.lockedBackScale else st.appliedScale)
                    .takeIf { !it.isNaN() } ?: c.scaleX
                val fromAlpha = (if (!lockedCenter.isNaN()) st.lockedBackAlpha else st.appliedAlpha)
                    .takeIf { !it.isNaN() } ?: c.alpha
                val fromZ = (if (!lockedCenter.isNaN()) st.lockedBackZ else st.appliedZ)
                    .takeIf { !it.isNaN() } ?: c.translationZ
                val fromLabelAlpha = (if (!lockedCenter.isNaN()) st.lockedLabelAlpha else st.lastAppliedLabelAlpha)
                    .takeIf { !it.isNaN() } ?: st.headerLabelAlpha
                if (abs(targetPose.centerX - baseFromCenter) > centerThresholdPx ||
                    abs(targetPose.scale - fromScale) > 0.008f ||
                    abs(targetPose.alpha - fromAlpha) > 0.05f
                ) {
                    st.animFromCenterX = baseFromCenter
                    st.animFromScale = fromScale
                    st.animFromAlpha = fromAlpha
                    st.animFromZ = fromZ
                    st.animFromLabelAlpha = fromLabelAlpha
                    ranks.add(c to -norm)
                    anyAnimated = true
                }
            } else if (allowSyntheticEntry && norm < -0.1f) {
                // Card was newly attached/recycled into the back of the stack as the front tab closed.
                val st = existing ?: SavedCardState(
                    translationX = c.translationX,
                    translationY = c.translationY,
                    scaleX = c.scaleX,
                    scaleY = c.scaleY,
                    alpha = c.alpha,
                    elevation = c.elevation,
                    translationZ = c.translationZ,
                ).also { modifiedCards[c] = it }
                val fromDepth = (-norm + 1f)
                val fromPose = computeBackPose(
                    depth = fromDepth.coerceAtMost(MAX_BACK_DEPTH),
                    cardW = cardW,
                    viewportCenterX = viewportCenterX,
                    density = density,
                )
                val fromAlpha = computeBackAlpha(fromDepth)
                if (abs(targetPose.centerX - fromPose.centerX) > centerThresholdPx ||
                    abs(targetPose.scale - fromPose.scale) > 0.008f ||
                    abs(targetPose.alpha - fromAlpha) > 0.05f
                ) {
                    st.animFromCenterX = fromPose.centerX
                    st.animFromScale = fromPose.scale
                    st.animFromAlpha = fromAlpha
                    st.animFromZ = fromPose.z
                    st.animFromLabelAlpha = fromPose.labelAlpha
                    ranks.add(c to -norm)
                    anyAnimated = true
                }
            }
        }
        if (anyAnimated) {
            ranks.sortBy { it.second }
            for (idx in ranks.indices) {
                val st = modifiedCards[ranks[idx].first] ?: continue
                st.animDelayFraction = (idx * ANIM_STAGGER_STEP).coerceAtMost(ANIM_MAX_STAGGER)
            }
            openAnimActive = false
            compactAnimActive = true
            stackAnimStartMs = nowMs
            animScrollAnchorX = taskListGroup.scrollX
        }
        return anyAnimated
    }

    private fun startOpenFanOutAnimation(
        taskListGroup: ViewGroup,
        viewportCenterX: Float,
        listLeftOffset: Float,
        density: Float,
        nowMs: Long,
    ): Boolean {
        var anyAnimated = false
        val childCount = taskListGroup.childCount
        val ranks = ArrayList<Pair<View, Float>>(childCount)
        for (i in 0 until childCount) {
            val c = taskListGroup.getChildAt(i) ?: continue
            if (c.visibility != View.VISIBLE || c.width <= 0 || c.height <= 0) continue
            val cardW = c.width.toFloat()
            val cardCenterX = listLeftOffset + c.left.toFloat() + cardW * 0.5f
            val norm = (cardCenterX - viewportCenterX) / cardW
            if (norm >= -0.1f) continue

            val depth = (-norm).coerceIn(0f, MAX_BACK_DEPTH)
            // Exact reverse of closing-app compacting (d + 1 -> d): start tucked forward at (d - 1) and fan out to d.
            val fromDepth = (depth - 1f).coerceAtLeast(0f)
            val fromPose = computeBackPose(fromDepth, cardW, viewportCenterX, density)
            val toPose = computeBackPose(depth, cardW, viewportCenterX, density)

            val st = modifiedCards[c] ?: SavedCardState(
                translationX = c.translationX,
                translationY = c.translationY,
                scaleX = c.scaleX,
                scaleY = c.scaleY,
                alpha = c.alpha,
                elevation = c.elevation,
                translationZ = c.translationZ,
            ).also { modifiedCards[c] = it }

            st.animFromCenterX = fromPose.centerX
            st.animFromScale = fromPose.scale
            st.animFromAlpha = fromPose.alpha
            st.animFromZ = toPose.z
            st.animFromLabelAlpha = if (fromDepth <= 0.05f) 0f else fromPose.labelAlpha
            ranks.add(c to depth)
            anyAnimated = true
        }
        if (anyAnimated) {
            ranks.sortBy { it.second }
            for (idx in ranks.indices) {
                val st = modifiedCards[ranks[idx].first] ?: continue
                st.animDelayFraction = (idx * ANIM_STAGGER_STEP).coerceAtMost(ANIM_MAX_STAGGER)
            }
            compactAnimActive = false
            openAnimActive = true
            stackAnimStartMs = nowMs
            animScrollAnchorX = taskListGroup.scrollX
        }
        return anyAnimated
    }

    private fun ensureListTouchHooks(taskListGroup: ViewGroup) {
        var cls: Class<*>? = taskListGroup.javaClass
        while (cls != null && cls !== ViewGroup::class.java && cls !== Any::class.java) {
            if (hookedFinderClasses.contains(cls)) return
            val method = runCatching {
                cls.getDeclaredMethod(
                    "findChildViewUnder",
                    Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                )
            }.getOrNull()
            hookedFinderClasses.add(cls)
            if (method != null) {
                runCatching {
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                if (!stackEnabled) return
                                val list = param.thisObject as? ViewGroup ?: return
                                if (!isKnownTaskListGroup(list)) return
                                val x = param.args[0] as? Float ?: return
                                val y = param.args[1] as? Float ?: return
                                val pinned = activeGestureCardRef?.get()?.takeIf {
                                    it.parent === list && it.visibility == View.VISIBLE && it.alpha > 0.05f
                                }
                                if (pinned != null) {
                                    param.result = pinned
                                    return
                                }
                                param.result = resolveTopTabAt(list, x + list.scrollX, y + list.scrollY)
                            }
                        },
                    )
                }
                return
            }
            cls = cls.superclass
        }
    }

    private fun hasAnyVisualDrift(taskListGroup: ViewGroup): Boolean {
        if (activeDismissCardRef?.get() != null ||
            compactAnimActive ||
            openAnimActive ||
            clearAllDismissActive
        ) {
            return true
        }
        val childCount = taskListGroup.childCount
        for (i in 0 until childCount) {
            val card = taskListGroup.getChildAt(i) ?: continue
            if (card.visibility != View.VISIBLE || card.width <= 0 || card.height <= 0) continue
            val saved = modifiedCards[card] ?: return true
            if (!saved.wasStacked) return true
            if (saved.lastSeenListRef?.get() !== taskListGroup || saved.lastSeenFrameSeq != prevFrameSequence) {
                return true
            }
            if (saved.lastRawCardLeft != Int.MIN_VALUE && card.left != saved.lastRawCardLeft) {
                return true
            }
            val iconView = saved.cachedIconViewRef?.get()
            if (iconView != null && iconView.isAttachedToWindow) {
                if (abs(iconView.scaleX - saved.targetIconScale) > UNIT_EPSILON ||
                    abs(iconView.scaleY - saved.targetIconScale) > UNIT_EPSILON ||
                    abs(iconView.translationX - saved.targetIconTransX) > PX_EPSILON ||
                    abs(iconView.translationY - saved.targetIconTransY) > PX_EPSILON
                ) {
                    return true
                }
                val liveToken = resolveRawIconToken(iconView, saved)
                if (liveToken != null && liveToken !== saved.labelSourceIconDrawableRef?.get()) {
                    return true
                }
            }
            if (!saved.labelResolveInFlight && card.contentDescription != saved.labelSourceDesc) {
                return true
            }
            val sceneView = saved.cachedSceneViewRef?.get()
            if (sceneView != null && sceneView.isAttachedToWindow && saved.lastRawSceneTop != Int.MIN_VALUE) {
                if (sceneView.top != saved.lastRawSceneTop ||
                    abs(sceneView.translationY - saved.lastRawSceneTransY) >= 0.5f ||
                    sceneView.left != saved.lastRawSceneLeft ||
                    abs(sceneView.translationX - saved.lastRawSceneTransX) >= 0.5f
                ) {
                    return true
                }
            }
            if (!saved.appliedTranslationX.isNaN() && abs(card.translationX - saved.appliedTranslationX) > PX_EPSILON) {
                return true
            }
            if (!saved.appliedTranslationY.isNaN() &&
                (card.translationY < -PX_EPSILON * 4f || abs(card.translationY - saved.appliedTranslationY) > PX_EPSILON)
            ) {
                if (card.translationY < -SWIPE_DISMISS_THRESHOLD_DP * taskListGroup.resources.displayMetrics.density ||
                    saved.appliedTranslationY != 0f
                ) {
                    return true
                }
            }
            if (!saved.appliedScale.isNaN() && abs(card.scaleX - saved.appliedScale) > UNIT_EPSILON) {
                return true
            }
            if (abs(card.elevation) > 0.25f) {
                return true
            }
            if (!saved.appliedZ.isNaN() && abs(card.translationZ - saved.appliedZ) > 0.25f) {
                return true
            }
        }
        return false
    }

    private fun applyStack(container: ViewGroup, taskListGroup: ViewGroup, fromPreDraw: Boolean = false) {
        val viewportW = container.width
        val viewportH = container.height
        if (viewportW <= 0 || viewportH <= 0) return

        ensurePreDrawAttached(container, taskListGroup)
        ensureSessionListeners(container, taskListGroup)
        ensureListTouchHooks(taskListGroup)

        val containerVisible = container.isShown && container.windowVisibility == View.VISIBLE && container.alpha > 0.05f
        if (!containerVisible) {
            resetSessionAnimationState(taskListGroup)
            if (stackEnabled) return
        }

        val scrollX = taskListGroup.scrollX
        val listTransX = taskListGroup.translationX
        val childCount = taskListGroup.childCount
        val drawingTime = taskListGroup.drawingTime
        val needsOpenAnimCheck = stackEnabled &&
            !openAnimDoneLists.containsKey(taskListGroup) &&
            containerVisible &&
            container.alpha > 0.25f &&
            childCount > 1
        if (
            stackEnabled &&
            !fromPreDraw &&
            !compactAnimActive &&
            !openAnimActive &&
            !clearAllDismissActive &&
            !needsOpenAnimCheck &&
            lastFrameTaskListRef?.get() === taskListGroup &&
            drawingTime == lastFrameDrawingTime &&
            scrollX == lastFrameScrollX &&
            abs(listTransX - lastFrameListTransX) < 0.25f &&
            childCount == lastFrameChildCount &&
            viewportW == lastFrameViewportW &&
            viewportH == lastFrameViewportH &&
            !hasAnyVisualDrift(taskListGroup)
        ) {
            return
        }
        if (fromPreDraw &&
            stackEnabled &&
            !compactAnimActive &&
            !openAnimActive &&
            !clearAllDismissActive &&
            !needsOpenAnimCheck &&
            lastFrameTaskListRef?.get() === taskListGroup &&
            scrollX == lastFrameScrollX &&
            abs(listTransX - lastFrameListTransX) < 0.25f &&
            childCount == lastFrameChildCount &&
            viewportW == lastFrameViewportW &&
            viewportH == lastFrameViewportH &&
            !hasAnyVisualDrift(taskListGroup)
        ) {
            return
        }
        if (lastFrameTaskListRef?.get() !== taskListGroup) {
            lastFrameTaskListRef = WeakReference(taskListGroup)
        }
        if (lastFrameContainerRef?.get() !== container) {
            lastFrameContainerRef = WeakReference(container)
        }
        lastFrameDrawingTime = drawingTime
        lastFrameScrollX = scrollX
        lastFrameListTransX = listTransX
        lastFrameChildCount = childCount
        lastFrameViewportW = viewportW
        lastFrameViewportH = viewportH

        val density = container.resources.displayMetrics.density
        val scaledDensity = container.resources.displayMetrics.scaledDensity
        val viewportCenterX = viewportW * 0.5f
        val listLeftOffset = taskListGroup.left.toFloat() + listTransX - scrollX
        val dismissThresholdPx = SWIPE_DISMISS_THRESHOLD_DP * density
        val slightMoveThresholdPx = 1.5f * density
        val nowMs = SystemClock.uptimeMillis()

        if (stackEnabled && loggedAttach.compareAndSet(false, true)) {
            XposedBridge.log(
                "$LOG_TAG: Recents stack active on ${taskListGroup.javaClass.name} " +
                    "(viewport=${viewportW}x${viewportH}, listLeft=${taskListGroup.left}, " +
                    "listW=${taskListGroup.width}, scrollX=$scrollX, children=$childCount)",
            )
        }

        // Scan ALL visible cards so multi-card "Clear All" (Đóng tất cả) is detected cleanly
        // alongside single-card swipe-up dismissals, while ignoring locked cards for Clear All.
        var dismissingCard: View? = null
        var dismissingCount = 0
        var movingUpCount = 0
        var unlockedVisibleCount = 0
        var nativeClearLeadShiftY = 0f
        var nativeClearLeadFade = 1f
        val sceneCls = taskSceneViewClassRef
        for (i in 0 until childCount) {
            val card = taskListGroup.getChildAt(i) ?: continue
            if (card.visibility != View.VISIBLE || card.width <= 0 || card.height <= 0) {
                continue
            }
            val existing = modifiedCards[card]
            val cardLocked = isCardLockedCached(card, existing, nowMs)
            if (!cardLocked) {
                unlockedVisibleCount += 1
            }
            val drivenByClearAll = clearAllDrivenCards.containsKey(card)
            val upShiftY = if (drivenByClearAll) 0f else readCardUpwardShiftY(card, existing, sceneCls)
            val baseAlpha = existing?.appliedAlpha?.takeIf { !it.isNaN() } ?: 1f
            val alphaFading = !drivenByClearAll && card.alpha < (baseAlpha - 0.08f).coerceAtLeast(0.05f)
            val isDismissing = !drivenByClearAll &&
                card.alpha > 0.05f &&
                isCardDismissingUpward(card, existing, sceneCls, dismissThresholdPx)

            if (isDismissing) {
                dismissingCount += 1
                if (dismissingCard == null) {
                    dismissingCard = card
                }
            }
            if (!cardLocked && (isDismissing || (!drivenByClearAll && (upShiftY < -slightMoveThresholdPx || alphaFading)))) {
                movingUpCount += 1
                if (upShiftY < nativeClearLeadShiftY) {
                    nativeClearLeadShiftY = upShiftY
                }
                if (baseAlpha > 0.05f) {
                    val normFade = (card.alpha / baseAlpha).coerceIn(0f, 1f)
                    if (normFade < nativeClearLeadFade) {
                        nativeClearLeadFade = normFade
                    }
                }
            }
        }

        if (childCount == 0 || !stackEnabled) {
            clearAllDismissActive = false
            clearAllPeakShiftY = 0f
            clearAllMinFade = 1f
            clearAllDrivenCards.clear()
        } else {
            val recentSingleGesture = isCardGestureActive ||
                (nowMs - lastUpwardGestureTimeMs) <= CLEAR_ALL_TOUCH_GRACE_MS
            val externalClearAllTrigger = !clearAllDismissActive &&
                movingUpCount >= 1 &&
                dismissingCount >= 1 &&
                !recentSingleGesture &&
                activeDismissCardRef?.get() == null
            val multiCardClearAllTrigger = !clearAllDismissActive &&
                !recentSingleGesture &&
                activeDismissCardRef?.get() == null &&
                movingUpCount >= 2
            if (externalClearAllTrigger || multiCardClearAllTrigger) {
                // Re-evaluate lock state fresh at Clear All start so recently toggled locks are respected.
                for (i in 0 until childCount) {
                    val c = taskListGroup.getChildAt(i) ?: continue
                    modifiedCards[c]?.lockCheckAtMs = 0L
                }
                clearAllDismissActive = true
                clearAllStartMs = nowMs
                clearAllPeakShiftY = nativeClearLeadShiftY
                clearAllMinFade = nativeClearLeadFade
                clearAllDrivenCards.clear()
                compactAnimActive = false
                openAnimActive = false
                activeDismissCardRef = null
                activeDismissListRef = null
                activeDismissPrevChildCount = -1
                activeDismissFadedAtMs = 0L
                activeDismissCardRawLeft = Int.MIN_VALUE
                clearCardAnimSnapshots(taskListGroup)
                clearLockedSnapshots(taskListGroup)
            } else if (clearAllDismissActive) {
                if (isCardGestureActive ||
                    unlockedVisibleCount == 0 ||
                    (nowMs - clearAllStartMs) > CLEAR_ALL_MAX_DURATION_MS
                ) {
                    clearAllDismissActive = false
                    clearAllPeakShiftY = 0f
                    clearAllMinFade = 1f
                    clearAllDrivenCards.clear()
                } else {
                    if (nativeClearLeadShiftY < clearAllPeakShiftY) {
                        clearAllPeakShiftY = nativeClearLeadShiftY
                    } else if (movingUpCount == 0 && clearAllPeakShiftY < -4f * density) {
                        // Lead card already detached/finished: continue smooth exit glide for remaining unlocked cards.
                        clearAllPeakShiftY -= 12f * density
                        clearAllMinFade = (clearAllMinFade - 0.12f).coerceIn(0f, 1f)
                    }
                    if (nativeClearLeadFade < clearAllMinFade) {
                        clearAllMinFade = nativeClearLeadFade
                    }
                }
            }
        }

        val sameListAsPrev = prevActiveListRef?.get() === taskListGroup
        val childRemoved = sameListAsPrev && prevActiveChildCount > 0 && childCount < prevActiveChildCount
        var anyPrevCardVanished = false
        if (sameListAsPrev && prevVisibleCards.isNotEmpty()) {
            for (k in 0 until prevVisibleCards.size) {
                val prevCard = prevVisibleCards[k].get() ?: continue
                if (prevCard.parent !== taskListGroup ||
                    prevCard.visibility != View.VISIBLE ||
                    prevCard.width <= 0 ||
                    prevCard.height <= 0
                ) {
                    anyPrevCardVanished = true
                    break
                }
            }
        }
        val activePrevDismissCard = activeDismissCardRef?.get()
        val activeDismissRecycled = activePrevDismissCard != null &&
            activePrevDismissCard.parent === taskListGroup &&
            activeDismissCardRawLeft != Int.MIN_VALUE &&
            abs(activePrevDismissCard.left - activeDismissCardRawLeft) > max(1, activePrevDismissCard.width) * 0.5f
        val cardRemoved = childRemoved || anyPrevCardVanished || activeDismissRecycled

        // Clear stale state from cards recycled or newly attached to this task list before compact checks.
        for (i in 0 until childCount) {
            val c = taskListGroup.getChildAt(i) ?: continue
            if (c.visibility != View.VISIBLE || c.width <= 0 || c.height <= 0) continue
            val st = modifiedCards[c] ?: continue
            if (!sameListAsPrev ||
                st.lastSeenListRef?.get() !== taskListGroup ||
                st.lastSeenFrameSeq != prevFrameSequence ||
                (c === activePrevDismissCard && activeDismissRecycled)
            ) {
                resetRecycledCardState(st)
            }
        }

        var awaitingDismissRemovalCard: View? = null
        if (clearAllDismissActive) {
            dismissingCard = null
            activeDismissCardRef = null
            activeDismissListRef = null
            activeDismissPrevChildCount = -1
            activeDismissFadedAtMs = 0L
            activeDismissCardRawLeft = Int.MIN_VALUE
        } else if (dismissingCard != null) {
            if (compactAnimActive || openAnimActive) {
                compactAnimActive = false
                openAnimActive = false
                clearCardAnimSnapshots(taskListGroup)
            }
            activeDismissFadedAtMs = 0L
            if (activeDismissCardRef?.get() !== dismissingCard) {
                activeDismissCardRef = WeakReference(dismissingCard)
                activeDismissListRef = WeakReference(taskListGroup)
                activeDismissPrevChildCount = childCount
                activeDismissCardRawLeft = dismissingCard.left
                // Snapshot current neighbor viewport centers so they stay frozen even if scrollX/layout drifts.
                for (i in 0 until childCount) {
                    val c = taskListGroup.getChildAt(i) ?: continue
                    val st = modifiedCards[c] ?: continue
                    if (c !== dismissingCard && (!st.lastAppliedViewportCenterX.isNaN() || !st.appliedTranslationX.isNaN())) {
                        val visualCenterX = st.lastAppliedViewportCenterX.takeIf { !it.isNaN() }
                            ?: (listLeftOffset + c.left.toFloat() + c.width * 0.5f + st.appliedTranslationX)
                        st.lockedVisualCenterX = visualCenterX
                        st.lockedBackScale = st.appliedScale
                        st.lockedBackAlpha = st.appliedAlpha
                        st.lockedBackZ = st.appliedZ
                        st.lockedLabelAlpha = st.headerLabelAlpha
                    }
                }
            }
        } else {
            if (activeDismissCardRef != null) {
                val prevCard = activeDismissCardRef?.get()
                val prevCardDetachedOrHidden = prevCard == null ||
                    prevCard.parent !== taskListGroup ||
                    prevCard.visibility != View.VISIBLE
                val prevCardFadedOut = prevCard != null &&
                    !prevCardDetachedOrHidden &&
                    !activeDismissRecycled &&
                    prevCard.alpha <= 0.05f
                val countDropped = activeDismissListRef?.get() === taskListGroup &&
                    activeDismissPrevChildCount > 0 &&
                    childCount < activeDismissPrevChildCount
                val shiftedFromLocked = hasAnyCandidateShiftedFromLocked(
                    taskListGroup = taskListGroup,
                    viewportCenterX = viewportCenterX,
                    listLeftOffset = listLeftOffset,
                    density = density,
                )
                val stillAwaitingRemoval = if (prevCardFadedOut && !cardRemoved && !countDropped && !shiftedFromLocked) {
                    if (activeDismissFadedAtMs == 0L) {
                        activeDismissFadedAtMs = nowMs
                    }
                    (nowMs - activeDismissFadedAtMs) < DISMISS_AWAIT_REMOVAL_TIMEOUT_MS
                } else {
                    false
                }
                if (stillAwaitingRemoval) {
                    awaitingDismissRemovalCard = prevCard
                } else {
                    if (stackEnabled &&
                        (prevCardDetachedOrHidden || activeDismissRecycled || countDropped || cardRemoved || shiftedFromLocked || prevCardFadedOut)
                    ) {
                        startCompactAnimationFromSnapshots(
                            taskListGroup = taskListGroup,
                            viewportCenterX = viewportCenterX,
                            listLeftOffset = listLeftOffset,
                            density = density,
                            nowMs = nowMs,
                            useLocked = true,
                            allowSyntheticEntry = cardRemoved || prevCardDetachedOrHidden || activeDismissRecycled || countDropped,
                        )
                    }
                    activeDismissCardRef = null
                    activeDismissListRef = null
                    activeDismissPrevChildCount = -1
                    activeDismissFadedAtMs = 0L
                    activeDismissCardRawLeft = Int.MIN_VALUE
                    clearLockedSnapshots(taskListGroup)
                }
            } else if (stackEnabled && cardRemoved) {
                // Also handle quick-fling / button / recycled dismissals (including mid-animation).
                startCompactAnimationFromSnapshots(
                    taskListGroup = taskListGroup,
                    viewportCenterX = viewportCenterX,
                    listLeftOffset = listLeftOffset,
                    density = density,
                    nowMs = nowMs,
                    useLocked = false,
                    allowSyntheticEntry = true,
                )
            }
        }

        // Trigger the exact reverse fan-out animation once per fresh visible Recents open.
        if (needsOpenAnimCheck &&
            !clearAllDismissActive &&
            dismissingCard == null &&
            !compactAnimActive
        ) {
            if (startOpenFanOutAnimation(taskListGroup, viewportCenterX, listLeftOffset, density, nowMs)) {
                openAnimDoneLists[taskListGroup] = true
            }
        }

        // Cancel in-flight deck animation if user begins manually scrolling horizontally.
        if ((compactAnimActive || openAnimActive) &&
            activeGestureCardRef?.get() != null &&
            abs(scrollX - animScrollAnchorX) > CANCEL_ANIM_SCROLL_DP * density
        ) {
            compactAnimActive = false
            openAnimActive = false
            clearCardAnimSnapshots(taskListGroup)
        }

        val isAnimatingNow = compactAnimActive || openAnimActive
        val animRawT = if (isAnimatingNow) {
            ((nowMs - stackAnimStartMs).toFloat() / STACK_ANIM_DURATION_MS).coerceIn(0f, 1f)
        } else {
            1f
        }
        if (isAnimatingNow && animRawT >= 1f) {
            compactAnimActive = false
            openAnimActive = false
        }

        prevFrameSequence += 1L
        val currentFrameSeq = prevFrameSequence
        prevVisibleCards.clear()
        prevActiveListRef = WeakReference(taskListGroup)
        prevActiveChildCount = childCount

        val effectiveClearLeadShiftY = min(nativeClearLeadShiftY, clearAllPeakShiftY)
        val effectiveClearLeadFade = min(nativeClearLeadFade, clearAllMinFade)

        var anyHeaderMoved = false
        for (i in 0 until childCount) {
            val card = taskListGroup.getChildAt(i) ?: continue
            if (card.visibility != View.VISIBLE || card.width <= 0 || card.height <= 0) continue
            prevVisibleCards.add(WeakReference(card))

            val existing = modifiedCards[card]

            if (darkIconController.isEnabled) {
                scheduleDarkIconFallback(card, existing)
            }

            if (!stackEnabled) {
                restoreCardIfModified(card)
                continue
            }

            val saved = existing ?: SavedCardState(
                translationX = card.translationX,
                translationY = card.translationY,
                scaleX = card.scaleX,
                scaleY = card.scaleY,
                alpha = card.alpha,
                elevation = card.elevation,
                translationZ = card.translationZ,
            ).also {
                modifiedCards[card] = it
            }

            val cardW = card.width.toFloat()
            val cardH = card.height.toFloat()
            val cardCenterX = listLeftOffset + card.left.toFloat() + cardW * 0.5f
            val norm = (cardCenterX - viewportCenterX) / cardW

            // Keep cards centered vertically on their pivot so headers align cleanly.
            val targetPivotX = cardW * 0.5f
            val targetPivotY = cardH * 0.5f
            if (abs(card.pivotX - targetPivotX) > PX_EPSILON) card.pivotX = targetPivotX
            if (abs(card.pivotY - targetPivotY) > PX_EPSILON) card.pivotY = targetPivotY

            if (card.elevation != 0f) card.elevation = 0f

            if (clearAllDismissActive) {
                // During "Clear All" (Đóng tất cả), animate unlocked tabs upward & fade cleanly,
                // while excluding locked app tabs so they remain steady in the stack.
                val pose = if (norm < 0f) {
                    computeBackPose(-norm, cardW, viewportCenterX, density)
                } else {
                    val depthRight = norm.coerceIn(0f, MAX_RIGHT_DEPTH)
                    val rightAlpha = if (depthRight <= RIGHT_FADE_START_DEPTH) {
                        1f
                    } else {
                        (1f - (depthRight - RIGHT_FADE_START_DEPTH) / (MAX_RIGHT_DEPTH - RIGHT_FADE_START_DEPTH))
                            .coerceIn(0f, 1f)
                    }
                    val rightZ = (BASE_Z_PX + depthRight * RIGHT_Z_SLOPE_PX).coerceAtMost(MAX_Z_PX)
                    BackCardPose(cardCenterX, 1f, rightAlpha, rightZ, 1f)
                }
                val targetTx = pose.centerX - cardCenterX
                if (abs(card.translationX - targetTx) > PX_EPSILON) card.translationX = targetTx
                if (abs(card.scaleX - pose.scale) > UNIT_EPSILON) card.scaleX = pose.scale
                if (abs(card.scaleY - pose.scale) > UNIT_EPSILON) card.scaleY = pose.scale
                if (abs(card.translationZ - pose.z) > 0.1f) card.translationZ = pose.z

                val isLocked = isCardLockedCached(card, saved, nowMs)
                if (isLocked) {
                    clearAllDrivenCards.remove(card)
                    if (abs(card.translationY) > PX_EPSILON) card.translationY = 0f
                    if (abs(card.alpha - pose.alpha) > UNIT_EPSILON) card.alpha = pose.alpha
                    saved.appliedTranslationY = 0f
                    saved.appliedAlpha = pose.alpha
                } else {
                    val alreadyDriven = clearAllDrivenCards.containsKey(card)
                    val upShiftY = if (alreadyDriven) 0f else readCardUpwardShiftY(card, saved, sceneCls)
                    val nativelyAnimating = !alreadyDriven &&
                        (upShiftY < -slightMoveThresholdPx || card.alpha < (pose.alpha - 0.08f).coerceAtLeast(0.05f))

                    if (nativelyAnimating) {
                        val cappedAlpha = min(card.alpha, pose.alpha)
                        if (abs(card.alpha - cappedAlpha) > UNIT_EPSILON) card.alpha = cappedAlpha
                        saved.appliedAlpha = cappedAlpha
                        saved.appliedTranslationY = card.translationY
                    } else {
                        val depth = if (norm < 0f) (-norm).coerceIn(0f, MAX_BACK_DEPTH) else 0f
                        val staggerPx = depth * CLEAR_ALL_STAGGER_DP * density
                        val followShiftY = (effectiveClearLeadShiftY + staggerPx).coerceAtMost(0f)
                        val fadeDist = max(cardH * 0.42f, 120f * density)
                        val transFade = (1f - abs(followShiftY) / fadeDist).coerceIn(0f, 1f)
                        val leadFade = (effectiveClearLeadFade + depth * 0.14f).coerceIn(0f, 1f)
                        val followAlpha = (pose.alpha * min(transFade, leadFade)).coerceIn(0f, 1f)
                        if (abs(card.translationY - followShiftY) > PX_EPSILON) card.translationY = followShiftY
                        if (abs(card.alpha - followAlpha) > UNIT_EPSILON) card.alpha = followAlpha
                        saved.appliedTranslationY = followShiftY
                        saved.appliedAlpha = followAlpha
                        clearAllDrivenCards[card] = Unit
                    }
                }
                saved.appliedTranslationX = targetTx
                saved.appliedScale = pose.scale
                saved.appliedZ = pose.z
                saved.lastAppliedViewportCenterX = pose.centerX
                saved.wasStacked = true
                if (applyCardHeaderLayout(card, saved, norm, density, scaledDensity, nowMs, isDismissing = !isLocked)) {
                    anyHeaderMoved = true
                }
                saved.lastAppliedLabelAlpha = saved.headerLabelAlpha
                continue
            }

            saved.lastSeenListRef = WeakReference(taskListGroup)
            saved.lastSeenFrameSeq = currentFrameSeq
            saved.lastRawCardLeft = card.left

            if (card === dismissingCard || card === awaitingDismissRemovalCard) {
                // Let One UI move card/scene vertically & fade during dismiss, while keeping
                // horizontal alignment & topmost Z above back cards, and keep header tracking live.
                val dismissZ = BASE_Z_PX + 2f
                if (abs(card.translationZ - dismissZ) > 0.25f) card.translationZ = dismissZ
                saved.appliedZ = dismissZ
                saved.appliedTranslationX = card.translationX
                saved.appliedTranslationY = card.translationY
                saved.appliedScale = card.scaleX
                saved.appliedAlpha = card.alpha
                saved.lastAppliedViewportCenterX = cardCenterX + card.translationX
                saved.wasStacked = true
                if (applyCardHeaderLayout(card, saved, norm = 0f, density, scaledDensity, nowMs, isDismissing = true)) {
                    anyHeaderMoved = true
                }
                saved.lastAppliedLabelAlpha = saved.headerLabelAlpha
                continue
            }

            if ((dismissingCard != null || awaitingDismissRemovalCard != null) && !saved.lockedVisualCenterX.isNaN()) {
                // Freeze back cards strictly at their viewport coordinates until the closing app finishes dismissing.
                val tx = saved.lockedVisualCenterX - cardCenterX
                val sc = saved.lockedBackScale.takeIf { !it.isNaN() } ?: card.scaleX
                val al = saved.lockedBackAlpha.takeIf { !it.isNaN() } ?: card.alpha
                val tz = saved.lockedBackZ.takeIf { !it.isNaN() } ?: card.translationZ
                if (abs(card.translationX - tx) > PX_EPSILON) card.translationX = tx
                if (card.translationY > PX_EPSILON) card.translationY = 0f
                if (abs(card.scaleX - sc) > UNIT_EPSILON) card.scaleX = sc
                if (abs(card.scaleY - sc) > UNIT_EPSILON) card.scaleY = sc
                if (abs(card.alpha - al) > UNIT_EPSILON) card.alpha = al
                if (abs(card.translationZ - tz) > 0.25f) card.translationZ = tz
                saved.appliedTranslationX = tx
                saved.appliedTranslationY = if (card.translationY < -PX_EPSILON) card.translationY else 0f
                saved.appliedScale = sc
                saved.appliedAlpha = al
                saved.appliedZ = tz
                saved.lastAppliedViewportCenterX = saved.lockedVisualCenterX
                saved.wasStacked = true
                if (applyCardHeaderLayout(card, saved, norm, density, scaledDensity, nowMs, isDismissing = false)) {
                    anyHeaderMoved = true
                }
                if (!saved.lockedLabelAlpha.isNaN()) {
                    saved.headerLabelAlpha = saved.lockedLabelAlpha
                    saved.lastAppliedLabelAlpha = saved.lockedLabelAlpha
                }
                continue
            }

            val hasCardAnim = isAnimatingNow && animRawT < 1f && !saved.animFromCenterX.isNaN()
            val easedT = if (hasCardAnim) {
                val delay = saved.animDelayFraction.coerceIn(0f, ANIM_MAX_STAGGER)
                val localT = ((animRawT - delay) / (1f - delay)).coerceIn(0f, 1f)
                stackEaseInterpolator.getInterpolation(localT)
            } else {
                1f
            }
            var overrideLabelAlpha = Float.NaN

            if (norm < 0f) {
                // Older tasks fan horizontally to the left in an iOS-style overlapping deck.
                val depth = (-norm).coerceIn(0f, MAX_BACK_DEPTH)
                val pose = computeBackPose(depth, cardW, viewportCenterX, density)
                val finalCenterX = if (hasCardAnim) lerpF(saved.animFromCenterX, pose.centerX, easedT) else pose.centerX
                val scale = if (hasCardAnim) lerpF(saved.animFromScale, pose.scale, easedT) else pose.scale
                val targetAlpha = if (hasCardAnim) lerpF(saved.animFromAlpha, pose.alpha, easedT) else pose.alpha
                // Keep Z strictly at target Z during open fan-out so back cards never pop over the front card.
                val targetZ = if (hasCardAnim && compactAnimActive) {
                    lerpF(saved.animFromZ, pose.z, easedT)
                } else {
                    pose.z
                }
                if (hasCardAnim && !saved.animFromLabelAlpha.isNaN()) {
                    overrideLabelAlpha = lerpF(saved.animFromLabelAlpha, pose.labelAlpha, easedT)
                }
                val targetTranslationX = finalCenterX - cardCenterX
                val targetTranslationY = 0f

                if (abs(card.translationX - targetTranslationX) > PX_EPSILON) card.translationX = targetTranslationX
                if (card.translationY > PX_EPSILON || (card.translationY < -PX_EPSILON && hasCardAnim)) {
                    card.translationY = targetTranslationY
                }
                if (abs(card.scaleX - scale) > UNIT_EPSILON) card.scaleX = scale
                if (abs(card.scaleY - scale) > UNIT_EPSILON) card.scaleY = scale
                if (abs(card.alpha - targetAlpha) > UNIT_EPSILON) card.alpha = targetAlpha
                if (abs(card.translationZ - targetZ) > 0.1f) card.translationZ = targetZ
                saved.appliedTranslationX = targetTranslationX
                saved.appliedTranslationY = if (card.translationY < -PX_EPSILON) card.translationY else targetTranslationY
                saved.appliedScale = scale
                saved.appliedAlpha = targetAlpha
                saved.appliedZ = targetZ
                saved.lastAppliedViewportCenterX = finalCenterX
                saved.wasStacked = true
            } else {
                // Focused card sits crisp in front; right-side outgoing card slides naturally off the deck.
                val depth = norm.coerceIn(0f, MAX_RIGHT_DEPTH)
                val targetTranslationY = 0f
                val baseAlpha = if (depth <= RIGHT_FADE_START_DEPTH) {
                    1f
                } else {
                    (1f - (depth - RIGHT_FADE_START_DEPTH) / (MAX_RIGHT_DEPTH - RIGHT_FADE_START_DEPTH))
                        .coerceIn(0f, 1f)
                }
                val baseZ = (BASE_Z_PX + depth * RIGHT_Z_SLOPE_PX).coerceAtMost(MAX_Z_PX)
                val useCompactHeroAnim = hasCardAnim && compactAnimActive && norm <= 0.35f
                val finalCenterX = if (useCompactHeroAnim) {
                    lerpF(saved.animFromCenterX, cardCenterX, easedT)
                } else {
                    cardCenterX
                }
                val targetTx = finalCenterX - cardCenterX
                val scale = if (useCompactHeroAnim) lerpF(saved.animFromScale, 1f, easedT) else 1f
                val targetAlpha = if (useCompactHeroAnim) lerpF(saved.animFromAlpha, baseAlpha, easedT) else baseAlpha
                val targetZ = if (useCompactHeroAnim) lerpF(saved.animFromZ, baseZ, easedT) else baseZ
                if (useCompactHeroAnim && !saved.animFromLabelAlpha.isNaN()) {
                    overrideLabelAlpha = lerpF(saved.animFromLabelAlpha, 1f, easedT)
                }

                if (abs(card.translationX - targetTx) > PX_EPSILON) card.translationX = targetTx
                if (card.translationY > PX_EPSILON) card.translationY = targetTranslationY
                if (abs(card.scaleX - scale) > UNIT_EPSILON) card.scaleX = scale
                if (abs(card.scaleY - scale) > UNIT_EPSILON) card.scaleY = scale
                if (abs(card.alpha - targetAlpha) > UNIT_EPSILON) card.alpha = targetAlpha
                if (abs(card.translationZ - targetZ) > 0.1f) card.translationZ = targetZ
                saved.appliedTranslationX = targetTx
                saved.appliedTranslationY = if (card.translationY < -PX_EPSILON) card.translationY else targetTranslationY
                saved.appliedScale = scale
                saved.appliedAlpha = targetAlpha
                saved.appliedZ = targetZ
                saved.lastAppliedViewportCenterX = finalCenterX
                saved.wasStacked = true
            }

            if (applyCardHeaderLayout(card, saved, norm, density, scaledDensity, nowMs, isDismissing = false)) {
                anyHeaderMoved = true
            }
            if (!overrideLabelAlpha.isNaN()) {
                val finalLabelA = overrideLabelAlpha.coerceIn(0f, 1f)
                if (abs(saved.headerLabelAlpha - finalLabelA) > 0.01f) {
                    saved.headerLabelAlpha = finalLabelA
                    card.invalidate()
                }
            }
            saved.lastAppliedLabelAlpha = saved.headerLabelAlpha
        }
        if ((isAnimatingNow && animRawT < 1f) || clearAllDismissActive || awaitingDismissRemovalCard != null) {
            taskListGroup.postInvalidateOnAnimation()
            container.postInvalidateOnAnimation()
        } else if (isAnimatingNow) {
            clearCardAnimSnapshots(taskListGroup)
        }
        if (fromPreDraw && anyHeaderMoved) {
            taskListGroup.invalidate()
        }
    }

    private fun lerpF(start: Float, end: Float, t: Float): Float = start + (end - start) * t

    private fun readCardUpwardShiftY(
        card: View,
        existing: SavedCardState?,
        sceneCls: Class<*>?,
    ): Float {
        var minShift = min(0f, card.translationY)
        if (existing != null && !existing.restingSceneTop.isNaN() && card is ViewGroup && sceneCls != null) {
            val scene = existing.cachedSceneViewRef?.get()
                ?.takeIf { it.isAttachedToWindow && it.width > 0 && it.height > 0 }
                ?: findFirstDescendantOfClass(card, sceneCls, maxDepth = 4)
            if (scene != null && BackdropGeometry.mapDescendantBounds(card, scene, headerSceneRect)) {
                val sceneShift = headerSceneRect.top - existing.restingSceneTop
                if (sceneShift < minShift) {
                    minShift = sceneShift
                }
            }
        }
        return minShift
    }

    private fun isCardDismissingUpward(
        card: View,
        existing: SavedCardState?,
        sceneCls: Class<*>?,
        dismissThresholdPx: Float,
    ): Boolean {
        if (existing != null && !existing.appliedTranslationY.isNaN()) {
            if (card.translationY < existing.appliedTranslationY - dismissThresholdPx &&
                card.translationY < existing.translationY - dismissThresholdPx
            ) {
                return true
            }
        } else if (card.translationY < -dismissThresholdPx) {
            return true
        }
        if (existing != null && !existing.restingSceneTop.isNaN() && card is ViewGroup && sceneCls != null) {
            val scene = existing.cachedSceneViewRef?.get()
                ?.takeIf { it.isAttachedToWindow && it.width > 0 && it.height > 0 }
                ?: findFirstDescendantOfClass(card, sceneCls, maxDepth = 4)
            if (scene != null && BackdropGeometry.mapDescendantBounds(card, scene, headerSceneRect)) {
                if (headerSceneRect.top < existing.restingSceneTop - dismissThresholdPx) {
                    return true
                }
            }
        }
        return false
    }

    private fun applyCardHeaderLayout(
        card: View,
        saved: SavedCardState,
        norm: Float,
        density: Float,
        scaledDensity: Float,
        nowMs: Long,
        isDismissing: Boolean,
    ): Boolean {
        saved.hasHeaderLabel = false
        if (norm < -MAX_BACK_DEPTH - 0.25f || norm > MAX_RIGHT_DEPTH + 0.25f) {
            if (saved.lastDrawnLabelText != null) {
                saved.lastDrawnLabelText = null
                card.invalidate()
            }
            return false
        }
        val cardGroup = card as? ViewGroup ?: return false
        val iconCls = taskIconViewClassRef ?: return false
        val sceneCls = taskSceneViewClassRef ?: return false

        val iconView = saved.cachedIconViewRef?.get()?.takeIf { it.isAttachedToWindow && it.width > 0 && it.height > 0 }
            ?: findFirstDescendantOfClass(cardGroup, iconCls, maxDepth = 4)?.also {
                saved.cachedIconViewRef = WeakReference(it)
            }
            ?: return false
        val sceneView = saved.cachedSceneViewRef?.get()?.takeIf { it.isAttachedToWindow && it.width > 0 && it.height > 0 }
            ?: findFirstDescendantOfClass(cardGroup, sceneCls, maxDepth = 4)?.also {
                saved.cachedSceneViewRef = WeakReference(it)
            }
            ?: return false
        if (iconView.width <= 0 || iconView.height <= 0 || sceneView.width <= 0 || sceneView.height <= 0) {
            return false
        }

        if (saved.savedIcon?.viewRef?.get() !== iconView) {
            saved.savedIcon = SavedIconState(
                viewRef = WeakReference(iconView),
                translationX = iconView.translationX,
                translationY = iconView.translationY,
                scaleX = iconView.scaleX,
                scaleY = iconView.scaleY,
                pivotX = iconView.pivotX,
                pivotY = iconView.pivotY,
            )
            saved.lastHeaderSceneTop = Float.NaN
        }

        val iconW = iconView.width
        val iconH = iconView.height
        val rawSceneLeft = sceneView.left
        val rawSceneTop = sceneView.top
        val rawSceneRight = sceneView.right
        val rawSceneBottom = sceneView.bottom
        val rawSceneTransX = sceneView.translationX
        val rawSceneTransY = sceneView.translationY

        val mappedOk = BackdropGeometry.mapDescendantBounds(cardGroup, sceneView, headerSceneRect)
        if (!mappedOk) return false
        if (!isDismissing && saved.restingSceneTop.isNaN() && abs(card.translationY) < 4f * density) {
            saved.restingSceneTop = headerSceneRect.top
        }

        val sceneChanged = saved.lastHeaderSceneTop.isNaN() ||
            rawSceneLeft != saved.lastRawSceneLeft ||
            rawSceneTop != saved.lastRawSceneTop ||
            rawSceneRight != saved.lastRawSceneRight ||
            rawSceneBottom != saved.lastRawSceneBottom ||
            abs(rawSceneTransX - saved.lastRawSceneTransX) >= 0.5f ||
            abs(rawSceneTransY - saved.lastRawSceneTransY) >= 0.5f ||
            abs(headerSceneRect.left - saved.lastHeaderSceneLeft) >= 0.5f ||
            abs(headerSceneRect.top - saved.lastHeaderSceneTop) >= 0.5f ||
            abs(headerSceneRect.right - saved.lastHeaderSceneRight) >= 0.5f ||
            abs(headerSceneRect.width() - saved.lastHeaderSceneW) >= 0.5f ||
            iconW != saved.lastHeaderIconW ||
            iconH != saved.lastHeaderIconH

        saved.lastRawSceneLeft = rawSceneLeft
        saved.lastRawSceneTop = rawSceneTop
        saved.lastRawSceneRight = rawSceneRight
        saved.lastRawSceneBottom = rawSceneBottom
        saved.lastRawSceneTransX = rawSceneTransX
        saved.lastRawSceneTransY = rawSceneTransY

        if (sceneChanged) {
            val naturalW = iconW.toFloat()
            val naturalH = iconH.toFloat()
            val visualDim = resolveVisualIconDim(iconView, naturalW, naturalH)
            val desiredIconPx = HEADER_ICON_SIZE_DP * density
            val targetScale = (desiredIconPx / visualDim).coerceIn(MIN_HEADER_ICON_SCALE, 1.0f)
            val visSize = visualDim * targetScale

            val targetLeft = headerSceneRect.left + HEADER_LEFT_PAD_DP * density
            val targetBottom = headerSceneRect.top - HEADER_BOTTOM_GAP_DP * density
            val targetTop = targetBottom - visSize
            val targetCenterX = targetLeft + visSize * 0.5f
            val targetCenterY = targetTop + visSize * 0.5f

            if (targetTop < 0f) {
                if (cardGroup.clipChildren) cardGroup.clipChildren = false
                if (cardGroup.clipToPadding) cardGroup.clipToPadding = false
                (cardGroup.parent as? ViewGroup)?.let { parentGroup ->
                    if (parentGroup.clipChildren) parentGroup.clipChildren = false
                }
            }

            val targetPivotX = naturalW * 0.5f
            val targetPivotY = naturalH * 0.5f
            if (abs(iconView.pivotX - targetPivotX) > PX_EPSILON) iconView.pivotX = targetPivotX
            if (abs(iconView.pivotY - targetPivotY) > PX_EPSILON) iconView.pivotY = targetPivotY
            if (abs(iconView.scaleX - targetScale) > UNIT_EPSILON) iconView.scaleX = targetScale
            if (abs(iconView.scaleY - targetScale) > UNIT_EPSILON) iconView.scaleY = targetScale

            if (!BackdropGeometry.mapDescendantBounds(cardGroup, iconView, headerIconRect)) return false
            val deltaX = targetCenterX - headerIconRect.centerX()
            val deltaY = targetCenterY - headerIconRect.centerY()
            val newTransX = iconView.translationX + deltaX
            val newTransY = iconView.translationY + deltaY
            if (abs(iconView.translationX - newTransX) > PX_EPSILON) iconView.translationX = newTransX
            if (abs(iconView.translationY - newTransY) > PX_EPSILON) iconView.translationY = newTransY

            if (loggedHeaderProbe.compareAndSet(false, true)) {
                XposedBridge.log(
                    "$LOG_TAG: Recents header icon probe view=${iconView.javaClass.name} " +
                        "size=${iconW}x${iconH} visualDim=$visualDim targetScale=$targetScale " +
                        "visSize=$visSize density=$density scene=$headerSceneRect",
                )
            }

            saved.lastHeaderSceneLeft = headerSceneRect.left
            saved.lastHeaderSceneTop = headerSceneRect.top
            saved.lastHeaderSceneRight = headerSceneRect.right
            saved.lastHeaderSceneW = headerSceneRect.width()
            saved.lastHeaderIconW = iconW
            saved.lastHeaderIconH = iconH
            saved.targetIconScale = targetScale
            saved.targetIconPivotX = targetPivotX
            saved.targetIconPivotY = targetPivotY
            saved.targetIconTransX = newTransX
            saved.targetIconTransY = newTransY

            saved.headerLabelX = targetLeft + visSize + HEADER_ICON_TEXT_GAP_DP * density
            saved.headerTargetCenterY = targetCenterY
            saved.headerMaxLabelWidth = (headerSceneRect.right - saved.headerLabelX - HEADER_RIGHT_PAD_DP * density)
                .coerceAtLeast(0f)
        } else {
            // Re-enforce cached icon transform cheaply each frame in case One UI resets scale/translation.
            if (abs(iconView.pivotX - saved.targetIconPivotX) > PX_EPSILON) iconView.pivotX = saved.targetIconPivotX
            if (abs(iconView.pivotY - saved.targetIconPivotY) > PX_EPSILON) iconView.pivotY = saved.targetIconPivotY
            if (abs(iconView.scaleX - saved.targetIconScale) > UNIT_EPSILON) iconView.scaleX = saved.targetIconScale
            if (abs(iconView.scaleY - saved.targetIconScale) > UNIT_EPSILON) iconView.scaleY = saved.targetIconScale
            if (abs(iconView.translationX - saved.targetIconTransX) > PX_EPSILON) iconView.translationX = saved.targetIconTransX
            if (abs(iconView.translationY - saved.targetIconTransY) > PX_EPSILON) iconView.translationY = saved.targetIconTransY
        }

        val label = resolveAppLabelCachedOrSchedule(cardGroup, iconView, sceneCls, saved, nowMs) ?: return sceneChanged
        if (label.isEmpty()) return sceneChanged

        // Fade back-card titles smoothly so they never bleed awkwardly behind the front card.
        val baseLabelAlpha = if (norm < 0f) {
            (1f - (-norm - LABEL_FADE_START_NORM) / LABEL_FADE_SPAN_NORM).coerceIn(0f, 1f)
        } else {
            1f
        }
        val labelAlpha = (baseLabelAlpha * iconView.alpha).coerceIn(0f, 1f)

        val textSizePx = HEADER_TEXT_SP * scaledDensity
        if (abs(textSizePx - cachedMetricsTextSize) > 0.25f) {
            labelPaint.textSize = textSizePx
            shadowPaint.textSize = textSizePx
            val fm = labelPaint.fontMetrics
            cachedBaselineOffset = -(fm.ascent + fm.descent) * 0.5f
            cachedMetricsTextSize = textSizePx
            cachedShadowOffsetY = density
        }
        saved.headerLabelBaselineY = saved.headerTargetCenterY + cachedBaselineOffset
        saved.headerLabelAlpha = labelAlpha
        saved.hasHeaderLabel = true

        val labelVisualChanged = sceneChanged ||
            saved.lastDrawnLabelText != label ||
            saved.lastDrawnLabelAlpha.isNaN() ||
            abs(labelAlpha - saved.lastDrawnLabelAlpha) > 0.01f ||
            saved.lastDrawnLabelX.isNaN() ||
            abs(saved.headerLabelX - saved.lastDrawnLabelX) > 0.5f ||
            saved.lastDrawnLabelBaselineY.isNaN() ||
            abs(saved.headerLabelBaselineY - saved.lastDrawnLabelBaselineY) > 0.5f
        if (labelVisualChanged) {
            saved.lastDrawnLabelText = label
            saved.lastDrawnLabelAlpha = labelAlpha
            saved.lastDrawnLabelX = saved.headerLabelX
            saved.lastDrawnLabelBaselineY = saved.headerLabelBaselineY
            if (cardGroup.isAttachedToWindow) {
                cardGroup.invalidate()
            }
        }
        return sceneChanged
    }

    private fun resolveVisualIconDim(iconView: View, naturalW: Float, naturalH: Float): Float {
        var maxDim = max(naturalW, naturalH)
        if (iconView is ViewGroup) {
            for (i in 0 until iconView.childCount) {
                val child = iconView.getChildAt(i) ?: continue
                if (child.visibility != View.VISIBLE || child.width <= 0 || child.height <= 0) continue
                val childW = child.width.toFloat() * abs(child.scaleX)
                val childH = child.height.toFloat() * abs(child.scaleY)
                maxDim = max(maxDim, max(childW, childH))
            }
        }
        return maxDim.coerceAtLeast(1f)
    }

    private fun resolveTaskIconImageView(iconView: View, saved: SavedCardState?): ImageView? {
        saved?.cachedDarkImageViewRef?.get()?.takeIf { it.isAttachedToWindow }?.let { return it }
        val found = when (iconView) {
            is ImageView -> iconView
            is ViewGroup -> findFirstDescendantOfClass(iconView, ImageView::class.java, maxDepth = 2) as? ImageView
            else -> null
        } ?: return null
        saved?.cachedDarkImageViewRef = WeakReference(found)
        return found
    }

    private fun resolveRawIconToken(iconView: View, saved: SavedCardState): Drawable? {
        val iv = resolveTaskIconImageView(iconView, saved) ?: return null
        val live = iv.drawable
        val raw = synchronized(mapLock) { rawTaskIcons[iv] }
        return raw ?: live
    }

    /**
     * Returns any cached label immediately during `dispatchDraw` and offloads reflection +
     * `PackageManager` IPC lookups off the draw pass so scrolling stays stutter-free.
     *
     * Always resolves the authoritative application label from the task's package/component
     * before falling back to `contentDescription` (which on One UI often concatenates
     * `"<AppName> <ActivityName>"`, such as `"Cài đặt Thông tin ứng dụng"`).
     */
    private fun resolveAppLabelCachedOrSchedule(
        card: ViewGroup,
        iconView: View,
        sceneCls: Class<*>,
        saved: SavedCardState,
        nowMs: Long,
    ): String? {
        val cardDesc = card.contentDescription
        val rawIconToken = resolveRawIconToken(iconView, saved)
        val iconTokenMatches = rawIconToken == null || rawIconToken === saved.labelSourceIconDrawableRef?.get()
        if (!iconTokenMatches) {
            saved.cachedLabel = null
            saved.labelSourcePkg = null
            saved.labelSourceDesc = null
            saved.labelSourceIconDrawableRef = null
        }

        val cachedLabel = saved.cachedLabel
        if (!cachedLabel.isNullOrEmpty() && cardDesc == saved.labelSourceDesc && iconTokenMatches) {
            return cachedLabel
        }
        if (cachedLabel.isNullOrEmpty() &&
            cardDesc == saved.lastLabelDescTried &&
            iconTokenMatches &&
            nowMs < saved.labelRetryAtMs
        ) {
            return null
        }

        if (saved.labelResolveInFlight) {
            return cachedLabel?.takeUnless(::isIgnoredActionLabel)
        }
        saved.labelResolveInFlight = true
        val cardRef = WeakReference(card)
        val iconRef = WeakReference(iconView)
        val snapshotDesc = cardDesc
        val snapshotIconToken = rawIconToken
        card.post {
            val liveCard = cardRef.get() ?: run {
                saved.labelResolveInFlight = false
                return@post
            }
            val liveIcon = iconRef.get() ?: run {
                saved.labelResolveInFlight = false
                return@post
            }
            val pkg = extractPackageName(liveCard) ?: extractPackageName(liveIcon)
            if (!pkg.isNullOrEmpty()) {
                val memHit = pkgLabelCache.get(pkg)
                if (memHit != null) {
                    saved.labelSourcePkg = pkg
                    saved.labelSourceDesc = snapshotDesc
                    saved.labelSourceIconDrawableRef = snapshotIconToken?.let { WeakReference(it) }
                    saved.cachedLabel = memHit
                    saved.labelResolveInFlight = false
                    liveCard.invalidate()
                    (liveCard.parent as? View)?.invalidate()
                    return@post
                }
                val pm = liveCard.context.packageManager
                val fallbackRaw = findRawFallbackLabelText(liveCard, liveIcon, sceneCls)
                labelExecutor.execute {
                    val pmLabel = runCatching {
                        val appInfo = pm.getApplicationInfo(pkg, 0)
                        pm.getApplicationLabel(appInfo).toString().trim()
                    }.getOrNull()?.takeIf {
                        it.isNotEmpty() && !isIgnoredActionLabel(it) && !isValidPackageName(it)
                    }
                    val resolved = pmLabel ?: fallbackRaw?.let { raw ->
                        sanitizeFallbackLabel(raw, getOrBuildInstalledLabelIndex(pm))
                    }
                    mainHandler.post {
                        if (resolved != null) {
                            if (pmLabel != null) {
                                pkgLabelCache.put(pkg, resolved)
                                saved.labelSourcePkg = pkg
                            }
                            saved.labelSourceDesc = snapshotDesc
                            saved.labelSourceIconDrawableRef = snapshotIconToken?.let { WeakReference(it) }
                            saved.cachedLabel = resolved
                            saved.labelResolveInFlight = false
                            cardRef.get()?.let { c ->
                                c.invalidate()
                                (c.parent as? View)?.invalidate()
                            }
                        } else {
                            saved.lastLabelDescTried = snapshotDesc
                            saved.labelRetryAtMs = SystemClock.uptimeMillis() + LABEL_RETRY_BACKOFF_MS
                            saved.labelResolveInFlight = false
                        }
                    }
                }
                return@post
            }

            val fallbackRaw = findRawFallbackLabelText(liveCard, liveIcon, sceneCls)
            if (!fallbackRaw.isNullOrEmpty()) {
                val pm = liveCard.context.packageManager
                labelExecutor.execute {
                    val cleaned = sanitizeFallbackLabel(fallbackRaw, getOrBuildInstalledLabelIndex(pm))
                    mainHandler.post {
                        if (!cleaned.isNullOrEmpty()) {
                            saved.labelSourceDesc = snapshotDesc
                            saved.labelSourceIconDrawableRef = snapshotIconToken?.let { WeakReference(it) }
                            saved.cachedLabel = cleaned
                            saved.labelResolveInFlight = false
                            cardRef.get()?.let { c ->
                                c.invalidate()
                                (c.parent as? View)?.invalidate()
                            }
                        } else {
                            saved.lastLabelDescTried = snapshotDesc
                            saved.labelRetryAtMs = SystemClock.uptimeMillis() + LABEL_RETRY_BACKOFF_MS
                            saved.labelResolveInFlight = false
                        }
                    }
                }
                return@post
            }

            saved.lastLabelDescTried = snapshotDesc
            saved.labelRetryAtMs = SystemClock.uptimeMillis() + LABEL_RETRY_BACKOFF_MS
            saved.labelResolveInFlight = false
            if (loggedLabelMiss.compareAndSet(false, true)) {
                XposedBridge.log(
                    "$LOG_TAG: Recents label unresolved (card=${liveCard.javaClass.name}, " +
                        "cardDesc=${liveCard.contentDescription}, icon=${liveIcon.javaClass.name}, " +
                        "iconDesc=${liveIcon.contentDescription})",
                )
            }
        }
        return cachedLabel?.takeUnless(::isIgnoredActionLabel)
    }

    private fun findRawFallbackLabelText(
        card: ViewGroup,
        iconView: View,
        sceneCls: Class<*>,
    ): String? {
        return cleanContentDesc(card.contentDescription)
            ?: findHeaderLabelTextView(card, sceneCls)
            ?: cleanContentDesc(iconView.contentDescription)
    }

    private fun cleanContentDesc(desc: CharSequence?): String? {
        val raw = desc?.toString()?.trim() ?: return null
        if (raw.isEmpty() || raw.equals("null", ignoreCase = true)) return null
        for (line in raw.lineSequence()) {
            val trimmedLine = line.trim()
            if (trimmedLine.isEmpty() || trimmedLine.equals("null", ignoreCase = true)) continue
            if (!trimmedLine.contains(',')) {
                if (!isIgnoredActionLabel(trimmedLine)) return trimmedLine
            } else {
                for (segment in trimmedLine.split(',')) {
                    val trimmed = segment.trim()
                    if (trimmed.isNotEmpty() && !trimmed.equals("null", ignoreCase = true) && !isIgnoredActionLabel(trimmed)) {
                        return trimmed
                    }
                }
            }
        }
        return null
    }

    private fun getOrBuildInstalledLabelIndex(pm: PackageManager): InstalledLabelIndex? {
        val now = SystemClock.uptimeMillis()
        val cached = installedAppLabels
        if (cached != null && now - installedAppLabelsBuiltAtMs < INSTALLED_LABELS_TTL_MS) {
            return cached
        }
        val apps = runCatching { pm.getInstalledApplications(0) }.getOrNull() ?: return cached
        val labels = HashSet<String>(apps.size)
        for (appInfo in apps) {
            val label = runCatching { pm.getApplicationLabel(appInfo).toString().trim() }.getOrNull()
                ?: continue
            if (label.length >= 2 && !isIgnoredActionLabel(label) && !isValidPackageName(label)) {
                labels.add(label)
            }
        }
        if (labels.isEmpty()) return cached
        val exactLower = HashSet<String>(labels.size)
        for (l in labels) {
            exactLower.add(l.lowercase(Locale.ROOT))
        }
        val prefixes = labels.sortedByDescending { it.length }
        return InstalledLabelIndex(exactLower, prefixes).also {
            installedAppLabels = it
            installedAppLabelsBuiltAtMs = now
        }
    }

    private fun sanitizeFallbackLabel(rawText: String, index: InstalledLabelIndex?): String? {
        val cleaned = cleanContentDesc(rawText) ?: return null
        if (index == null) return cleaned
        val lower = cleaned.lowercase(Locale.ROOT)
        if (lower in index.exactLowerSet) {
            return cleaned
        }
        for (appLabel in index.prefixesDesc) {
            if (cleaned.length > appLabel.length + 1 &&
                cleaned.startsWith(appLabel, ignoreCase = true) &&
                cleaned[appLabel.length].isWhitespace()
            ) {
                val remainder = cleaned.substring(appLabel.length).trim()
                if (remainder.isNotEmpty()) {
                    return appLabel
                }
            }
        }
        return cleaned
    }

    internal fun sanitizeFallbackLabelForTests(rawText: String, context: Context): String? {
        return sanitizeFallbackLabel(rawText, getOrBuildInstalledLabelIndex(context.packageManager))
    }

    internal fun awaitLabelExecutorForTests() {
        labelExecutor.submit {}.get()
    }

    internal fun getResolvedHeaderLabelForTests(card: View): String? {
        return modifiedCards[card]?.cachedLabel
    }

    internal fun isCompactAnimActiveForTests(): Boolean = compactAnimActive

    internal fun isClearAllDismissActiveForTests(): Boolean = clearAllDismissActive

    private fun isIgnoredActionLabel(label: String): Boolean {
        val normalized = label.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return true
        return normalized in IGNORED_ACTION_LABELS ||
            normalized.contains("tùy chọn chuyên sâu") ||
            normalized.contains("tuy chon chuyen sau") ||
            normalized.contains("tùy chọn ứng dụng") ||
            normalized.contains("more options") ||
            normalized.contains("app options") ||
            normalized.contains("open menu")
    }

    private fun findHeaderLabelTextView(root: ViewGroup, sceneCls: Class<*>): String? {
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i) ?: continue
            if (sceneCls.isInstance(child)) continue
            if (child is TextView) {
                val text = child.text?.toString()?.trim()
                if (!text.isNullOrEmpty() && !isIgnoredActionLabel(text)) return text
            } else if (child is ViewGroup) {
                val nested = findHeaderLabelTextView(child, sceneCls)
                if (!nested.isNullOrEmpty()) return nested
            }
        }
        return null
    }

    private fun getTaskAccessor(cls: Class<*>): TaskAccessor {
        taskAccessorCache[cls]?.let { return it }
        fun findMethod(name: String): Method? {
            runCatching { cls.getMethod(name) }.getOrNull()?.let {
                runCatching { it.isAccessible = true }
                return it
            }
            var cur: Class<*>? = cls
            while (cur != null && cur !== Any::class.java) {
                val m = runCatching { cur.getDeclaredMethod(name) }.getOrNull()
                if (m != null) {
                    runCatching { m.isAccessible = true }
                    return m
                }
                cur = cur.superclass
            }
            return null
        }
        fun findField(name: String): Field? {
            var cur: Class<*>? = cls
            while (cur != null && cur !== Any::class.java) {
                val f = runCatching { cur.getDeclaredField(name) }.getOrNull()
                if (f != null) {
                    runCatching { f.isAccessible = true }
                    return f
                }
                cur = cur.superclass
            }
            return null
        }
        val compFields = TASK_COMPONENT_FIELDS.mapNotNull(::findField).toTypedArray()
        return TaskAccessor(
            getTask = findMethod("getTask"),
            taskField = findField("task"),
            getTasks = findMethod("getTasks"),
            tasksField = findField("tasks"),
            getTaskList = findMethod("getTaskList"),
            taskListField = findField("taskList"),
            getTaskData = findMethod("getTaskData"),
            taskDataField = findField("taskData"),
            getPackageName = findMethod("getPackageName"),
            getComponent = findMethod("getComponent"),
            getTopComponent = findMethod("getTopComponent"),
            getValue = findMethod("getValue"),
            keyField = findField("key"),
            componentFields = compFields,
        ).also { taskAccessorCache[cls] = it }
    }

    internal fun extractPackageName(target: Any?): String? {
        if (target == null) return null
        val visited = IdentityHashMap<Any, Boolean>()
        var inspectedCount = 0

        fun inspect(obj: Any?, depth: Int): String? {
            if (obj == null || depth > MAX_TASK_SCAN_DEPTH) return null
            if (inspectedCount >= MAX_TASK_SCAN_OBJECTS) return null
            if (obj is ComponentName) {
                return obj.packageName.takeIf(::isValidPackageName)
            }
            if (obj is Intent) {
                return (obj.component?.packageName ?: obj.`package`)?.takeIf(::isValidPackageName)
            }
            if (obj is ShortcutInfo) {
                return obj.`package`.takeIf(::isValidPackageName)
            }
            if (obj is CharSequence || obj is Number || obj is Boolean || obj is Enum<*> ||
                obj is Class<*> || obj is Drawable || obj is android.graphics.Bitmap ||
                obj is Context || obj is android.content.res.Resources
            ) {
                return null
            }
            if (visited.put(obj, java.lang.Boolean.TRUE) != null) return null
            inspectedCount += 1

            if (obj is WeakReference<*>) {
                return inspect(obj.get(), depth)
            }
            if (obj is Iterable<*>) {
                for (item in obj) {
                    inspect(item, depth)?.let { return it }
                }
                return null
            }
            if (obj is Array<*>) {
                for (item in obj) {
                    inspect(item, depth)?.let { return it }
                }
                return null
            }

            if (obj is View) {
                val tag = obj.tag
                if (tag != null) {
                    inspect(tag, depth)?.let { return it }
                }
            }

            val acc = getTaskAccessor(obj.javaClass)
            val directPkg = runCatching {
                acc.getPackageName?.invoke(obj) as? String
            }.getOrNull()?.takeIf(::isValidPackageName)
            if (directPkg != null) return directPkg

            val component = runCatching {
                acc.getComponent?.invoke(obj) as? ComponentName
            }.getOrNull() ?: runCatching {
                acc.getTopComponent?.invoke(obj) as? ComponentName
            }.getOrNull()
            component?.packageName?.takeIf(::isValidPackageName)?.let { return it }

            val key = runCatching { acc.keyField?.get(obj) }.getOrNull()
            if (key != null && key !== obj) {
                inspect(key, depth)?.let { return it }
            }
            for (field in acc.componentFields) {
                val fieldVal = runCatching { field.get(obj) }.getOrNull() ?: continue
                inspect(fieldVal, depth)?.let { return it }
            }

            val candidateChildren = arrayOf(
                runCatching { acc.getTask?.invoke(obj) }.getOrNull(),
                runCatching { acc.taskField?.get(obj) }.getOrNull(),
                runCatching { acc.getTasks?.invoke(obj) }.getOrNull(),
                runCatching { acc.tasksField?.get(obj) }.getOrNull(),
                runCatching { acc.getTaskList?.invoke(obj) }.getOrNull(),
                runCatching { acc.taskListField?.get(obj) }.getOrNull(),
                runCatching { acc.getTaskData?.invoke(obj) }.getOrNull(),
                runCatching { acc.taskDataField?.get(obj) }.getOrNull(),
                runCatching { acc.getValue?.invoke(obj) }.getOrNull(),
            )
            for (child in candidateChildren) {
                if (child != null && child !== obj) {
                    inspect(child, depth)?.let { return it }
                }
            }

            if (depth >= MAX_TASK_SCAN_DEPTH) return null
            var cls: Class<*>? = obj.javaClass
            var hops = 0
            while (cls != null && cls !== Any::class.java && hops < 3) {
                val clsName = cls.name
                if (clsName.startsWith("android.view.") ||
                    clsName.startsWith("android.widget.") ||
                    clsName.startsWith("android.graphics.") ||
                    clsName.startsWith("android.content.") ||
                    clsName.startsWith("android.app.") ||
                    clsName.startsWith("android.os.") ||
                    clsName.startsWith("java.") ||
                    clsName.startsWith("kotlin.")
                ) {
                    break
                }
                val currentCls = cls
                val fields = interestingFieldsCache[currentCls] ?: run {
                    val collected = runCatching {
                        currentCls.declaredFields.filter { field ->
                            if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) return@filter false
                            val fieldType = field.type
                            val fLower = field.name.lowercase(Locale.ROOT)
                            if (fieldType == String::class.java) {
                                return@filter fLower.contains("package") || fLower.contains("pkg")
                            }
                            if (Drawable::class.java.isAssignableFrom(fieldType) ||
                                android.graphics.Bitmap::class.java.isAssignableFrom(fieldType) ||
                                Context::class.java.isAssignableFrom(fieldType) ||
                                android.content.res.Resources::class.java.isAssignableFrom(fieldType) ||
                                View::class.java.isAssignableFrom(fieldType) ||
                                Paint::class.java.isAssignableFrom(fieldType) ||
                                Canvas::class.java.isAssignableFrom(fieldType) ||
                                Number::class.java.isAssignableFrom(fieldType)
                            ) {
                                return@filter false
                            }
                            val typeName = fieldType.name
                            ComponentName::class.java.isAssignableFrom(fieldType) ||
                                Intent::class.java.isAssignableFrom(fieldType) ||
                                ShortcutInfo::class.java.isAssignableFrom(fieldType) ||
                                Iterable::class.java.isAssignableFrom(fieldType) ||
                                typeName.contains("Task") ||
                                typeName.contains("Key") ||
                                typeName.contains("LiveData") ||
                                typeName.contains("StateFlow") ||
                                fLower.contains("task") ||
                                fLower.contains("key") ||
                                fLower.contains("item") ||
                                fLower.contains("data") ||
                                fLower.contains("info") ||
                                fLower.contains("component") ||
                                fLower.contains("intent") ||
                                fLower.contains("pkg") ||
                                fLower.contains("package")
                        }.onEach { runCatching { it.isAccessible = true } }.toTypedArray()
                    }.getOrDefault(emptyArray())
                    interestingFieldsCache[currentCls] = collected
                    collected
                }
                for (field in fields) {
                    val value = runCatching { field.get(obj) }.getOrNull() ?: continue
                    if (value is String) {
                        if (isValidPackageName(value)) return value
                    } else {
                        inspect(value, depth + 1)?.let { return it }
                    }
                }
                cls = cls.superclass
                hops += 1
            }
            return null
        }

        return inspect(target, depth = 0)
    }

    private fun isValidPackageName(value: String?): Boolean {
        if (value.isNullOrEmpty()) return false
        return value.contains('.') && !value.contains(' ') && !value.startsWith('.')
    }

    private fun isCardLockedCached(card: View, saved: SavedCardState?, nowMs: Long): Boolean {
        if (saved != null && saved.lockCheckAtMs > 0L && nowMs < saved.lockCheckAtMs) {
            return saved.cachedIsLocked
        }
        val locked = detectCardLocked(card, taskSceneViewClassRef)
        if (saved != null) {
            saved.cachedIsLocked = locked
            saved.lockCheckAtMs = nowMs + LOCK_CHECK_TTL_MS
        }
        return locked
    }

    private fun detectCardLocked(card: View, sceneCls: Class<*>?): Boolean {
        val cardDesc = card.contentDescription?.toString()?.lowercase()
        if (cardDesc != null &&
            (cardDesc.contains("đã khóa") || cardDesc.contains("đã khoá") || cardDesc.endsWith("locked") || cardDesc.contains(", locked"))
        ) {
            return true
        }
        if (hasLockedModelProperty(card, depth = 0)) {
            return true
        }
        if (card is ViewGroup && hasVisibleLockIndicator(card, sceneCls, depth = 0)) {
            return true
        }
        return false
    }

    private fun getLockProbe(cls: Class<*>): LockClassProbe {
        lockProbeCache[cls]?.let { return it }
        val boolMethods = ArrayList<Method>()
        val boolFields = ArrayList<Field>()
        val valueFields = ArrayList<Field>()
        val childMethods = ArrayList<Method>()
        val childFields = ArrayList<Field>()

        var cur: Class<*>? = cls
        var hops = 0
        while (cur != null && cur !== Any::class.java && hops < 3) {
            val name = cur.name
            if (name.startsWith("android.") || name.startsWith("androidx.") || name.startsWith("java.")) {
                break
            }
            for (m in cur.declaredMethods) {
                if (m.parameterCount != 0) continue
                val mLower = m.name.lowercase()
                val ret = m.returnType
                val isBool = ret == Boolean::class.javaPrimitiveType || ret == java.lang.Boolean::class.java
                if (isBool &&
                    mLower.contains("lock") &&
                    !mLower.startsWith("set") &&
                    !mLower.startsWith("on") &&
                    !mLower.startsWith("toggle") &&
                    !mLower.startsWith("change") &&
                    !mLower.startsWith("update")
                ) {
                    runCatching { m.isAccessible = true }
                    boolMethods.add(m)
                } else if (!ret.isPrimitive &&
                    (mLower == "gettask" || mLower == "gettaskdata" || mLower == "gettasklist" || mLower == "getlockdata")
                ) {
                    runCatching { m.isAccessible = true }
                    childMethods.add(m)
                }
            }
            for (f in cur.declaredFields) {
                val fLower = f.name.lowercase()
                val fType = f.type
                val isBool = fType == Boolean::class.javaPrimitiveType || fType == java.lang.Boolean::class.java
                if (isBool && fLower.contains("lock")) {
                    runCatching { f.isAccessible = true }
                    boolFields.add(f)
                } else if (!fType.isPrimitive && fType != String::class.java) {
                    val tName = fType.name.lowercase()
                    if (fLower.contains("lock")) {
                        runCatching { f.isAccessible = true }
                        valueFields.add(f)
                    } else if (fLower.contains("task") || tName.contains("task") || tName.contains("lock")) {
                        runCatching { f.isAccessible = true }
                        childFields.add(f)
                    }
                }
            }
            cur = cur.superclass
            hops += 1
        }
        return LockClassProbe(
            lockBoolMethods = boolMethods.toTypedArray(),
            lockBoolFields = boolFields.toTypedArray(),
            lockValueFields = valueFields.toTypedArray(),
            childTaskMethods = childMethods.toTypedArray(),
            childTaskFields = childFields.toTypedArray(),
        ).also { lockProbeCache[cls] = it }
    }

    private fun readReactiveBool(obj: Any?): Boolean {
        if (obj == null) return false
        if (obj is Boolean) return obj
        val clsName = obj.javaClass.name
        if (clsName.startsWith("android.") || clsName.startsWith("java.")) return false
        val getVal = runCatching { obj.javaClass.getMethod("getValue") }.getOrNull() ?: return false
        val v = runCatching { getVal.invoke(obj) }.getOrNull()
        return (v as? Boolean) == true
    }

    private fun hasLockedModelProperty(target: Any?, depth: Int): Boolean {
        if (target == null || depth > 2) return false
        if (target is Iterable<*>) {
            for (item in target) {
                if (hasLockedModelProperty(item, depth + 1)) return true
            }
            return false
        }
        val probe = getLockProbe(target.javaClass)
        for (m in probe.lockBoolMethods) {
            if ((runCatching { m.invoke(target) }.getOrNull() as? Boolean) == true) return true
        }
        for (f in probe.lockBoolFields) {
            if ((runCatching { f.get(target) }.getOrNull() as? Boolean) == true) return true
        }
        for (f in probe.lockValueFields) {
            val v = runCatching { f.get(target) }.getOrNull() ?: continue
            if (readReactiveBool(v)) return true
        }
        if (depth < 2) {
            for (m in probe.childTaskMethods) {
                val childObj = runCatching { m.invoke(target) }.getOrNull() ?: continue
                if (childObj !== target && hasLockedModelProperty(childObj, depth + 1)) return true
            }
            for (f in probe.childTaskFields) {
                val childObj = runCatching { f.get(target) }.getOrNull() ?: continue
                if (childObj !== target && hasLockedModelProperty(childObj, depth + 1)) return true
            }
        }
        return false
    }

    private fun getResourceEntryNameSafe(view: View): String {
        val id = view.id
        if (id == View.NO_ID || id == 0) return ""
        resEntryNameCache[id]?.let { return it }
        val resolved = runCatching { view.resources.getResourceEntryName(id).lowercase() }.getOrDefault("")
        if (resEntryNameCache.size < 128) {
            resEntryNameCache[id] = resolved
        }
        return resolved
    }

    private fun hasVisibleLockIndicator(group: ViewGroup, sceneCls: Class<*>?, depth: Int): Boolean {
        if (depth > 4) return false
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i) ?: continue
            if (sceneCls != null && sceneCls.isInstance(child)) continue
            if (child.visibility == View.VISIBLE && child.alpha > 0.05f) {
                val clsLower = child.javaClass.simpleName.lowercase()
                val resLower = getResourceEntryNameSafe(child)
                val descLower = child.contentDescription?.toString()?.lowercase().orEmpty()
                if (clsLower.contains("lock") || resLower.contains("lock")) {
                    if (hasLockedModelProperty(child, depth = 1)) return true
                    if (descLower.contains("unlock") ||
                        descLower.contains("mở khóa") ||
                        descLower.contains("mở khoá") ||
                        descLower.contains("locked") ||
                        descLower.contains("đã khóa") ||
                        descLower.contains("đã khoá")
                    ) {
                        return true
                    }
                    if (descLower.contains("lock this") ||
                        descLower.contains("khóa ứng dụng") ||
                        descLower.contains("khoá ứng dụng")
                    ) {
                        if (child.isSelected || child.isActivated || (child as? Checkable)?.isChecked == true) {
                            return true
                        }
                    } else {
                        return true
                    }
                }
                if (child is ViewGroup && hasVisibleLockIndicator(child, sceneCls, depth + 1)) {
                    return true
                }
            }
        }
        return false
    }

    private fun computeBackAlpha(depth: Float): Float {
        // Keep visible deck cards opaque (alpha = 1f) to avoid full-card offscreen GPU FBO layers.
        if (depth <= FADE_START_DEPTH) {
            return 1f
        }
        val t = ((depth - FADE_START_DEPTH) / (MAX_BACK_DEPTH - FADE_START_DEPTH)).coerceIn(0f, 1f)
        return (1f - t).coerceIn(0f, 1f)
    }

    private fun scheduleDarkIconFallback(card: View, saved: SavedCardState?) {
        val iconCls = taskIconViewClassRef ?: return
        val imageView = saved?.cachedDarkImageViewRef?.get()?.takeIf { it.isAttachedToWindow }
            ?: run {
                val rawIconView = saved?.cachedIconViewRef?.get()?.takeIf { it.isAttachedToWindow }
                    ?: findFirstDescendantOfClass(card, iconCls, maxDepth = 4)?.also {
                        saved?.cachedIconViewRef = WeakReference(it)
                    }
                    ?: return
                resolveTaskIconImageView(rawIconView, saved) ?: return
            }
        val current = imageView.drawable ?: return
        if (current === saved?.lastCheckedRawDrawableRef?.get()) return
        if (darkIconController.isDarkIconDrawable(current)) {
            saved?.lastCheckedRawDrawableRef = WeakReference(current)
            return
        }
        saved?.lastCheckedRawDrawableRef = WeakReference(current)
        synchronized(mapLock) {
            if (pendingIconUpdates.containsKey(imageView)) return
            pendingIconUpdates[imageView] = Unit
        }
        imageView.post {
            synchronized(mapLock) {
                pendingIconUpdates.remove(imageView)
            }
            if (!darkIconController.isEnabled) return@post
            val live = imageView.drawable ?: return@post
            if (darkIconController.isDarkIconDrawable(live)) return@post
            synchronized(mapLock) {
                rawTaskIcons[imageView] = live
            }
            val replaced = darkIconController.transformDrawable(imageView, live)
            if (replaced != null && replaced !== live) {
                imageView.setImageDrawable(replaced)
            }
        }
    }

    private fun findTaskListGroup(root: ViewGroup): ViewGroup? {
        val sceneCls = taskSceneViewClassRef ?: return null
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i) as? ViewGroup ?: continue
            if (hasTaskCardChild(child, sceneCls)) {
                return child
            }
            for (j in 0 until child.childCount) {
                val grandChild = child.getChildAt(j) as? ViewGroup ?: continue
                if (hasTaskCardChild(grandChild, sceneCls)) {
                    return grandChild
                }
            }
        }
        return null
    }

    private fun hasTaskCardChild(group: ViewGroup, sceneCls: Class<*>): Boolean {
        for (i in 0 until group.childCount) {
            val card = group.getChildAt(i)
            if (sceneCls.isInstance(card)) return true
            if (card is ViewGroup && findFirstDescendantOfClass(card, sceneCls, maxDepth = 3) != null) {
                return true
            }
        }
        return false
    }

    private fun findFirstDescendantOfClass(view: View, targetCls: Class<*>, maxDepth: Int): View? {
        if (targetCls.isInstance(view)) return view
        if (maxDepth <= 0 || view !is ViewGroup) return null
        for (i in 0 until view.childCount) {
            val child = view.getChildAt(i) ?: continue
            val found = findFirstDescendantOfClass(child, targetCls, maxDepth - 1)
            if (found != null) return found
        }
        return null
    }

    private fun restoreIconIfModified(saved: SavedCardState) {
        saved.hasHeaderLabel = false
        saved.lastHeaderSceneTop = Float.NaN
        saved.lastHeaderSceneLeft = Float.NaN
        saved.lastHeaderSceneRight = Float.NaN
        saved.lastHeaderSceneW = Float.NaN
        saved.lastRawSceneLeft = Int.MIN_VALUE
        saved.lastRawSceneTop = Int.MIN_VALUE
        saved.lastRawSceneRight = Int.MIN_VALUE
        saved.lastRawSceneBottom = Int.MIN_VALUE
        saved.cachedIconViewRef = null
        saved.cachedSceneViewRef = null
        saved.cachedDarkImageViewRef = null
        saved.labelSourceIconDrawableRef = null
        val iconState = saved.savedIcon ?: return
        val iconView = iconState.viewRef.get() ?: return
        iconView.translationX = iconState.translationX
        iconView.translationY = iconState.translationY
        iconView.scaleX = iconState.scaleX
        iconView.scaleY = iconState.scaleY
        iconView.pivotX = iconState.pivotX
        iconView.pivotY = iconState.pivotY
        saved.savedIcon = null
    }

    private fun restoreCardIfModified(card: View) {
        val saved = modifiedCards.remove(card) ?: return
        restoreIconIfModified(saved)
        card.translationX = saved.translationX
        card.translationY = saved.translationY
        card.scaleX = saved.scaleX
        card.scaleY = saved.scaleY
        card.alpha = saved.alpha
        card.elevation = saved.elevation
        card.translationZ = saved.translationZ
    }

    private fun restoreAllModifiedCards() {
        invalidateFrameCache()
        activeDismissCardRef = null
        activeDismissListRef = null
        activeDismissPrevChildCount = -1
        activeDismissFadedAtMs = 0L
        activeDismissCardRawLeft = Int.MIN_VALUE
        prevActiveListRef = null
        prevActiveChildCount = -1
        prevVisibleCards.clear()
        prevFrameSequence = 0L
        compactAnimActive = false
        openAnimActive = false
        clearAllDismissActive = false
        clearAllPeakShiftY = 0f
        clearAllMinFade = 1f
        clearAllDrivenCards.clear()
        openAnimDoneLists.clear()
        activeGestureCardRef = null
        gestureContainerRef = null
        isCardGestureActive = false
        lastUpwardGestureTimeMs = 0L
        gestureDownY = 0f
        gestureMovedUp = false
        tabHitRegions.clear()
        cachedRegionsListRef = null
        val listeners = activePreDrawListeners.entries.toList().also { activePreDrawListeners.clear() }
        listeners.forEach { (listView, listener) ->
            val vto = listView.viewTreeObserver
            if (vto.isAlive) {
                vto.removeOnPreDrawListener(listener)
            }
        }
        val attachListeners = attachedSessionListeners.entries.toList().also { attachedSessionListeners.clear() }
        attachListeners.forEach { (listView, listener) ->
            listView.removeOnAttachStateChangeListener(listener)
        }
        val winFocusListeners = focusListeners.entries.toList().also { focusListeners.clear() }
        winFocusListeners.forEach { (containerView, listener) ->
            val vto = containerView.viewTreeObserver
            if (vto.isAlive) {
                vto.removeOnWindowFocusChangeListener(listener)
            }
        }
        val snapshot = modifiedCards.entries.toList().also { modifiedCards.clear() }
        snapshot.forEach { (card, saved) ->
            restoreIconIfModified(saved)
            card.translationX = saved.translationX
            card.translationY = saved.translationY
            card.scaleX = saved.scaleX
            card.scaleY = saved.scaleY
            card.alpha = saved.alpha
            card.elevation = saved.elevation
            card.translationZ = saved.translationZ
        }
    }

    companion object {
        private const val LOG_TAG = "LockBlurHome"
        private const val SWIPE_DISMISS_THRESHOLD_DP = 6f
        private const val STACK_ANIM_DURATION_MS = 340L
        private const val ANIM_STAGGER_STEP = 0.055f
        private const val ANIM_MAX_STAGGER = 0.165f
        private const val CANCEL_ANIM_SCROLL_DP = 14f
        private const val DISMISS_AWAIT_REMOVAL_TIMEOUT_MS = 450L
        private const val OPEN_RESET_FOCUS_DELAY_MS = 150L
        private const val LOCK_CHECK_TTL_MS = 250L
        private const val CLEAR_ALL_TOUCH_GRACE_MS = 300L
        private const val CLEAR_ALL_MAX_DURATION_MS = 1400L
        private const val CLEAR_ALL_STAGGER_DP = 14f
        private const val SAFE_LEFT_MARGIN_DP = 6f
        private const val MAX_LEFT_PEEK_DP = 76f
        private const val LEFT_PEEK_CURVE_K = 0.85f

        private const val MAX_BACK_DEPTH = 3.4f
        private const val FADE_START_DEPTH = 2.2f
        private const val BACK_SCALE_STEP = 0.075f
        private const val MIN_BACK_SCALE = 0.74f

        private const val MAX_RIGHT_DEPTH = 1.4f
        private const val RIGHT_FADE_START_DEPTH = 0.75f

        // Keep Z separation continuous (never tied) and below Clear All / search bar.
        private const val BASE_Z_PX = 6f
        private const val BACK_MAX_Z_PX = 5.5f
        private const val BACK_Z_SLOPE_PX = 1.25f
        private const val RIGHT_Z_SLOPE_PX = 1.0f
        private const val MAX_Z_PX = 8f

        private const val HEADER_HIT_SLOP_DP = 36f
        private const val PX_EPSILON = 0.75f
        private const val UNIT_EPSILON = 0.008f

        private const val LABEL_RETRY_BACKOFF_MS = 2000L
        private const val INSTALLED_LABELS_TTL_MS = 300_000L
        private const val MAX_TASK_SCAN_DEPTH = 6
        private const val MAX_TASK_SCAN_OBJECTS = 64

        private const val HEADER_ICON_SIZE_DP = 24f
        private const val MIN_HEADER_ICON_SCALE = 0.20f
        private const val HEADER_LEFT_PAD_DP = 6f
        private const val HEADER_RIGHT_PAD_DP = 6f
        private const val HEADER_BOTTOM_GAP_DP = 8f
        private const val HEADER_ICON_TEXT_GAP_DP = 8f
        private const val HEADER_TEXT_SP = 14.5f
        private const val HEADER_SHADOW_COLOR = 0xAA000000.toInt()
        private const val HEADER_SHADOW_ALPHA_F = 0xAA / 255f
        private const val LABEL_FADE_START_NORM = 0.12f
        private const val LABEL_FADE_SPAN_NORM = 0.42f

        private val TASK_COMPONENT_FIELDS = arrayOf(
            "baseIntent",
            "baseActivity",
            "realActivity",
            "origActivity",
            "topActivity",
            "sourceComponent",
            "componentName",
            "component",
        )
        private val IGNORED_ACTION_LABELS = setOf(
            "tùy chọn chuyên sâu",
            "tuy chon chuyen sau",
            "tùy chọn ứng dụng",
            "tùy chọn khác",
            "thêm tùy chọn",
            "more options",
            "app options",
            "open menu",
            "menu",
            "options",
        )
    }
}
