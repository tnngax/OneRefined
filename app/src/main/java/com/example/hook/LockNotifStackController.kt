package com.example.hook

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.Shader
import android.os.SystemClock
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import android.widget.OverScroller
import com.example.data.BlurConfig
import com.example.data.PrefsContract
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Arranges Lock Screen notifications into an iOS-style bottom-anchored 3-card stack above the
 * bottom shortcut affordances (and cleanly above the bottom music player when present), using only
 * verified One UI 6.1 SystemUI fields from `NotificationStackScrollLayout` and `AmbientState`.
 *
 * Supports swipe-up on stacked cards to expand into One UI's normal notification list, and
 * swipe-down at the top of the expanded notification list to collapse back into the stack.
 */
internal class LockNotifStackController {

    var onStackLayoutChanged: (() -> Unit)? = null
    var onStackStateChanged: ((stackExpanded: Boolean, shadeOrQsExpanded: Boolean) -> Unit)? = null
    var onGroupTransitionStart: ((expand: Boolean, finalStackedTopOnScreen: Int?) -> Unit)? = null
    var onGroupTransitionTick: ((progress: Float) -> Unit)? = null
    var onGroupTransitionEnd: ((expanded: Boolean) -> Unit)? = null

    @Volatile
    private var enabled: Boolean = PrefsContract.DEFAULT_LOCK_NOTIF_STACK_ENABLED

    @Volatile
    private var stackUserExpanded: Boolean = false

    private val hookedLoaders: MutableSet<ClassLoader> =
        Collections.newSetFromMap(WeakHashMap())

    private class SavedRowStyle(
        val translationY: Float,
        val elevation: Float,
        val translationZ: Float,
        val ambientShadowColor: Int,
        val spotShadowColor: Int,
    )

    private class OccludedRowState(
        val bgView: WeakReference<View>?,
        val bgActualHeight: Int,
        val bgClipTop: Int,
        val bgClipBottom: Int,
    )

    private val stackedRows = WeakHashMap<View, SavedRowStyle>()
    private val occludedRowState = WeakHashMap<View, OccludedRowState>()
    private val occludedContentRows = WeakHashMap<View, Boolean>()
    private val nativeTranslationY = WeakHashMap<View, Float>()
    private val hiddenShelves = WeakHashMap<View, Unit>()
    private var lastNsslRef: WeakReference<ViewGroup>? = null

    private val nsslScreenLoc = IntArray(2)
    private val panelScreenLoc = IntArray(2)

    private var hasStackedHitBounds: Boolean = false
    private var stackedHitTop: Float = 0f
    private var stackedHitBottom: Float = 0f
    private var lastStackedTopOnScreen: Int? = null
    private var lastNotifiedTopOnScreen: Int? = null

    private var touchMode: Int = TOUCH_NONE
    private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var lastMoveY: Float = 0f
    private var interceptedSwipe: Boolean = false
    private var forwardingSyntheticCancel: Boolean = false
    private var velocityTracker: VelocityTracker? = null
    private var listScroller: OverScroller? = null
    private var listScrollY: Float = 0f
    private var collapseStartScrollY: Float = 0f
    private var listFlingActive: Boolean = false
    private val listScrolledRows = WeakHashMap<View, Float>()

    private var lastReportedExpanded: Boolean? = null
    private var lastReportedShadeOrQs: Boolean? = null

    @Volatile
    private var nsslClassRef: Class<*>? = null

    @Volatile
    private var rowClassRef: Class<*>? = null

    @Volatile
    private var bgClassRef: Class<*>? = null

    @Volatile
    private var shelfClassRef: Class<*>? = null

    @Volatile
    private var lastKnownKeyguardNotDozing: Boolean = false

    private class NsslFields(
        val ambientState: Field?,
        val shelf: Field?,
        val ownScrollY: Field?,
        val qsFullScreen: Field?,
        val qsExpansionFraction: Field?,
        val maxDisplayedNotifications: Field?,
        val topPadding: Field?,
        val bottomMargin: Field?,
        val maxLayoutHeight: Field?,
        val paddingBetweenElements: Field?,
        val getTopPaddingMethod: java.lang.reflect.Method?,
        val getScrollRangeMethod: java.lang.reflect.Method?,
    )

    private class AmbientFields(
        val statusBarState: Field?,
        val dozing: Field?,
        val dozeAmount: Field?,
        val hideAmount: Field?,
        val clearAllInProgress: Field?,
        val maxAllowedKeyguardNotifications: Field?,
    )

    private class ShelfFields(
        val hostLayout: Field?,
    )

    private class ViewStateFields(
        val inShelf: Field?,
        val hidden: Field?,
        val alpha: Field?,
        val height: Field?,
        val clipTopAmount: Field?,
        val clipBottomAmount: Field?,
        val yTranslation: Field?,
        val tagAnimatorTranslationY: Int,
    )

    private class RowFields(
        val isPinned: Field?,
        val isHeadsUp: Field?,
        val userLocked: Field?,
        val actualHeight: Field?,
        val clipTopAmount: Field?,
        val clipBottomAmount: Field?,
        val backgroundNormal: Field?,
        val getIntrinsicHeightMethod: java.lang.reflect.Method?,
        val setActualHeightMethod: java.lang.reflect.Method?,
        val setClipBottomAmountMethod: java.lang.reflect.Method?,
    )

    private class BgFields(
        val actualHeight: Field?,
        val clipTopAmount: Field?,
        val clipBottomAmount: Field?,
    )

    @Volatile
    private var nsslFields: NsslFields? = null

    @Volatile
    private var ambientFields: AmbientFields? = null

    @Volatile
    private var shelfFields: ShelfFields? = null

    @Volatile
    private var viewStateFields: ViewStateFields? = null

    @Volatile
    private var viewStateFieldsResolved: Boolean = false

    @Volatile
    private var rowFields: RowFields? = null

    @Volatile
    private var bgFields: BgFields? = null

    fun isStackUserExpanded(): Boolean = stackUserExpanded

    fun isCollapsedStackActive(): Boolean {
        return enabled && !stackUserExpanded && !stackTransitionActive && lastKnownKeyguardNotDozing
    }

    fun isPointInCollapsedStack(panelView: View, x: Float, y: Float): Boolean {
        if (!isCollapsedStackActive()) return false
        val nssl = lastNsslRef?.get() ?: return false
        if (!nssl.isAttachedToWindow || nssl.width <= 0 || nssl.height <= 0) return false

        panelView.getLocationOnScreen(panelScreenLoc)
        nssl.getLocationOnScreen(nsslScreenLoc)
        val nsslX = x + (panelScreenLoc[0] - nsslScreenLoc[0])
        val nsslY = y + (panelScreenLoc[1] - nsslScreenLoc[1])
        if (nsslX < 0f || nsslX > nssl.width || nsslY < 0f || nsslY > nssl.height) {
            return false
        }

        val hitSlop = TOUCH_HIT_SLOP_DP * nssl.resources.displayMetrics.density
        if (hasStackedHitBounds && nsslY >= stackedHitTop - hitSlop && nsslY <= stackedHitBottom) {
            return true
        }
        return isPointInsideExcludedRow(nssl, nsslX, nsslY)
    }

    fun isExpandedStackActive(): Boolean {
        return enabled && stackUserExpanded && !stackTransitionActive && lastKnownKeyguardNotDozing
    }

    fun isPointInExpandedStack(panelView: View, x: Float, y: Float): Boolean {
        if (!isExpandedStackActive()) return false
        val nssl = lastNsslRef?.get() ?: return false
        if (!nssl.isAttachedToWindow || nssl.width <= 0 || nssl.height <= 0) return false

        panelView.getLocationOnScreen(panelScreenLoc)
        nssl.getLocationOnScreen(nsslScreenLoc)
        val nsslX = x + (panelScreenLoc[0] - nsslScreenLoc[0])
        val nsslY = y + (panelScreenLoc[1] - nsslScreenLoc[1])
        if (nsslX < 0f || nsslX > nssl.width || nsslY < 0f || nsslY > nssl.height) {
            return false
        }
        if (isPointInsideExcludedRow(nssl, nsslX, nsslY)) return true

        val metrics = computeExpandedListMetrics(nssl) ?: return false
        val hitSlop = TOUCH_HIT_SLOP_DP * nssl.resources.displayMetrics.density
        val minVisibleTop = max(metrics.minNativeTop - listScrollY, metrics.frameTop)
        val maxVisibleBottom = min(metrics.maxNativeBottom - listScrollY, metrics.frameBottom)
        if (maxVisibleBottom <= minVisibleTop || nsslY < minVisibleTop - hitSlop || nsslY > maxVisibleBottom) {
            return false
        }
        var minLeft = Float.MAX_VALUE
        var maxRight = -Float.MAX_VALUE
        for (i in metrics.rows.indices) {
            val row = metrics.rows[i]
            val l = row.x
            val r = l + row.width
            if (l < minLeft) minLeft = l
            if (r > maxRight) maxRight = r
        }
        if (minLeft != Float.MAX_VALUE && maxRight > minLeft) {
            return nsslX >= minLeft - hitSlop && nsslX <= maxRight + hitSlop
        }
        return true
    }

    fun readStackedTopOnScreen(): Int? {
        if (!enabled) return null
        if (stackUserExpanded && !stackTransitionActive) return null
        return lastStackedTopOnScreen
    }

    fun bindClockBlockGeometryReader(reader: () -> LockClockPositionController.ClockBlockGeometry?) {
        barFollowController.readClockBlockGeometry = reader
    }

    fun onClockGeometryChanged() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            mainHandler.post { onClockGeometryChanged() }
            return
        }
        val nssl = lastNsslRef?.get() ?: return
        if (!nssl.isAttachedToWindow) return
        if (!enabled) {
            refreshBarFollow(nssl, inDraw = false)
            nssl.invalidate()
        }
    }

    fun invalidateStack() {
        val nssl = lastNsslRef?.get() ?: return
        if (nssl.isAttachedToWindow) {
            nssl.invalidate()
        }
    }

    fun resetToCollapsedStack() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            mainHandler.post { resetToCollapsedStack() }
            return
        }
        val needsReset = stackUserExpanded ||
            stackTransitionActive ||
            stackTransitionProgress > 0.001f ||
            listScrollY > 0.5f ||
            listScrolledRows.isNotEmpty()
        if (!needsReset) return

        val nssl = lastNsslRef?.get()
        stopListFling(nssl)
        val wasActive = stackTransitionActive
        val wasExpanded = stackUserExpanded
        stackTransitionAnimator?.cancel()
        stackTransitionAnimator = null
        stackTransitionActive = false
        stackTransitionProgress = 0f
        transitionTargetExpanded = false
        listScrollY = 0f
        collapseStartScrollY = 0f
        resetTouchTracking()
        stackUserExpanded = false
        restoreListScrollRows()
        if (wasActive || wasExpanded) {
            onGroupTransitionEnd?.invoke(false)
        }
        notifyStateIfChanged(shadeOrQs = false, defer = false)
        if (nssl != null && nssl.isAttachedToWindow) {
            if (enabled && isKeyguardUnexpandedNotDozing(nssl)) {
                applyOrRestore(nssl, inDraw = false)
            } else {
                restoreAll(deferInvalidate = false)
            }
            nssl.invalidate()
        } else {
            restoreAll(deferInvalidate = false)
        }
    }

    private val barFollowController = LockBarNotifFollowController()

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var inDispatchDraw: Boolean = false
    private var stackTransitionAnimator: ValueAnimator? = null
    private var stackTransitionActive: Boolean = false
    private var stackTransitionProgress: Float = 0f // 0f = stacked, 1f = expanded
    private var transitionTargetExpanded: Boolean = false

    private var restingListTopY: Float = Float.NaN
    private val scratchClipRect = Rect()
    private val fadeTopShader = LinearGradient(0f, 0f, 0f, 1f, Color.BLACK, Color.TRANSPARENT, Shader.TileMode.CLAMP)
    private val fadeBottomShader = LinearGradient(0f, 0f, 0f, 1f, Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP)
    private val fadeShaderMatrix = Matrix()
    private val fadeMaskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
    }
    private var pendingFadeSaveCount: Int = -1
    private var pendingFadeViewRef: WeakReference<ViewGroup>? = null
    private var pendingFadeFrameTop: Float = 0f
    private var pendingFadeFrameBottom: Float = 0f
    private var pendingTopFadeH: Float = 0f
    private var pendingBottomFadeH: Float = 0f

    private class ExpandedListMetrics(
        val rows: List<View>,
        val minNativeTop: Float,
        val maxNativeBottom: Float,
        val frameTop: Float,
        val frameBottom: Float,
        val scrollRange: Float,
    )

    private val listFlingRunnable = object : Runnable {
        override fun run() {
            val scroller = listScroller ?: run {
                listFlingActive = false
                return
            }
            val nssl = lastNsslRef?.get()
            if (nssl == null ||
                !nssl.isAttachedToWindow ||
                !enabled ||
                !stackUserExpanded ||
                stackTransitionActive ||
                !isKeyguardUnexpandedNotDozing(nssl)
            ) {
                listFlingActive = false
                return
            }
            if (scroller.computeScrollOffset()) {
                val metrics = computeExpandedListMetrics(nssl)
                val maxScroll = metrics?.scrollRange ?: 0f
                val target = scroller.currY.toFloat().coerceIn(0f, maxScroll)
                listScrollY = target
                if (metrics != null) {
                    applyExpandedListScrollToRows(metrics)
                }
                nssl.invalidate()
                if (target <= 0f && scroller.currY <= 0 ||
                    target >= maxScroll && scroller.currY >= maxScroll ||
                    scroller.isFinished
                ) {
                    scroller.abortAnimation()
                    listFlingActive = false
                } else {
                    nssl.postOnAnimation(this)
                }
            } else {
                listFlingActive = false
            }
        }
    }

    fun updateConfig(config: BlurConfig) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            mainHandler.post { updateConfig(config) }
            return
        }
        val changed = enabled != config.lockNotifStackEnabled
        enabled = config.lockNotifStackEnabled
        if (changed) {
            val nssl = lastNsslRef?.get()
            if (!enabled) {
                stopListFling(nssl)
                listScrollY = 0f
                collapseStartScrollY = 0f
                cancelStackTransition(resetToCollapsed = true)
                stackUserExpanded = false
                restoreAll(deferInvalidate = false)
                if (nssl != null) {
                    refreshBarFollow(nssl, inDraw = false)
                }
            } else {
                restoreBarFollowAll(nssl, deferLayout = false)
            }
            notifyStateIfChanged(shadeOrQs = false, defer = false)
            nssl?.let { target ->
                runCatching { XposedHelpers.callMethod(target, "requestChildrenUpdate") }
                target.requestLayout()
                target.invalidate()
            }
        }
    }

    @Synchronized
    fun install(classLoader: ClassLoader?): Boolean {
        if (classLoader == null) return false
        if (hookedLoaders.contains(classLoader)) return true

        val nsslClass = XposedHelpers.findClassIfExists(CLASS_NSSL, classLoader) ?: return false
        val ambientClass = XposedHelpers.findClassIfExists(CLASS_AMBIENT_STATE, classLoader)
        val rowClass = XposedHelpers.findClassIfExists(CLASS_EXPANDABLE_ROW, classLoader)
        val bgClass = XposedHelpers.findClassIfExists(CLASS_NOTIFICATION_BG_VIEW, classLoader)
        val sizeCalcClass = XposedHelpers.findClassIfExists(CLASS_STACK_SIZE_CALCULATOR, classLoader)
        val shelfClass = XposedHelpers.findClassIfExists(CLASS_NOTIFICATION_SHELF, classLoader)

        val actualLoader = nsslClass.classLoader ?: classLoader
        if (hookedLoaders.contains(actualLoader)) {
            hookedLoaders.add(classLoader)
            return true
        }
        hookedLoaders.add(actualLoader)
        hookedLoaders.add(classLoader)

        nsslClassRef = nsslClass
        rowClassRef = rowClass
        bgClassRef = bgClass
        shelfClassRef = shelfClass
        nsslFields = NsslFields(
            ambientState = findField(nsslClass, "mAmbientState"),
            shelf = findField(nsslClass, "mShelf"),
            ownScrollY = findField(nsslClass, "mOwnScrollY"),
            qsFullScreen = findField(nsslClass, "mQsFullScreen"),
            qsExpansionFraction = findField(nsslClass, "mQsExpansionFraction"),
            maxDisplayedNotifications = findField(nsslClass, "mMaxDisplayedNotifications"),
            topPadding = findField(nsslClass, "mTopPadding"),
            bottomMargin = findField(nsslClass, "mBottomMargin"),
            maxLayoutHeight = findField(nsslClass, "mMaxLayoutHeight"),
            paddingBetweenElements = findField(nsslClass, "mPaddingBetweenElements"),
            getTopPaddingMethod = findMethodNoArgs(nsslClass, "getTopPadding"),
            getScrollRangeMethod = findMethodNoArgs(nsslClass, "getScrollRange"),
        )
        if (ambientClass != null) {
            ambientFields = AmbientFields(
                statusBarState = findField(ambientClass, "mStatusBarState"),
                dozing = findField(ambientClass, "mDozing"),
                dozeAmount = findField(ambientClass, "mDozeAmount"),
                hideAmount = findField(ambientClass, "mHideAmount"),
                clearAllInProgress = findField(ambientClass, "mClearAllInProgress"),
                maxAllowedKeyguardNotifications = findField(ambientClass, "mMaxAllowedKeyguardNotifications"),
            )
        }
        if (shelfClass != null) {
            shelfFields = ShelfFields(
                hostLayout = findField(shelfClass, "mHostLayout"),
            )
        }
        if (rowClass != null) {
            rowFields = RowFields(
                isPinned = findField(rowClass, "mIsPinned"),
                isHeadsUp = findField(rowClass, "mIsHeadsUp"),
                userLocked = findField(rowClass, "mUserLocked"),
                actualHeight = findField(rowClass, "mActualHeight"),
                clipTopAmount = findField(rowClass, "mClipTopAmount"),
                clipBottomAmount = findField(rowClass, "mClipBottomAmount"),
                backgroundNormal = findField(rowClass, "mBackgroundNormal"),
                getIntrinsicHeightMethod = findMethodNoArgs(rowClass, "getIntrinsicHeight"),
                setActualHeightMethod = findMethod(
                    rowClass,
                    "setActualHeight",
                    Int::class.javaPrimitiveType!!,
                    Boolean::class.javaPrimitiveType!!,
                ),
                setClipBottomAmountMethod = findMethod(
                    rowClass,
                    "setClipBottomAmount",
                    Int::class.javaPrimitiveType!!,
                ),
            )
            var drawChildOwner: Class<*> = ViewGroup::class.java
            var currentCls: Class<*>? = rowClass
            while (currentCls != null && currentCls != ViewGroup::class.java && currentCls != Any::class.java) {
                if (hasDeclaredMethod(
                        currentCls,
                        "drawChild",
                        Canvas::class.java,
                        View::class.java,
                        Long::class.javaPrimitiveType!!,
                    )
                ) {
                    drawChildOwner = currentCls
                    break
                }
                currentCls = currentCls.superclass
            }
            runCatching {
                XposedHelpers.findAndHookMethod(
                    drawChildOwner,
                    "drawChild",
                    Canvas::class.java,
                    View::class.java,
                    Long::class.javaPrimitiveType!!,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!enabled || occludedContentRows.isEmpty()) return
                            val row = param.thisObject as? View ?: return
                            if (occludedContentRows[row] != true) return
                            val child = param.args.getOrNull(1) as? View ?: return
                            val trackedBg = occludedRowState[row]?.bgView?.get()
                            if (!isBackgroundChild(child, trackedBg)) {
                                param.result = false
                            }
                        }
                    },
                )
            }.onFailure {
                XposedBridge.log("$LOG_TAG: Failed hooking ${drawChildOwner.simpleName}.drawChild: ${it.message}")
            }
        }
        if (bgClass != null) {
            bgFields = BgFields(
                actualHeight = findField(bgClass, "mActualHeight"),
                clipTopAmount = findField(bgClass, "mClipTopAmount"),
                clipBottomAmount = findField(bgClass, "mClipBottomAmount"),
            )
        }

        if (sizeCalcClass != null) {
            val sizeCalcHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val argNssl = (param.args.firstOrNull() as? ViewGroup)
                        ?.takeIf { nsslClass.isInstance(it) }
                    val targetNssl = argNssl ?: lastNsslRef?.get()
                    val orig = (param.result as? Int) ?: return
                    if (isKeyguardAllowingFullList(targetNssl)) {
                        if (orig in 0 until UNLIMITED_KEYGUARD_NOTIFICATIONS) {
                            param.result = UNLIMITED_KEYGUARD_NOTIFICATIONS
                        }
                    } else if (isBarFollowActiveForHook(targetNssl)) {
                        barFollowController.recordNativeMax(orig)
                        val clamped = barFollowController.clampMaxForHook(orig, orig)
                        if (clamped != orig) {
                            param.result = clamped
                        }
                    }
                }
            }
            hookAllDeclaredMethods(sizeCalcClass, "computeMaxKeyguardNotifications", sizeCalcHook)
            hookAllDeclaredMethods(sizeCalcClass, "getMaxKeyguardNotifications", sizeCalcHook)
        }

        hookAllDeclaredMethods(
            nsslClass,
            "setMaxDisplayedNotifications",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val nssl = param.thisObject as? ViewGroup ?: return
                    lastNsslRef = WeakReference(nssl)
                    val requested = (param.args.firstOrNull() as? Int) ?: return
                    if (isKeyguardAllowingFullList(nssl)) {
                        if (requested in 1 until UNLIMITED_KEYGUARD_NOTIFICATIONS) {
                            param.args[0] = UNLIMITED_KEYGUARD_NOTIFICATIONS
                        }
                    } else if (!barFollowController.isInternalWrite() && isBarFollowActiveForHook(nssl)) {
                        barFollowController.recordNativeMax(requested)
                        val clamped = barFollowController.clampMaxForHook(requested, requested)
                        if (clamped != requested) {
                            param.args[0] = clamped
                        }
                    }
                }
            },
        )

        hookAllDeclaredMethods(
            nsslClass,
            "getMaxDisplayedNotifications",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val nssl = param.thisObject as? ViewGroup ?: return
                    val orig = (param.result as? Int) ?: return
                    if (isKeyguardAllowingFullList(nssl)) {
                        if (orig in 1 until UNLIMITED_KEYGUARD_NOTIFICATIONS) {
                            param.result = UNLIMITED_KEYGUARD_NOTIFICATIONS
                        }
                    } else if (isBarFollowActiveForHook(nssl)) {
                        val clamped = barFollowController.clampMaxForHook(orig, orig)
                        if (clamped != orig) {
                            param.result = clamped
                        }
                    }
                }
            },
        )

        if (ambientClass != null) {
            hookAllDeclaredMethods(
                ambientClass,
                "setMaxAllowedKeyguardNotifications",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val targetNssl = lastNsslRef?.get()
                        val requested = (param.args.firstOrNull() as? Int) ?: return
                        if (isKeyguardAllowingFullList(targetNssl)) {
                            if (requested in 1 until UNLIMITED_KEYGUARD_NOTIFICATIONS) {
                                param.args[0] = UNLIMITED_KEYGUARD_NOTIFICATIONS
                            }
                        } else if (!barFollowController.isInternalWrite() && isBarFollowActiveForHook(targetNssl)) {
                            barFollowController.recordNativeMax(requested)
                            val clamped = barFollowController.clampMaxForHook(requested, requested)
                            if (clamped != requested) {
                                param.args[0] = clamped
                            }
                        }
                    }
                },
            )
        }

        if (shelfClass != null) {
            hookAllDeclaredMethods(
                shelfClass,
                "updateState",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val shelf = param.thisObject as? View ?: return
                        val host = resolveShelfHost(shelf)
                        if (isKeyguardAllowingFullList(host)) {
                            suppressShelfInState(shelf, host)
                        } else if (host != null && isBarFollowActiveForHook(host)) {
                            val nf = nsslFields
                            val ambient = runCatching { nf?.ambientState?.get(host) }.getOrNull()
                            barFollowController.onShelfUpdateStateAfter(
                                shelf = shelf,
                                host = host,
                                stackScrollState = param.args.firstOrNull(),
                                stackEnabled = enabled,
                                keyguardActive = isKeyguardUnexpandedNotDozing(host),
                                ownScrollY = readOwnScrollY(host),
                                rowClass = rowClassRef,
                                topPaddingPx = readNsslTopPadding(host),
                                gapPx = readNsslPaddingBetweenElements(host),
                                maxDisplayedField = nf?.maxDisplayedNotifications,
                                ambientStateObj = ambient,
                                ambientMaxAllowedField = ambientFields?.maxAllowedKeyguardNotifications,
                                readRowHeight = ::readUnclippedRowHeight,
                                isRowExcluded = ::isExcludedRow,
                                readViewStateInShelf = ::readRowInShelf,
                                readViewStateAccess = ::toBarFollowViewStateAccess,
                            )
                        }
                    }
                },
            )

            hookAllDeclaredMethods(
                shelfClass,
                "updateAppearance",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val shelf = param.thisObject as? View ?: return
                        val host = resolveShelfHost(shelf)
                        if (isKeyguardAllowingFullList(host)) {
                            if (shelf.alpha != 0f) {
                                shelf.alpha = 0f
                            }
                            hiddenShelves[shelf] = Unit
                            runCatching {
                                XposedHelpers.callMethod(shelf, "setHasItemsInStableState", false)
                            }
                        } else if (isBarFollowActiveForHook(host)) {
                            barFollowController.onShelfUpdateAppearanceAfter(
                                shelf = shelf,
                                host = host,
                                rowClass = rowClassRef,
                                isRowExcluded = ::isExcludedRow,
                                readRowHeight = ::readUnclippedRowHeight,
                                readViewStateInShelf = ::readRowInShelf,
                            )
                        }
                    }
                },
            )
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                nsslClass,
                "applyCurrentState",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val nssl = param.thisObject as? ViewGroup ?: return
                        lastNsslRef = WeakReference(nssl)
                        restoreListScrolledRowsBeforeLayout()
                        updateLastKnownKeyguardState(nssl)
                        if (isKeyguardAllowingFullList(nssl)) {
                            enforceUnlimitedKeyguardNotifications(nssl)
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val nssl = param.thisObject as? ViewGroup ?: return
                        lastNsslRef = WeakReference(nssl)
                        captureNativeTranslations(nssl)
                        if (!enabled) {
                            barFollowController.captureNativeStateIfIdle(
                                nssl = nssl,
                                stackEnabled = enabled,
                                rowClass = rowClassRef,
                                shelf = readNsslShelf(nssl),
                                topPaddingPx = readNsslTopPadding(nssl),
                                isRowExcluded = ::isExcludedRow,
                            )
                        }
                        applyOrRestore(nssl)
                    }
                },
            )
        }.onFailure {
            XposedBridge.log("$LOG_TAG: Failed hooking NSSL.applyCurrentState: ${it.message}")
        }

        runCatching {
            val drawOwner = if (hasDeclaredMethod(nsslClass, "dispatchDraw", Canvas::class.java)) {
                nsslClass
            } else {
                ViewGroup::class.java
            }
            XposedHelpers.findAndHookMethod(
                drawOwner,
                "dispatchDraw",
                Canvas::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val targetCls = nsslClassRef ?: return
                        val viewGroup = param.thisObject as? ViewGroup ?: return
                        if (drawOwner === ViewGroup::class.java && !targetCls.isInstance(viewGroup)) return
                        if (inDispatchDraw) return
                        lastNsslRef = WeakReference(viewGroup)
                        val canvas = param.args.firstOrNull() as? Canvas
                        inDispatchDraw = true
                        try {
                            runCatching { applyOrRestore(viewGroup, inDraw = true) }
                            if (canvas != null) {
                                runCatching { prepareListFadeLayer(viewGroup, canvas) }
                            }
                        } finally {
                            inDispatchDraw = false
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val viewGroup = param.thisObject as? ViewGroup ?: return
                        val canvas = param.args.firstOrNull() as? Canvas ?: return
                        finishListFadeLayer(viewGroup, canvas)
                    }
                },
            )
        }.onFailure {
            XposedBridge.log("$LOG_TAG: Failed hooking dispatchDraw for NSSL: ${it.message}")
        }

        runCatching {
            val touchOwner = if (hasDeclaredMethod(nsslClass, "dispatchTouchEvent", MotionEvent::class.java)) {
                nsslClass
            } else {
                ViewGroup::class.java
            }
            XposedHelpers.findAndHookMethod(
                touchOwner,
                "dispatchTouchEvent",
                MotionEvent::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (forwardingSyntheticCancel) return
                        val targetCls = nsslClassRef ?: return
                        val viewGroup = param.thisObject as? ViewGroup ?: return
                        if (touchOwner === ViewGroup::class.java && !targetCls.isInstance(viewGroup)) return
                        lastNsslRef = WeakReference(viewGroup)
                        val event = param.args.firstOrNull() as? MotionEvent ?: return
                        when (runCatching { handleNsslTouch(viewGroup, event) }.getOrDefault(HANDLE_PASS)) {
                            HANDLE_CONSUMED -> param.result = true
                            HANDLE_REJECT -> param.result = false
                        }
                    }
                },
            )
        }.onFailure {
            XposedBridge.log("$LOG_TAG: Failed hooking dispatchTouchEvent for NSSL: ${it.message}")
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                nsslClass,
                "updateViewShadows",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!enabled || stackUserExpanded) return
                        val nssl = param.thisObject as? ViewGroup ?: return
                        if (!isKeyguardUnexpandedNotDozing(nssl)) return
                        stackedRows.keys.toList().forEach(::clearFakeShadow)
                    }
                },
            )
        }.onFailure {
            XposedBridge.log("$LOG_TAG: Failed hooking NSSL.updateViewShadows: ${it.message}")
        }

        XposedBridge.log("$LOG_TAG: Installed LockNotifStackController hooks in $actualLoader")
        return true
    }

    private fun captureNativeTranslations(nssl: ViewGroup) {
        val rowCls = rowClassRef ?: return
        for (i in 0 until nssl.childCount) {
            val child = nssl.getChildAt(i)
            if (rowCls.isInstance(child)) {
                nativeTranslationY[child] = child.translationY
            }
        }
    }

    private fun handleNsslTouch(nssl: ViewGroup, ev: MotionEvent): Int {
        if (!enabled) {
            resetTouchTracking()
            return HANDLE_PASS
        }

        val action = ev.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            resetTouchTracking()
            if (ev.pointerCount != 1 || !isKeyguardUnexpandedNotDozing(nssl)) {
                return HANDLE_PASS
            }

            val hitSlop = TOUCH_HIT_SLOP_DP * nssl.resources.displayMetrics.density
            if (!stackUserExpanded) {
                if (hasStackedHitBounds) {
                    val outsideStack = ev.y < stackedHitTop - hitSlop || ev.y > stackedHitBottom
                    if (outsideStack &&
                        !stackTransitionActive &&
                        readOwnScrollY(nssl) <= 2 &&
                        !isPointInsideExcludedRow(nssl, ev.x, ev.y)
                    ) {
                        nssl.parent?.requestDisallowInterceptTouchEvent(false)
                        return HANDLE_REJECT
                    }
                    if (ev.y >= stackedHitTop - hitSlop &&
                        ev.y <= stackedHitBottom
                    ) {
                        touchMode = TOUCH_WAIT_EXPAND
                        activePointerId = ev.getPointerId(0)
                        downX = ev.x
                        downY = ev.y
                        lastMoveY = ev.y
                        nssl.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                } else if (!stackTransitionActive &&
                    readOwnScrollY(nssl) <= 2 &&
                    !isPointInsideExcludedRow(nssl, ev.x, ev.y)
                ) {
                    nssl.parent?.requestDisallowInterceptTouchEvent(false)
                    return HANDLE_REJECT
                }
            } else {
                val metrics = computeExpandedListMetrics(nssl)
                val ownScrollY = readOwnScrollY(nssl)
                if (metrics != null && !stackTransitionActive) {
                    val minVisibleTop = max(metrics.minNativeTop - listScrollY, metrics.frameTop)
                    val maxVisibleBottom = min(metrics.maxNativeBottom - listScrollY, metrics.frameBottom)
                    val belowVisibleList = ownScrollY <= 2 && ev.y > maxVisibleBottom
                    val aboveVisibleList = ownScrollY <= 2 && ev.y < minVisibleTop - hitSlop
                    val aboveFrameOverflow = listScrollY > 0.5f &&
                        ev.y < metrics.frameTop &&
                        isPointInsideHiddenOverflowRow(nssl, ev.y, metrics.frameTop, metrics.frameBottom)
                    val belowFrameOverflow = ev.y > metrics.frameBottom &&
                        isPointInsideHiddenOverflowRow(nssl, ev.y, metrics.frameTop, metrics.frameBottom)
                    if ((belowVisibleList || aboveVisibleList || aboveFrameOverflow || belowFrameOverflow) &&
                        !isPointInsideExcludedRow(nssl, ev.x, ev.y)
                    ) {
                        nssl.parent?.requestDisallowInterceptTouchEvent(false)
                        return HANDLE_REJECT
                    }
                }
                if (ownScrollY <= 2 &&
                    metrics != null &&
                    isPointInsideVisibleExpandedList(metrics, ev.y, hitSlop)
                ) {
                    stopListFling(nssl)
                    touchMode = TOUCH_LIST_PENDING
                    activePointerId = ev.getPointerId(0)
                    downX = ev.x
                    downY = ev.y
                    lastMoveY = ev.y
                    val vt = VelocityTracker.obtain()
                    vt.addMovement(ev)
                    velocityTracker = vt
                    nssl.parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            return HANDLE_PASS
        }

        if (interceptedSwipe && touchMode != TOUCH_LIST_SCROLL) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                resetTouchTracking()
            }
            return HANDLE_CONSUMED
        }

        if (touchMode == TOUCH_NONE) return HANDLE_PASS

        if (touchMode == TOUCH_LIST_PENDING || touchMode == TOUCH_LIST_SCROLL) {
            velocityTracker?.addMovement(ev)
        }

        when (action) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (touchMode != TOUCH_LIST_SCROLL) {
                    nssl.parent?.requestDisallowInterceptTouchEvent(false)
                    resetTouchTracking()
                }
                return HANDLE_PASS
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (touchMode == TOUCH_LIST_SCROLL) {
                    val actionIdx = ev.actionIndex
                    if (ev.getPointerId(actionIdx) == activePointerId) {
                        val newIdx = if (actionIdx == 0) 1 else 0
                        if (newIdx < ev.pointerCount) {
                            activePointerId = ev.getPointerId(newIdx)
                            lastMoveY = ev.getY(newIdx)
                            downX = ev.getX(newIdx)
                            downY = lastMoveY
                        }
                    }
                    return HANDLE_CONSUMED
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val ptrIdx = ev.findPointerIndex(activePointerId)
                if (ptrIdx < 0) {
                    nssl.parent?.requestDisallowInterceptTouchEvent(false)
                    resetTouchTracking()
                    return HANDLE_PASS
                }
                val curX = ev.getX(ptrIdx)
                val curY = ev.getY(ptrIdx)
                val dx = curX - downX
                val dy = curY - downY
                val stepDy = curY - lastMoveY
                val density = nssl.resources.displayMetrics.density
                val touchSlop = ViewConfiguration.get(nssl.context).scaledTouchSlop.toFloat()
                val swipeThreshold = max(touchSlop * 1.5f, SWIPE_TOGGLE_THRESHOLD_DP * density)

                if (touchMode != TOUCH_LIST_SCROLL && abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                    // Horizontal swipe (dismiss / guts): release parent and stop tracking.
                    nssl.parent?.requestDisallowInterceptTouchEvent(false)
                    resetTouchTracking()
                    return HANDLE_PASS
                }

                if (touchMode == TOUCH_WAIT_EXPAND) {
                    if (dy > touchSlop && abs(dy) > abs(dx)) {
                        // Swiping down while already stacked: allow parent shade/QS handling.
                        nssl.parent?.requestDisallowInterceptTouchEvent(false)
                        resetTouchTracking()
                        return HANDLE_PASS
                    }
                    if (dy < -swipeThreshold && abs(dy) > abs(dx) * 1.2f) {
                        interceptedSwipe = true
                        touchMode = TOUCH_NONE
                        dispatchSyntheticCancel(nssl, ev)
                        setStackUserExpanded(nssl, expanded = true)
                        return HANDLE_CONSUMED
                    }
                    lastMoveY = curY
                } else if (touchMode == TOUCH_LIST_PENDING) {
                    if (abs(dy) > touchSlop && abs(dy) >= abs(dx)) {
                        val metrics = computeExpandedListMetrics(nssl)
                        val scrollRange = metrics?.scrollRange ?: 0f
                        if (dy < 0f) {
                            // Finger moving up -> scroll list down if more items extend below frameBottom.
                            if (metrics != null && scrollRange > 1f && listScrollY < scrollRange - 0.5f) {
                                touchMode = TOUCH_LIST_SCROLL
                                interceptedSwipe = true
                                dispatchSyntheticCancel(nssl, ev)
                                nssl.parent?.requestDisallowInterceptTouchEvent(true)
                                val initialDelta = -(dy + touchSlop)
                                lastMoveY = curY
                                applyExpandedListScrollDelta(nssl, metrics, initialDelta)
                                return HANDLE_CONSUMED
                            }
                            // Nothing left to scroll below: hand off to parent for unlock/bouncer.
                            nssl.parent?.requestDisallowInterceptTouchEvent(false)
                            resetTouchTracking()
                            return HANDLE_PASS
                        } else {
                            // Finger moving down -> scroll list back up if scrolled down, else collapse to stack.
                            if (metrics != null && listScrollY > 2f) {
                                touchMode = TOUCH_LIST_SCROLL
                                interceptedSwipe = true
                                dispatchSyntheticCancel(nssl, ev)
                                nssl.parent?.requestDisallowInterceptTouchEvent(true)
                                val initialDelta = -(dy - touchSlop)
                                lastMoveY = curY
                                applyExpandedListScrollDelta(nssl, metrics, initialDelta)
                                return HANDLE_CONSUMED
                            }
                            if (dy > swipeThreshold && abs(dy) > abs(dx) * 1.2f && readOwnScrollY(nssl) <= 2) {
                                if (isRowActivelyExpandingAt(nssl, downX, downY)) {
                                    nssl.parent?.requestDisallowInterceptTouchEvent(false)
                                    resetTouchTracking()
                                    return HANDLE_PASS
                                }
                                interceptedSwipe = true
                                touchMode = TOUCH_NONE
                                dispatchSyntheticCancel(nssl, ev)
                                setStackUserExpanded(nssl, expanded = false)
                                return HANDLE_CONSUMED
                            }
                        }
                    }
                    lastMoveY = curY
                } else if (touchMode == TOUCH_LIST_SCROLL) {
                    lastMoveY = curY
                    nssl.parent?.requestDisallowInterceptTouchEvent(true)
                    val metrics = computeExpandedListMetrics(nssl)
                    if (metrics != null) {
                        applyExpandedListScrollDelta(nssl, metrics, -stepDy)
                    }
                    return HANDLE_CONSUMED
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasListScroll = touchMode == TOUCH_LIST_SCROLL
                if (wasListScroll && action == MotionEvent.ACTION_UP) {
                    startListFlingIfNeeded(nssl)
                }
                nssl.parent?.requestDisallowInterceptTouchEvent(false)
                resetTouchTracking()
                return if (wasListScroll) HANDLE_CONSUMED else HANDLE_PASS
            }
        }
        return HANDLE_PASS
    }

    private fun dispatchSyntheticCancel(nssl: ViewGroup, source: MotionEvent) {
        val cancel = MotionEvent.obtain(
            source.downTime,
            SystemClock.uptimeMillis(),
            MotionEvent.ACTION_CANCEL,
            source.x,
            source.y,
            0,
        )
        forwardingSyntheticCancel = true
        try {
            nssl.dispatchTouchEvent(cancel)
        } finally {
            forwardingSyntheticCancel = false
            cancel.recycle()
        }
    }

    private fun resetTouchTracking() {
        touchMode = TOUCH_NONE
        activePointerId = MotionEvent.INVALID_POINTER_ID
        interceptedSwipe = false
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun stopListFling(nssl: ViewGroup?) {
        listScroller?.let { if (!it.isFinished) it.abortAnimation() }
        if (listFlingActive) {
            listFlingActive = false
            nssl?.removeCallbacks(listFlingRunnable)
        }
    }

    private fun startListFlingIfNeeded(nssl: ViewGroup) {
        val vt = velocityTracker ?: return
        val metrics = computeExpandedListMetrics(nssl) ?: return
        val maxScroll = metrics.scrollRange
        if (maxScroll <= 1f) return
        val viewCfg = ViewConfiguration.get(nssl.context)
        vt.computeCurrentVelocity(1000, viewCfg.scaledMaximumFlingVelocity.toFloat())
        val yVel = vt.getYVelocity(activePointerId)
        if (abs(yVel) < viewCfg.scaledMinimumFlingVelocity) return

        val scroller = listScroller ?: OverScroller(nssl.context).also { listScroller = it }
        scroller.abortAnimation()
        scroller.fling(
            0,
            listScrollY.toInt(),
            0,
            (-yVel).toInt(),
            0,
            0,
            0,
            maxScroll.toInt(),
        )
        listFlingActive = true
        nssl.removeCallbacks(listFlingRunnable)
        nssl.postOnAnimation(listFlingRunnable)
    }

    private fun applyExpandedListScrollDelta(
        nssl: ViewGroup,
        metrics: ExpandedListMetrics,
        deltaY: Float,
    ) {
        val next = (listScrollY + deltaY).coerceIn(0f, metrics.scrollRange)
        if (abs(next - listScrollY) <= 0.1f && listScrolledRows.isNotEmpty()) return
        listScrollY = next
        applyExpandedListScrollToRows(metrics)
        nssl.invalidate()
    }

    private fun cancelStackTransition(resetToCollapsed: Boolean) {
        val wasActive = stackTransitionActive
        stackTransitionAnimator?.cancel()
        stackTransitionAnimator = null
        stackTransitionActive = false
        if (resetToCollapsed) {
            stackTransitionProgress = 0f
            transitionTargetExpanded = false
        }
        if (wasActive) {
            onGroupTransitionEnd?.invoke(!resetToCollapsed && stackUserExpanded)
        }
    }

    private fun startStackTransition(nssl: ViewGroup, expand: Boolean, finalStackedTop: Int?) {
        stopListFling(nssl)
        if (expand) {
            listScrollY = 0f
            collapseStartScrollY = 0f
        } else {
            collapseStartScrollY = listScrollY
        }
        val startProgress = stackTransitionProgress.coerceIn(0f, 1f)
        val targetProgress = if (expand) 1f else 0f
        transitionTargetExpanded = expand
        stackTransitionAnimator?.cancel()

        onGroupTransitionStart?.invoke(expand, finalStackedTop)

        if (abs(targetProgress - startProgress) < 0.01f) {
            stackTransitionProgress = targetProgress
            stackTransitionActive = false
            if (expand) {
                hasStackedHitBounds = false
                updateStackedTopOnScreen(nssl, null)
                restoreStackStyleRows(deferInvalidate = false)
                nssl.requestLayout()
            } else {
                listScrollY = 0f
                collapseStartScrollY = 0f
                restoreListScrollRows()
                applyOrRestore(nssl, inDraw = false)
            }
            onGroupTransitionTick?.invoke(targetProgress)
            onGroupTransitionEnd?.invoke(expand)
            nssl.invalidate()
            return
        }

        val scaledDuration = (GROUP_TRANSITION_DURATION_MS * abs(targetProgress - startProgress))
            .toLong()
            .coerceIn(120L, GROUP_TRANSITION_DURATION_MS)
        stackTransitionActive = true

        val anim = ValueAnimator.ofFloat(startProgress, targetProgress).apply {
            duration = scaledDuration
            interpolator = createGroupInterpolator()
            addUpdateListener { va ->
                val value = va.animatedValue as Float
                stackTransitionProgress = value
                if (nssl.isAttachedToWindow) {
                    applyOrRestore(nssl, inDraw = false)
                    onGroupTransitionTick?.invoke(value)
                    nssl.invalidate()
                }
            }
            addListener(
                object : AnimatorListenerAdapter() {
                    private var canceled = false
                    override fun onAnimationCancel(animation: Animator) {
                        canceled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (stackTransitionAnimator === animation) {
                            stackTransitionAnimator = null
                        }
                        if (canceled) return
                        stackTransitionActive = false
                        stackTransitionProgress = targetProgress
                        if (nssl.isAttachedToWindow) {
                            if (expand) {
                                hasStackedHitBounds = false
                                updateStackedTopOnScreen(nssl, null)
                                restoreStackStyleRows(deferInvalidate = false)
                                nssl.requestLayout()
                            } else {
                                listScrollY = 0f
                                collapseStartScrollY = 0f
                                restoreListScrollRows()
                                applyOrRestore(nssl, inDraw = false)
                            }
                            onGroupTransitionEnd?.invoke(expand)
                            nssl.invalidate()
                        } else {
                            if (!expand) {
                                listScrollY = 0f
                                collapseStartScrollY = 0f
                                listScrolledRows.clear()
                            }
                            onGroupTransitionEnd?.invoke(expand)
                        }
                    }
                },
            )
        }
        stackTransitionAnimator = anim
        anim.start()
    }

    private fun computeFinalStackedTopOnScreen(nssl: ViewGroup): Int? {
        val rowCls = rowClassRef ?: return lastStackedTopOnScreen
        val nf = nsslFields
        val shelf = runCatching { nf?.shelf?.get(nssl) as? View }.getOrNull()
        val rows = ArrayList<View>(4)
        for (i in 0 until nssl.childCount) {
            val child = nssl.getChildAt(i)
            if (child === shelf) continue
            if (child.visibility != View.VISIBLE || child.height <= 0) continue
            if (!rowCls.isInstance(child)) continue
            if (isExcludedRow(child)) continue
            rows.add(child)
        }
        if (rows.isEmpty()) return null
        val density = nssl.resources.displayMetrics.density
        val stackBottomY = nssl.height.toFloat() - BOTTOM_MARGIN_DP * density
        if (stackBottomY <= 0f) return lastStackedTopOnScreen
        val card0H = readRowHeight(rows[0]).takeIf { it > 0f } ?: return lastStackedTopOnScreen
        val card0Top = stackBottomY - card0H
        var minTop = card0Top
        var prevTop = card0Top
        if (rows.size >= 2) {
            val h1 = readRowHeight(rows[1])
            if (h1 > 0f) {
                val bottom1 = stackBottomY + CARD_1_OFFSET_DP * density
                val tuck1 = min(TOP_TUCK_CARD1_DP * density, card0H * 0.15f)
                val maxVis1 = ((bottom1 - (card0Top + tuck1)) / CARD_1_SCALE).coerceAtLeast(1f)
                val eff1 = min(h1, maxVis1).coerceAtLeast(1f)
                val visTop1 = bottom1 - eff1 * CARD_1_SCALE
                prevTop = visTop1
                minTop = min(minTop, visTop1)
            }
        }
        if (rows.size >= 3) {
            val h2 = readRowHeight(rows[2])
            if (h2 > 0f) {
                val bottom2 = stackBottomY + CARD_2_OFFSET_DP * density
                val tuckCard0 = min(TOP_TUCK_CARD2_DP * density, card0H * 0.22f)
                val tuckStep = min(TOP_TUCK_STEP_DP * density, card0H * 0.10f)
                val hardFloorTop = card0Top + min(2f * density, card0H * 0.05f)
                val desiredTop = max(card0Top + tuckCard0, prevTop + tuckStep)
                    .coerceAtMost(
                        max(
                            hardFloorTop,
                            bottom2 - min(h2 * CARD_2_SCALE, max(card0H * 0.5f, 24f * density)),
                        ),
                    )
                val maxVis2 = ((bottom2 - desiredTop) / CARD_2_SCALE).coerceAtLeast(1f)
                val eff2 = min(h2, maxVis2).coerceAtLeast(1f)
                val visTop2 = bottom2 - eff2 * CARD_2_SCALE
                minTop = min(minTop, visTop2)
            }
        }
        nssl.getLocationOnScreen(nsslScreenLoc)
        return nsslScreenLoc[1] + minTop.toInt()
    }

    private fun setStackUserExpanded(nssl: ViewGroup, expanded: Boolean) {
        if (stackUserExpanded == expanded && !stackTransitionActive) return
        stackUserExpanded = expanded
        val finalStackedTop = if (!expanded) {
            computeFinalStackedTopOnScreen(nssl)?.also { lastStackedTopOnScreen = it }
        } else {
            lastStackedTopOnScreen
        }
        // Record reported state so notifyStateIfChanged doesn't trigger a competing animation.
        lastReportedExpanded = expanded
        lastReportedShadeOrQs = false
        startStackTransition(nssl, expanded, finalStackedTop)
    }

    private fun isPinnedHeadsUpRow(row: View): Boolean {
        val rf = rowFields ?: return false
        val pinned = runCatching { rf.isPinned?.getBoolean(row) == true }.getOrDefault(false)
        val headsUp = runCatching { rf.isHeadsUp?.getBoolean(row) == true }.getOrDefault(false)
        return pinned && headsUp
    }

    private fun resolveListFrameTop(nssl: ViewGroup, fallbackTop: Float): Float {
        val topPad = readNsslTopPadding(nssl)
        var frameTop = when {
            !restingListTopY.isNaN() -> restingListTopY
            topPad > 0 -> topPad.toFloat()
            else -> fallbackTop
        }
        if (nssl.getClipBounds(scratchClipRect) && scratchClipRect.top > 0) {
            frameTop = max(frameTop, scratchClipRect.top.toFloat())
        }
        return frameTop
    }

    private fun resolveListFrameBottom(nssl: ViewGroup): Float {
        val viewH = nssl.height
        val density = nssl.resources.displayMetrics.density
        val bottomMarginPx = max(readNsslBottomMargin(nssl).toFloat(), nssl.paddingBottom.toFloat())
        val maxLayoutH = readNsslMaxLayoutHeight(nssl)
        var frameBottom = if (maxLayoutH in 1 until viewH) {
            if (bottomMarginPx > 0f) {
                min(maxLayoutH.toFloat(), viewH.toFloat() - bottomMarginPx)
            } else {
                maxLayoutH.toFloat()
            }
        } else {
            val effectiveBottomInset = if (bottomMarginPx > 0f) bottomMarginPx else LIST_BOTTOM_MARGIN_DP * density
            viewH.toFloat() - effectiveBottomInset
        }
        if (nssl.getClipBounds(scratchClipRect) && scratchClipRect.bottom < viewH) {
            frameBottom = min(frameBottom, scratchClipRect.bottom.toFloat())
        }
        return frameBottom
    }

    private fun computeExpandedListMetrics(nssl: ViewGroup): ExpandedListMetrics? {
        val rowCls = rowClassRef ?: return null
        val shelf = runCatching { nsslFields?.shelf?.get(nssl) as? View }.getOrNull()
        val gapPx = readNsslPaddingBetweenElements(nssl)
        val rows = ArrayList<View>(12)
        var minNativeTop = Float.MAX_VALUE
        var maxNativeBottom = -Float.MAX_VALUE
        var prevBottom = Float.NaN
        for (i in 0 until nssl.childCount) {
            val child = nssl.getChildAt(i)
            if (child === shelf || child.visibility != View.VISIBLE || child.height <= 0) continue
            if (!rowCls.isInstance(child)) continue
            if (isPinnedHeadsUpRow(child)) continue
            val h = readUnclippedRowHeight(child)
            if (h <= 0f) continue
            val appliedShift = listScrolledRows[child] ?: 0f
            val baseTransY = nativeTranslationY[child] ?: (child.translationY + appliedShift)
            var top = child.top.toFloat() + baseTransY
            if (!prevBottom.isNaN() && top < prevBottom + gapPx - 1f && !isExcludedRow(child)) {
                top = prevBottom + gapPx
                nativeTranslationY[child] = top - child.top.toFloat()
            }
            val bottom = top + h
            if (top < minNativeTop) minNativeTop = top
            if (bottom > maxNativeBottom) maxNativeBottom = bottom
            prevBottom = bottom
            rows.add(child)
        }
        if (rows.isEmpty() || minNativeTop == Float.MAX_VALUE) return null

        val ownScrollY = readOwnScrollY(nssl)
        if (ownScrollY <= 2 && listScrollY <= 0.5f && stackUserExpanded && !stackTransitionActive) {
            restingListTopY = minNativeTop
        }
        val frameTop = resolveListFrameTop(nssl, minNativeTop)
        val frameBottom = resolveListFrameBottom(nssl)
        val scrollRange = max(0f, maxNativeBottom - frameBottom)
        return ExpandedListMetrics(
            rows = rows,
            minNativeTop = minNativeTop,
            maxNativeBottom = maxNativeBottom,
            frameTop = frameTop,
            frameBottom = frameBottom,
            scrollRange = scrollRange,
        )
    }

    private fun isPointInsideVisibleExpandedList(
        metrics: ExpandedListMetrics,
        y: Float,
        slopPx: Float,
    ): Boolean {
        val minVisibleTop = max(metrics.minNativeTop - listScrollY, metrics.frameTop)
        val maxVisibleBottom = min(metrics.maxNativeBottom - listScrollY, metrics.frameBottom)
        if (maxVisibleBottom <= minVisibleTop) return false
        return y >= minVisibleTop - slopPx && y <= maxVisibleBottom
    }

    private fun isPointInsideExcludedRow(nssl: ViewGroup, x: Float, y: Float): Boolean {
        val rowCls = rowClassRef ?: return false
        val shelf = runCatching { nsslFields?.shelf?.get(nssl) as? View }.getOrNull()
        for (i in 0 until nssl.childCount) {
            val child = nssl.getChildAt(i)
            if (child === shelf || child.visibility != View.VISIBLE || child.height <= 0) continue
            if (!rowCls.isInstance(child) || !isExcludedRow(child)) continue
            val h = readRowHeight(child)
            if (h <= 0f) continue
            val top = child.y
            val bottom = top + h
            if (y in top..bottom && x in child.x..(child.x + child.width)) {
                return true
            }
        }
        return false
    }

    private fun isRowActivelyExpandingAt(nssl: ViewGroup, x: Float, y: Float): Boolean {
        val rowCls = rowClassRef ?: return false
        val rf = rowFields ?: return false
        val shelf = runCatching { nsslFields?.shelf?.get(nssl) as? View }.getOrNull()
        for (i in 0 until nssl.childCount) {
            val child = nssl.getChildAt(i)
            if (child === shelf || child.visibility != View.VISIBLE || child.height <= 0) continue
            if (!rowCls.isInstance(child)) continue
            val h = readRowHeight(child)
            if (h <= 0f) continue
            val top = child.y
            val bottom = top + h
            if (y in top..bottom && x in child.x..(child.x + child.width)) {
                val userLocked = runCatching { rf.userLocked?.getBoolean(child) == true }.getOrDefault(false)
                if (userLocked || callBoolSafe(child, "isExpandAnimationRunning")) {
                    return true
                }
            }
        }
        return false
    }

    private fun isPointInsideHiddenOverflowRow(
        nssl: ViewGroup,
        y: Float,
        frameTop: Float,
        frameBottom: Float,
    ): Boolean {
        val rowCls = rowClassRef ?: return false
        val shelf = runCatching { nsslFields?.shelf?.get(nssl) as? View }.getOrNull()
        for (i in 0 until nssl.childCount) {
            val child = nssl.getChildAt(i)
            if (child === shelf || child.visibility != View.VISIBLE || child.height <= 0) continue
            if (!rowCls.isInstance(child) || isPinnedHeadsUpRow(child)) continue
            val h = readRowHeight(child)
            if (h <= 0f) continue
            val top = child.y
            val bottom = top + h
            if (y in top..bottom && (y < frameTop || y > frameBottom)) {
                return true
            }
        }
        return false
    }

    private fun applyExpandedListScrollToRows(metrics: ExpandedListMetrics) {
        val scrollY = listScrollY.coerceIn(0f, metrics.scrollRange)
        listScrollY = scrollY
        if (listScrolledRows.isNotEmpty()) {
            val activeSet = metrics.rows.toHashSet()
            listScrolledRows.entries.toList().forEach { (oldRow, _) ->
                if (!activeSet.contains(oldRow)) {
                    val baseTransY = nativeTranslationY[oldRow]
                    if (baseTransY != null && abs(oldRow.translationY - baseTransY) > 0.25f) {
                        oldRow.translationY = baseTransY
                    }
                    listScrolledRows.remove(oldRow)
                }
            }
        }
        for (row in metrics.rows) {
            val baseTransY = nativeTranslationY[row] ?: (row.translationY + (listScrolledRows[row] ?: 0f))
            val targetTransY = baseTransY - scrollY
            if (abs(row.translationY - targetTransY) > 0.25f) {
                row.translationY = targetTransY
            }
            if (scrollY > 0.25f) {
                listScrolledRows[row] = scrollY
            } else {
                listScrolledRows.remove(row)
            }
        }
    }

    private fun applyOrRestore(nssl: ViewGroup, inDraw: Boolean = false) {
        val shadeOrQs = isShadeOrQsExpanded(nssl)
        val keyguardActive = isKeyguardUnexpandedNotDozing(nssl)
        if (!enabled || !keyguardActive) {
            val wasExpanded = stackUserExpanded
            val wasTransitionActive = stackTransitionActive
            if (!inDraw) {
                stopListFling(nssl)
                cancelStackTransition(resetToCollapsed = true)
            } else {
                listFlingActive = false
                stackTransitionActive = false
                stackTransitionProgress = 0f
                transitionTargetExpanded = false
            }
            listScrollY = 0f
            collapseStartScrollY = 0f
            hasStackedHitBounds = false
            updateStackedTopOnScreen(nssl, null)
            if (wasExpanded) {
                stackUserExpanded = false
                if (!wasTransitionActive || inDraw) {
                    if (inDraw) {
                        mainHandler.post { onGroupTransitionEnd?.invoke(false) }
                    } else {
                        onGroupTransitionEnd?.invoke(false)
                    }
                }
            }
            notifyStateIfChanged(shadeOrQs = shadeOrQs, defer = inDraw)
            restoreAll(deferInvalidate = inDraw)
            if (!enabled) {
                refreshBarFollow(nssl, inDraw = inDraw)
            } else {
                restoreBarFollowAll(nssl, deferLayout = inDraw)
            }
            return
        }
        restoreBarFollowAll(nssl, deferLayout = inDraw)

        if (stackUserExpanded && !stackTransitionActive) {
            stackTransitionProgress = 1f
            hasStackedHitBounds = false
            updateStackedTopOnScreen(nssl, null)
            notifyStateIfChanged(shadeOrQs = false, defer = inDraw)
            restoreStackStyleRows(deferInvalidate = inDraw)
            unclipExpandedRows(nssl, inDraw = inDraw)
            val metrics = computeExpandedListMetrics(nssl)
            if (metrics != null) {
                listScrollY = listScrollY.coerceIn(0f, metrics.scrollRange)
                applyExpandedListScrollToRows(metrics)
            } else {
                listScrollY = 0f
                restoreListScrollRows()
            }
            return
        }

        // Stacked mode only stacks when user hasn't scrolled into list.
        if (readOwnScrollY(nssl) > 2) {
            if (!inDraw) {
                stopListFling(nssl)
                cancelStackTransition(resetToCollapsed = false)
            } else {
                listFlingActive = false
                stackTransitionActive = false
            }
            listScrollY = 0f
            collapseStartScrollY = 0f
            stackTransitionProgress = 1f
            hasStackedHitBounds = false
            updateStackedTopOnScreen(nssl, null)
            notifyStateIfChanged(shadeOrQs = false, defer = inDraw)
            restoreAll(deferInvalidate = inDraw)
            return
        }

        val rowCls = rowClassRef ?: return
        val nf = nsslFields
        val shelf = runCatching { nf?.shelf?.get(nssl) as? View }.getOrNull()

        val rows = ArrayList<View>(8)
        for (i in 0 until nssl.childCount) {
            val child = nssl.getChildAt(i)
            if (child === shelf) continue
            if (child.visibility != View.VISIBLE || child.height <= 0) continue
            if (!rowCls.isInstance(child)) continue
            if (isExcludedRow(child)) continue
            rows.add(child)
        }

        if (rows.isEmpty()) {
            hasStackedHitBounds = false
            updateStackedTopOnScreen(nssl, null)
            if (stackUserExpanded) {
                stackUserExpanded = false
            }
            notifyStateIfChanged(shadeOrQs = false, defer = inDraw)
            restoreAll(deferInvalidate = inDraw)
            return
        }

        notifyStateIfChanged(shadeOrQs = false, defer = inDraw)

        val density = nssl.resources.displayMetrics.density
        val stackBottomY = nssl.height.toFloat() - BOTTOM_MARGIN_DP * density
        if (stackBottomY <= 0f) return

        // Restore any previously stacked rows no longer in the active list.
        if (stackedRows.isNotEmpty()) {
            val activeSet = rows.toHashSet()
            stackedRows.entries.toList().forEach { (oldRow, saved) ->
                if (!activeSet.contains(oldRow)) {
                    restoreRow(oldRow, saved, deferInvalidate = inDraw)
                    stackedRows.remove(oldRow)
                }
            }
        }

        // Initialize any newly arrived rows cleanly
        rows.forEach { row ->
            if (!nativeTranslationY.containsKey(row)) {
                nativeTranslationY[row] = row.translationY
            }
        }

        val t = if (stackTransitionActive) stackTransitionProgress.coerceIn(0f, 1f) else 0f
        val isAnimating = stackTransitionActive && t > 0.001f

        var minVisualTop = Float.MAX_VALUE
        var maxVisualBottom = -Float.MAX_VALUE
        val card0H = rows.firstOrNull()?.let { readRowHeight(it) }?.takeIf { it > 0f } ?: 0f
        val card0Top = stackBottomY - card0H
        var prevVisualTop = card0Top

        for (index in rows.indices) {
            val row = rows[index]
            val rowH = readRowHeight(row)
            if (rowH <= 0f) continue

            val saved = stackedRows[row] ?: SavedRowStyle(
                translationY = nativeTranslationY[row] ?: row.translationY,
                elevation = row.elevation,
                translationZ = row.translationZ,
                ambientShadowColor = row.outlineAmbientShadowColor,
                spotShadowColor = row.outlineSpotShadowColor,
            ).also { stackedRows[row] = it }

            val baseNativeY = (row.top.toFloat() + (nativeTranslationY[row] ?: saved.translationY))
            val nativeY = if (!transitionTargetExpanded && collapseStartScrollY > 0.5f) {
                baseNativeY - collapseStartScrollY
            } else {
                baseNativeY
            }

            val halfW = row.width * 0.5f
            if (row.pivotX != halfW) row.pivotX = halfW
            if (isAnimating) {
                val targetElev = saved.elevation * t
                if (abs(row.elevation - targetElev) > 0.05f) row.elevation = targetElev
            } else {
                if (row.elevation != 0f) row.elevation = 0f
                if (row.outlineAmbientShadowColor != Color.TRANSPARENT) {
                    row.outlineAmbientShadowColor = Color.TRANSPARENT
                }
                if (row.outlineSpotShadowColor != Color.TRANSPARENT) {
                    row.outlineSpotShadowColor = Color.TRANSPARENT
                }
                clearFakeShadow(row)
            }

            when (index) {
                0 -> {
                    restoreOccludedStyle(row, deferInvalidate = inDraw)
                    val stackedY = stackBottomY - rowH
                    val y = if (isAnimating) lerp(stackedY, nativeY, t) else stackedY
                    val z = if (isAnimating) lerp(Z_ORDER_CARD_0, saved.translationZ, t) else Z_ORDER_CARD_0
                    val targetPivotY = if (isAnimating) lerp(rowH, rowH * 0.5f, t) else rowH
                    if (abs(row.pivotY - targetPivotY) > 0.25f) row.pivotY = targetPivotY
                    if (abs(row.y - y) > 0.25f) row.y = y
                    if (row.scaleX != 1f) row.scaleX = 1f
                    if (row.scaleY != 1f) row.scaleY = 1f
                    if (row.alpha != 1f) row.alpha = 1f
                    if (abs(row.translationZ - z) > 0.002f) row.translationZ = z
                    prevVisualTop = y
                    minVisualTop = min(minVisualTop, y)
                    maxVisualBottom = max(maxVisualBottom, y + rowH)
                }
                1 -> {
                    val bottom = stackBottomY + CARD_1_OFFSET_DP * density
                    val tuck1 = min(TOP_TUCK_CARD1_DP * density, card0H * 0.15f)
                    val maxVisualH = ((bottom - (card0Top + tuck1)) / CARD_1_SCALE).coerceAtLeast(1f)
                    val effectiveH = min(rowH, maxVisualH).coerceAtLeast(1f)

                    if (isAnimating && t > 0.08f) {
                        restoreOccludedStyle(row, deferInvalidate = inDraw)
                    } else {
                        applyOccludedStyle(row, effectiveH.toInt().coerceAtLeast(1), deferInvalidate = inDraw)
                    }
                    val stackedY = bottom - effectiveH
                    val y = if (isAnimating) lerp(stackedY, nativeY, t) else stackedY
                    val scale = if (isAnimating) lerp(CARD_1_SCALE, 1f, t) else CARD_1_SCALE
                    val alpha = if (isAnimating) lerp(CARD_1_ALPHA, 1f, t) else CARD_1_ALPHA
                    val z = if (isAnimating) lerp(Z_ORDER_CARD_1, saved.translationZ, t) else Z_ORDER_CARD_1
                    val targetPivotY = if (isAnimating) lerp(effectiveH, rowH * 0.5f, t) else effectiveH
                    if (abs(row.pivotY - targetPivotY) > 0.25f) row.pivotY = targetPivotY
                    if (abs(row.y - y) > 0.25f) row.y = y
                    if (abs(row.scaleX - scale) > 0.002f) row.scaleX = scale
                    if (abs(row.scaleY - scale) > 0.002f) row.scaleY = scale
                    if (abs(row.alpha - alpha) > 0.002f) row.alpha = alpha
                    if (abs(row.translationZ - z) > 0.002f) row.translationZ = z
                    val visualTop = if (isAnimating) y else bottom - effectiveH * CARD_1_SCALE
                    prevVisualTop = visualTop
                    minVisualTop = min(minVisualTop, visualTop)
                    maxVisualBottom = max(maxVisualBottom, if (isAnimating) y + rowH * scale else bottom)
                }
                2 -> {
                    val bottom = stackBottomY + CARD_2_OFFSET_DP * density
                    val tuckCard0 = min(TOP_TUCK_CARD2_DP * density, card0H * 0.22f)
                    val tuckStep = min(TOP_TUCK_STEP_DP * density, card0H * 0.10f)
                    val hardFloorTop = card0Top + min(2f * density, card0H * 0.05f)
                    val desiredTop = max(card0Top + tuckCard0, prevVisualTop + tuckStep)
                        .coerceAtMost(
                            max(
                                hardFloorTop,
                                bottom - min(rowH * CARD_2_SCALE, max(card0H * 0.5f, 24f * density)),
                            ),
                        )
                    val maxVisualH = ((bottom - desiredTop) / CARD_2_SCALE).coerceAtLeast(1f)
                    val effectiveH = min(rowH, maxVisualH).coerceAtLeast(1f)

                    if (isAnimating && t > 0.08f) {
                        restoreOccludedStyle(row, deferInvalidate = inDraw)
                    } else {
                        applyOccludedStyle(row, effectiveH.toInt().coerceAtLeast(1), deferInvalidate = inDraw)
                    }
                    val stackedY = bottom - effectiveH
                    val y = if (isAnimating) lerp(stackedY, nativeY, t) else stackedY
                    val scale = if (isAnimating) lerp(CARD_2_SCALE, 1f, t) else CARD_2_SCALE
                    val alpha = if (isAnimating) lerp(CARD_2_ALPHA, 1f, t) else CARD_2_ALPHA
                    val z = if (isAnimating) lerp(Z_ORDER_CARD_2, saved.translationZ, t) else Z_ORDER_CARD_2
                    val targetPivotY = if (isAnimating) lerp(effectiveH, rowH * 0.5f, t) else effectiveH
                    if (abs(row.pivotY - targetPivotY) > 0.25f) row.pivotY = targetPivotY
                    if (abs(row.y - y) > 0.25f) row.y = y
                    if (abs(row.scaleX - scale) > 0.002f) row.scaleX = scale
                    if (abs(row.scaleY - scale) > 0.002f) row.scaleY = scale
                    if (abs(row.alpha - alpha) > 0.002f) row.alpha = alpha
                    if (abs(row.translationZ - z) > 0.002f) row.translationZ = z
                    val visualTop = if (isAnimating) y else bottom - effectiveH * CARD_2_SCALE
                    minVisualTop = min(minVisualTop, visualTop)
                    maxVisualBottom = max(maxVisualBottom, if (isAnimating) y + rowH * scale else bottom)
                }
                else -> {
                    val bottom = stackBottomY + CARD_2_OFFSET_DP * density
                    val tuckCard0 = min(TOP_TUCK_CARD2_DP * density, card0H * 0.22f)
                    val maxVisualH = ((bottom - (card0Top + tuckCard0)) / CARD_REST_SCALE).coerceAtLeast(1f)
                    val effectiveH = min(rowH, maxVisualH).coerceAtLeast(1f)

                    if (isAnimating && t > 0.08f) {
                        restoreOccludedStyle(row, deferInvalidate = inDraw)
                    } else {
                        applyOccludedStyle(row, effectiveH.toInt().coerceAtLeast(1), deferInvalidate = inDraw)
                    }
                    val stackedY = bottom - effectiveH
                    val y = if (isAnimating) lerp(stackedY, nativeY, t) else stackedY
                    val scale = if (isAnimating) lerp(CARD_REST_SCALE, 1f, t) else CARD_REST_SCALE
                    val alpha = if (isAnimating) t else 0f
                    val z = if (isAnimating) lerp(0f, saved.translationZ, t) else 0f
                    val targetPivotY = if (isAnimating) lerp(effectiveH, rowH * 0.5f, t) else effectiveH
                    if (abs(row.pivotY - targetPivotY) > 0.25f) row.pivotY = targetPivotY
                    if (abs(row.y - y) > 0.25f) row.y = y
                    if (abs(row.scaleX - scale) > 0.002f) row.scaleX = scale
                    if (abs(row.scaleY - scale) > 0.002f) row.scaleY = scale
                    if (abs(row.alpha - alpha) > 0.002f) row.alpha = alpha
                    if (abs(row.translationZ - z) > 0.002f) row.translationZ = z
                }
            }
        }

        if (minVisualTop != Float.MAX_VALUE) {
            hasStackedHitBounds = true
            stackedHitTop = minVisualTop
            stackedHitBottom = maxVisualBottom
            nssl.getLocationOnScreen(nsslScreenLoc)
            updateStackedTopOnScreen(nssl, nsslScreenLoc[1] + minVisualTop.toInt())
        } else {
            hasStackedHitBounds = false
            updateStackedTopOnScreen(nssl, null)
        }

        if (shelf != null) {
            val shelfAlpha = if (isAnimating) t else 0f
            if (abs(shelf.alpha - shelfAlpha) > 0.005f) {
                shelf.alpha = shelfAlpha
            }
            if (shelfAlpha < 0.99f) {
                hiddenShelves[shelf] = Unit
            } else {
                hiddenShelves.remove(shelf)
            }
        }
    }

    private fun lerp(start: Float, end: Float, fraction: Float): Float {
        return start + (end - start) * fraction
    }

    private fun updateStackedTopOnScreen(nssl: ViewGroup, topOnScreen: Int?) {
        lastStackedTopOnScreen = topOnScreen
        if (stackTransitionActive) return
        val prev = lastNotifiedTopOnScreen
        val changedSignificantly = when {
            topOnScreen == null && prev == null -> false
            topOnScreen != null && prev != null -> abs(topOnScreen - prev) > 2
            else -> true
        }
        if (changedSignificantly) {
            lastNotifiedTopOnScreen = topOnScreen
            nssl.post { onStackLayoutChanged?.invoke() }
        }
    }

    private fun notifyStateIfChanged(shadeOrQs: Boolean, defer: Boolean = false) {
        if (lastReportedExpanded == stackUserExpanded && lastReportedShadeOrQs == shadeOrQs) {
            return
        }
        val expanded = stackUserExpanded
        lastReportedExpanded = expanded
        lastReportedShadeOrQs = shadeOrQs
        if (defer) {
            mainHandler.post { onStackStateChanged?.invoke(expanded, shadeOrQs) }
        } else {
            onStackStateChanged?.invoke(expanded, shadeOrQs)
        }
    }

    private fun readOwnScrollY(nssl: ViewGroup): Int {
        return runCatching { nsslFields?.ownScrollY?.getInt(nssl) ?: 0 }.getOrDefault(0)
    }

    private fun readNsslTopPadding(nssl: ViewGroup): Int {
        val nf = nsslFields ?: return nssl.paddingTop
        val fromMethod = runCatching { (nf.getTopPaddingMethod?.invoke(nssl) as? Number)?.toInt() }.getOrNull()
        if (fromMethod != null && fromMethod >= 0) return fromMethod
        val fromField = runCatching { (nf.topPadding?.get(nssl) as? Number)?.toInt() }.getOrNull()
        return fromField?.takeIf { it >= 0 } ?: nssl.paddingTop
    }

    private fun readNsslBottomMargin(nssl: ViewGroup): Int {
        val nf = nsslFields ?: return 0
        return runCatching { (nf.bottomMargin?.get(nssl) as? Number)?.toInt() ?: 0 }.getOrDefault(0)
    }

    private fun readNsslMaxLayoutHeight(nssl: ViewGroup): Int {
        val nf = nsslFields ?: return 0
        return runCatching { (nf.maxLayoutHeight?.get(nssl) as? Number)?.toInt() ?: 0 }.getOrDefault(0)
    }

    private fun readNsslScrollRange(nssl: ViewGroup): Int {
        val nf = nsslFields ?: return 0
        return runCatching { (nf.getScrollRangeMethod?.invoke(nssl) as? Number)?.toInt() ?: 0 }.getOrDefault(0)
    }

    private fun prepareListFadeLayer(nssl: ViewGroup, canvas: Canvas) {
        pendingFadeSaveCount = -1
        pendingFadeViewRef = null
        pendingTopFadeH = 0f
        pendingBottomFadeH = 0f

        val viewW = nssl.width
        val viewH = nssl.height
        if (viewW <= 0 || viewH <= 0 || !isKeyguardUnexpandedNotDozing(nssl)) {
            restingListTopY = Float.NaN
            return
        }
        if (!enabled &&
            barFollowController.shouldHandleBarFollow(enabled, nssl) &&
            readOwnScrollY(nssl) <= 2
        ) {
            return
        }

        val transitionAlpha = if (enabled) {
            if (stackUserExpanded && !stackTransitionActive) {
                1f
            } else if (stackTransitionActive && stackTransitionProgress > 0.6f) {
                ((stackTransitionProgress - 0.6f) / 0.4f).coerceIn(0f, 1f)
            } else {
                return
            }
        } else {
            1f
        }

        val rowCls = rowClassRef ?: return
        val shelf = runCatching { nsslFields?.shelf?.get(nssl) as? View }.getOrNull()
        var rowCount = 0
        var minRowTop = Float.MAX_VALUE
        var maxRowBottom = -Float.MAX_VALUE
        var firstRow: View? = null

        for (i in 0 until nssl.childCount) {
            val child = nssl.getChildAt(i)
            if (child === shelf || child.visibility != View.VISIBLE || child.height <= 0) continue
            if (!rowCls.isInstance(child)) continue
            val rowH = readRowHeight(child)
            if (rowH <= 0f) continue
            rowCount += 1
            val top = child.y
            val bottom = top + rowH
            if (top < minRowTop) {
                minRowTop = top
                firstRow = child
            }
            if (bottom > maxRowBottom) {
                maxRowBottom = bottom
            }
        }
        if (rowCount < 2 || minRowTop == Float.MAX_VALUE) {
            return
        }

        val ownScrollY = readOwnScrollY(nssl)
        val effectiveScrollY = max(ownScrollY.toFloat(), listScrollY)
        if (effectiveScrollY <= 2f && (!enabled || (stackUserExpanded && !stackTransitionActive))) {
            restingListTopY = minRowTop
        }

        val frameTop = resolveListFrameTop(nssl, minRowTop)
        val density = nssl.resources.displayMetrics.density
        val frameBottom = resolveListFrameBottom(nssl)
        if (frameBottom <= frameTop + 16f * density) return

        val maxFadeH = ((frameBottom - frameTop) * 0.35f).coerceAtLeast(1f)
        val fadePx = min(LIST_FADE_EDGE_HEIGHT_DP * density, maxFadeH)

        val firstBgClipTop = firstRow?.let { row ->
            val bg = runCatching { rowFields?.backgroundNormal?.get(row) as? View }.getOrNull() ?: return@let 0
            runCatching { bgFields?.clipTopAmount?.getInt(bg) ?: 0 }.getOrDefault(0)
        } ?: 0
        val scrolledPastTop = (frameTop - minRowTop).coerceAtLeast(0f)
        val topOverflow = max(max(scrolledPastTop, firstBgClipTop.toFloat()), effectiveScrollY)
        val topStrength = if (topOverflow > 1f) {
            ((topOverflow / fadePx).coerceIn(0f, 1f)) * transitionAlpha
        } else {
            0f
        }

        val useManagedScroll = enabled && ownScrollY <= 2 && (stackUserExpanded || stackTransitionActive)
        val bottomOverflow = if (useManagedScroll) {
            (maxRowBottom - frameBottom).coerceAtLeast(0f)
        } else {
            val scrollRange = readNsslScrollRange(nssl)
            val nativeRemaining = if (scrollRange > 0) (scrollRange - ownScrollY).coerceAtLeast(0).toFloat() else 0f
            max(maxRowBottom - frameBottom, nativeRemaining)
        }
        val bottomStrength = if (bottomOverflow > 1f) {
            ((bottomOverflow / fadePx).coerceIn(0f, 1f)) * transitionAlpha
        } else {
            0f
        }

        val topFadeH = if (topStrength > 0.01f) fadePx * topStrength else 0f
        val bottomFadeH = if (bottomStrength > 0.01f) fadePx * bottomStrength else 0f
        if (topFadeH <= 0.5f && bottomFadeH <= 0.5f) return

        val layerTop = if (topFadeH > 0.5f) frameTop else 0f
        val layerBottom = if (bottomFadeH > 0.5f) frameBottom else viewH.toFloat()
        if (layerBottom <= layerTop) return

        pendingFadeSaveCount = canvas.saveLayer(0f, layerTop, viewW.toFloat(), layerBottom, null)
        pendingFadeViewRef = WeakReference(nssl)
        pendingFadeFrameTop = frameTop
        pendingFadeFrameBottom = frameBottom
        pendingTopFadeH = topFadeH
        pendingBottomFadeH = bottomFadeH
    }

    private fun finishListFadeLayer(nssl: ViewGroup, canvas: Canvas) {
        val saveCount = pendingFadeSaveCount
        if (saveCount == -1 || pendingFadeViewRef?.get() !== nssl) return
        pendingFadeSaveCount = -1
        pendingFadeViewRef = null
        try {
            val viewW = nssl.width.toFloat()
            val viewH = nssl.height.toFloat()
            if (pendingTopFadeH > 0.5f) {
                fadeShaderMatrix.setScale(1f, pendingTopFadeH)
                fadeShaderMatrix.postTranslate(0f, pendingFadeFrameTop)
                fadeTopShader.setLocalMatrix(fadeShaderMatrix)
                fadeMaskPaint.shader = fadeTopShader
                canvas.drawRect(0f, 0f, viewW, pendingFadeFrameTop + pendingTopFadeH, fadeMaskPaint)
            }
            if (pendingBottomFadeH > 0.5f) {
                val fadeStart = pendingFadeFrameBottom - pendingBottomFadeH
                fadeShaderMatrix.setScale(1f, pendingBottomFadeH)
                fadeShaderMatrix.postTranslate(0f, fadeStart)
                fadeBottomShader.setLocalMatrix(fadeShaderMatrix)
                fadeMaskPaint.shader = fadeBottomShader
                canvas.drawRect(0f, fadeStart, viewW, viewH, fadeMaskPaint)
            }
            fadeMaskPaint.shader = null
        } finally {
            canvas.restoreToCount(saveCount)
        }
    }

    private fun isShadeOrQsExpanded(nssl: ViewGroup): Boolean {
        val nf = nsslFields ?: return false
        return runCatching {
            val qsFraction = nf.qsExpansionFraction?.getFloat(nssl) ?: 0f
            val qsFullScreen = nf.qsFullScreen?.getBoolean(nssl) ?: false
            qsFullScreen || qsFraction > 0.05f
        }.getOrDefault(false)
    }

    private fun isKeyguardUnexpandedNotDozing(nssl: ViewGroup): Boolean {
        if (nssl.height <= 0) return false
        return evaluateKeyguardNotDozing(nssl) ?: false
    }

    private fun isKeyguardAllowingFullList(nssl: ViewGroup?): Boolean {
        if (!enabled) return false
        val target = nssl ?: lastNsslRef?.get() ?: return lastKnownKeyguardNotDozing
        return evaluateKeyguardNotDozing(target) ?: lastKnownKeyguardNotDozing
    }

    private fun isBarFollowActiveForHook(nssl: ViewGroup?): Boolean {
        if (enabled) return false
        val target = nssl ?: lastNsslRef?.get()
        val keyguardOk = target?.let { evaluateKeyguardNotDozing(it) } ?: lastKnownKeyguardNotDozing
        if (!keyguardOk) return false
        return barFollowController.shouldHandleBarFollow(enabled, target)
    }

    private fun readNsslShelf(nssl: ViewGroup): View? {
        return runCatching { nsslFields?.shelf?.get(nssl) as? View }.getOrNull()
    }

    private fun readRowInShelf(row: View): Boolean {
        val rowVs = runCatching { XposedHelpers.callMethod(row, "getViewState") }.getOrNull() ?: return false
        val vsf = resolveViewStateFields(rowVs) ?: return false
        return runCatching { vsf.inShelf?.getBoolean(rowVs) == true }.getOrDefault(false)
    }

    private fun refreshBarFollow(nssl: ViewGroup, inDraw: Boolean) {
        val nf = nsslFields
        val ambient = runCatching { nf?.ambientState?.get(nssl) }.getOrNull()
        barFollowController.applyOrRestore(
            nssl = nssl,
            stackEnabled = enabled,
            keyguardActive = isKeyguardUnexpandedNotDozing(nssl),
            ownScrollY = readOwnScrollY(nssl),
            rowClass = rowClassRef,
            shelf = readNsslShelf(nssl),
            topPaddingPx = readNsslTopPadding(nssl),
            gapPx = readNsslPaddingBetweenElements(nssl),
            maxDisplayedField = nf?.maxDisplayedNotifications,
            ambientStateObj = ambient,
            ambientMaxAllowedField = ambientFields?.maxAllowedKeyguardNotifications,
            readRowHeight = ::readUnclippedRowHeight,
            isRowExcluded = ::isExcludedRow,
            readViewStateInShelf = ::readRowInShelf,
            readViewStateAccess = ::toBarFollowViewStateAccess,
            inDraw = inDraw,
        )
    }

    private fun restoreBarFollowAll(nssl: ViewGroup?, deferLayout: Boolean) {
        val nf = nsslFields
        val ambient = nssl?.let { runCatching { nf?.ambientState?.get(it) }.getOrNull() }
        barFollowController.restoreAll(
            nssl = nssl,
            shelf = nssl?.let(::readNsslShelf),
            maxDisplayedField = nf?.maxDisplayedNotifications,
            ambientStateObj = ambient,
            ambientMaxAllowedField = ambientFields?.maxAllowedKeyguardNotifications,
            deferLayout = deferLayout,
        )
    }

    private fun updateLastKnownKeyguardState(nssl: ViewGroup) {
        evaluateKeyguardNotDozing(nssl)?.let { state ->
            lastKnownKeyguardNotDozing = state
        }
    }

    private fun evaluateKeyguardNotDozing(nssl: ViewGroup): Boolean? {
        val nf = nsslFields ?: return null
        val af = ambientFields ?: return null
        return runCatching {
            val qsFraction = nf.qsExpansionFraction?.getFloat(nssl) ?: 0f
            if (qsFraction > 0.05f) return@runCatching false
            val qsFullScreen = nf.qsFullScreen?.getBoolean(nssl) ?: false
            if (qsFullScreen) return@runCatching false

            val ambient = nf.ambientState?.get(nssl) ?: return@runCatching null
            val statusBarState = af.statusBarState?.getInt(ambient) ?: -1
            if (statusBarState != STATE_KEYGUARD) return@runCatching false
            val dozing = af.dozing?.getBoolean(ambient) ?: false
            if (dozing) return@runCatching false
            val dozeAmount = af.dozeAmount?.getFloat(ambient) ?: 0f
            if (dozeAmount >= 0.1f) return@runCatching false
            val hideAmount = af.hideAmount?.getFloat(ambient) ?: 0f
            if (hideAmount >= 0.1f) return@runCatching false
            val clearing = af.clearAllInProgress?.getBoolean(ambient) ?: false
            !clearing
        }.getOrNull()
    }

    private fun enforceUnlimitedKeyguardNotifications(nssl: ViewGroup) {
        val nf = nsslFields
        val maxField = nf?.maxDisplayedNotifications
        if (maxField != null) {
            runCatching {
                val cur = maxField.getInt(nssl)
                if (cur in 1 until UNLIMITED_KEYGUARD_NOTIFICATIONS) {
                    maxField.setInt(nssl, UNLIMITED_KEYGUARD_NOTIFICATIONS)
                }
            }
        }
        val ambient = runCatching { nf?.ambientState?.get(nssl) }.getOrNull() ?: return
        val ambientMaxField = ambientFields?.maxAllowedKeyguardNotifications ?: return
        runCatching {
            val cur = ambientMaxField.getInt(ambient)
            if (cur in 1 until UNLIMITED_KEYGUARD_NOTIFICATIONS) {
                ambientMaxField.setInt(ambient, UNLIMITED_KEYGUARD_NOTIFICATIONS)
            }
        }
    }

    private fun resolveShelfHost(shelf: View): ViewGroup? {
        val fromField = runCatching { shelfFields?.hostLayout?.get(shelf) as? ViewGroup }.getOrNull()
        if (fromField != null) return fromField
        return (shelf.parent as? ViewGroup)?.takeIf { nsslClassRef?.isInstance(it) == true }
    }

    private fun toBarFollowViewStateAccess(viewState: Any): LockBarNotifFollowController.ViewStateAccess? {
        val vsf = resolveViewStateFields(viewState) ?: return null
        return LockBarNotifFollowController.ViewStateAccess(
            inShelf = vsf.inShelf,
            hidden = vsf.hidden,
            alpha = vsf.alpha,
            yTranslation = vsf.yTranslation,
            tagAnimatorTranslationY = vsf.tagAnimatorTranslationY,
        )
    }

    private fun resolveViewStateFields(viewState: Any): ViewStateFields? {
        if (viewStateFieldsResolved) return viewStateFields
        val cls = viewState.javaClass
        val tagAnimY = findStaticIntField(cls, "TAG_ANIMATOR_TRANSLATION_Y") ?: 0
        val resolved = ViewStateFields(
            inShelf = findField(cls, "inShelf") ?: findField(cls, "mInShelf"),
            hidden = findField(cls, "hidden") ?: findField(cls, "mHidden"),
            alpha = findField(cls, "alpha") ?: findField(cls, "mAlpha"),
            height = findField(cls, "height") ?: findField(cls, "mHeight"),
            clipTopAmount = findField(cls, "clipTopAmount") ?: findField(cls, "mClipTopAmount"),
            clipBottomAmount = findField(cls, "clipBottomAmount") ?: findField(cls, "mClipBottomAmount"),
            yTranslation = findField(cls, "mYTranslation") ?: findField(cls, "yTranslation"),
            tagAnimatorTranslationY = tagAnimY,
        )
        viewStateFields = resolved
        viewStateFieldsResolved = true
        return resolved
    }

    private fun findStaticIntField(startClass: Class<*>, name: String): Int? {
        var current: Class<*>? = startClass
        while (current != null && current != Any::class.java) {
            val value = runCatching {
                val f = current.getDeclaredField(name)
                f.isAccessible = true
                f.getInt(null)
            }.getOrNull()
            if (value != null && value != 0) return value
            current = current.superclass
        }
        return null
    }

    private fun readNsslPaddingBetweenElements(nssl: ViewGroup): Float {
        val raw = runCatching { nsslFields?.paddingBetweenElements?.getInt(nssl) }.getOrNull()
        if (raw != null && raw >= 0) return raw.toFloat()
        return DEFAULT_ROW_GAP_DP * nssl.resources.displayMetrics.density
    }

    private fun readIntrinsicRowHeight(row: View): Int {
        val m = rowFields?.getIntrinsicHeightMethod ?: return 0
        return runCatching { (m.invoke(row) as? Number)?.toInt() ?: 0 }.getOrDefault(0)
    }

    private fun readUnclippedRowHeight(row: View): Float {
        val actual = readRowHeight(row)
        if (isExcludedRow(row)) return actual
        val intrinsic = readIntrinsicRowHeight(row).toFloat()
        return max(actual, intrinsic)
    }

    private fun unclipExpandedRows(nssl: ViewGroup, inDraw: Boolean) {
        val rowCls = rowClassRef ?: return
        val rf = rowFields ?: return
        val bf = bgFields
        val shelf = runCatching { nsslFields?.shelf?.get(nssl) as? View }.getOrNull()
        val ownScrollY = readOwnScrollY(nssl)
        for (i in 0 until nssl.childCount) {
            val child = nssl.getChildAt(i)
            if (child === shelf || child.visibility != View.VISIBLE || child.height <= 0) continue
            if (!rowCls.isInstance(child)) continue
            if (isExcludedRow(child) || abs(child.translationX) > 2f) continue

            val intrinsic = readIntrinsicRowHeight(child)
            val actual = runCatching { rf.actualHeight?.getInt(child) ?: -1 }.getOrDefault(-1)
            val clipBottom = runCatching { rf.clipBottomAmount?.getInt(child) ?: 0 }.getOrDefault(0)
            val targetH = if (intrinsic > 0 && actual in 0 until (intrinsic - 1)) intrinsic else actual

            if (intrinsic > 0 && actual in 0 until (intrinsic - 1)) {
                val appliedViaMethod = if (!inDraw && rf.setActualHeightMethod != null) {
                    runCatching {
                        rf.setActualHeightMethod.invoke(child, intrinsic, false)
                        true
                    }.getOrDefault(false)
                } else {
                    false
                }
                if (!appliedViaMethod) {
                    runCatching { rf.actualHeight?.setInt(child, intrinsic) }
                }
                if (inDraw) child.post { child.invalidate() } else child.invalidate()
            }

            if (clipBottom > 0) {
                val appliedViaMethod = if (!inDraw && rf.setClipBottomAmountMethod != null) {
                    runCatching {
                        rf.setClipBottomAmountMethod.invoke(child, 0)
                        true
                    }.getOrDefault(false)
                } else {
                    false
                }
                if (!appliedViaMethod) {
                    runCatching { rf.clipBottomAmount?.setInt(child, 0) }
                }
                if (inDraw) child.post { child.invalidate() } else child.invalidate()
            }

            val bgView = runCatching { rf.backgroundNormal?.get(child) as? View }.getOrNull()
            if (bgView != null && bf != null) {
                var bgChanged = false
                if (targetH > 0) {
                    val bgH = runCatching { bf.actualHeight?.getInt(bgView) ?: -1 }.getOrDefault(-1)
                    if (bgH in 0 until (targetH - 1)) {
                        runCatching { bf.actualHeight?.setInt(bgView, targetH) }
                        bgChanged = true
                    }
                }
                val bgClipBottom = runCatching { bf.clipBottomAmount?.getInt(bgView) ?: 0 }.getOrDefault(0)
                if (bgClipBottom > 0) {
                    runCatching { bf.clipBottomAmount?.setInt(bgView, 0) }
                    bgChanged = true
                }
                if (ownScrollY <= 2) {
                    val bgClipTop = runCatching { bf.clipTopAmount?.getInt(bgView) ?: 0 }.getOrDefault(0)
                    if (bgClipTop > 0) {
                        runCatching { bf.clipTopAmount?.setInt(bgView, 0) }
                        bgChanged = true
                    }
                }
                if (bgChanged) {
                    if (inDraw) bgView.post { bgView.invalidate() } else bgView.invalidate()
                }
            }
        }
    }

    private fun suppressShelfInState(shelf: View, host: ViewGroup?) {
        val shelfVs = runCatching { XposedHelpers.callMethod(shelf, "getViewState") }.getOrNull()
        if (shelfVs != null) {
            val vsf = resolveViewStateFields(shelfVs)
            runCatching { vsf?.hidden?.setBoolean(shelfVs, true) }
            runCatching { vsf?.alpha?.setFloat(shelfVs, 0f) }
        }
        if (shelf.alpha != 0f) {
            shelf.alpha = 0f
        }
        hiddenShelves[shelf] = Unit

        val nssl = host ?: return
        val rowCls = rowClassRef ?: return
        val ownScrollY = readOwnScrollY(nssl)
        val gapPx = readNsslPaddingBetweenElements(nssl)
        var prevBottomY = Float.NaN

        for (i in 0 until nssl.childCount) {
            val child = nssl.getChildAt(i)
            if (child === shelf || child.visibility == View.GONE || !rowCls.isInstance(child)) continue
            if (isExcludedRow(child)) {
                val exVs = runCatching { XposedHelpers.callMethod(child, "getViewState") }.getOrNull()
                if (exVs != null) {
                    val vsf = resolveViewStateFields(exVs)
                    val exY = runCatching { vsf?.yTranslation?.getFloat(exVs) }.getOrNull()
                    val exH = runCatching { vsf?.height?.getInt(exVs) ?: 0 }.getOrDefault(0)
                    if (exY != null && exH > 0) {
                        prevBottomY = exY + exH
                    }
                }
                continue
            }
            val rowVs = runCatching { XposedHelpers.callMethod(child, "getViewState") }.getOrNull()
                ?: continue
            val vsf = resolveViewStateFields(rowVs) ?: continue
            val inShelf = runCatching { vsf.inShelf?.getBoolean(rowVs) == true }.getOrDefault(false)
            val isHidden = runCatching { vsf.hidden?.getBoolean(rowVs) == true }.getOrDefault(false)
            val curH = runCatching { vsf.height?.getInt(rowVs) ?: 0 }.getOrDefault(0)
            val curClipBottom = runCatching { vsf.clipBottomAmount?.getInt(rowVs) ?: 0 }.getOrDefault(0)
            val curClipTop = runCatching { vsf.clipTopAmount?.getInt(rowVs) ?: 0 }.getOrDefault(0)
            var curY = runCatching { vsf.yTranslation?.getFloat(rowVs) }.getOrNull()
            val intrinsic = readIntrinsicRowHeight(child)
            val isShrunk = intrinsic > 0 && curH < intrinsic - 1
            val isClippedBottom = curClipBottom > 0
            val isSwiping = abs(child.translationX) > 2f

            if (inShelf || isShrunk || isClippedBottom) {
                if (inShelf) {
                    runCatching { vsf.inShelf?.setBoolean(rowVs, false) }
                    if (isHidden) {
                        runCatching { vsf.hidden?.setBoolean(rowVs, false) }
                    }
                }
                if (!isSwiping && (inShelf || isShrunk || isClippedBottom)) {
                    runCatching {
                        val a = vsf.alpha?.getFloat(rowVs) ?: 1f
                        if ((inShelf && a < 0.01f) || ((isShrunk || isClippedBottom) && !isHidden && a < 0.99f)) {
                            vsf.alpha?.setFloat(rowVs, 1f)
                        }
                    }
                }
                if (intrinsic > 0 && (inShelf || isShrunk)) {
                    runCatching { vsf.height?.setInt(rowVs, intrinsic) }
                }
                if (curClipBottom > 0) {
                    runCatching { vsf.clipBottomAmount?.setInt(rowVs, 0) }
                }
                if (inShelf && ownScrollY <= 2 && curClipTop > 0) {
                    runCatching { vsf.clipTopAmount?.setInt(rowVs, 0) }
                }
                if (curY != null && !prevBottomY.isNaN()) {
                    val minNextY = prevBottomY + gapPx
                    if (inShelf || curY < minNextY - 1f) {
                        runCatching { vsf.yTranslation?.setFloat(rowVs, minNextY) }
                        curY = minNextY
                    }
                }
            }

            val finalH = if (intrinsic > 0 && (inShelf || isShrunk)) intrinsic else curH
            if (curY != null && finalH > 0) {
                prevBottomY = curY + finalH
            }
        }
    }

    private fun isExcludedRow(row: View): Boolean {
        val rf = rowFields ?: return false
        val pinned = runCatching { rf.isPinned?.getBoolean(row) == true }.getOrDefault(false)
        val headsUp = runCatching { rf.isHeadsUp?.getBoolean(row) == true }.getOrDefault(false)
        if (pinned && headsUp) return true
        val userLocked = runCatching { rf.userLocked?.getBoolean(row) == true }.getOrDefault(false)
        if (userLocked) return true
        if (callBoolSafe(row, "isExpandAnimationRunning")) return true
        if (callBoolSafe(row, "isGroupExpanded")) return true
        if (callBoolSafe(row, "areGutsExposed")) return true
        return false
    }

    private fun readRowHeight(row: View): Float {
        val raw = runCatching {
            rowFields?.actualHeight?.getInt(row) ?: 0
        }.getOrDefault(0)
        return if (raw > 0) raw.toFloat() else row.height.toFloat()
    }

    private fun callBoolSafe(target: Any, methodName: String): Boolean {
        return runCatching {
            XposedHelpers.callMethod(target, methodName) as? Boolean ?: false
        }.getOrDefault(false)
    }

    private fun clearFakeShadow(row: View) {
        runCatching {
            XposedHelpers.callMethod(row, METHOD_SET_FAKE_SHADOW_INTENSITY, 0, 0f, 0f, 0)
        }
    }

    private fun isBackgroundChild(child: View, bgView: View?): Boolean {
        if (bgView != null && child === bgView) return true
        val bgCls = bgClassRef
        return bgCls != null && bgCls.isInstance(child)
    }

    private fun applyOccludedStyle(row: View, targetHeightPx: Int, deferInvalidate: Boolean = false) {
        val bgView = runCatching { rowFields?.backgroundNormal?.get(row) as? View }.getOrNull()
        if (!occludedRowState.containsKey(row)) {
            val bf = bgFields
            val origBgHeight = if (bgView != null) {
                runCatching { bf?.actualHeight?.getInt(bgView) ?: -1 }.getOrDefault(-1)
            } else {
                -1
            }
            val origClipTop = if (bgView != null) {
                runCatching { bf?.clipTopAmount?.getInt(bgView) ?: 0 }.getOrDefault(0)
            } else {
                0
            }
            val origClipBottom = if (bgView != null) {
                runCatching { bf?.clipBottomAmount?.getInt(bgView) ?: 0 }.getOrDefault(0)
            } else {
                0
            }
            occludedRowState[row] = OccludedRowState(
                bgView = bgView?.let(::WeakReference),
                bgActualHeight = origBgHeight,
                bgClipTop = origClipTop,
                bgClipBottom = origClipBottom,
            )
        }

        // Hide content views (text, icons, actions, grouped children) via drawChild without
        // mutating child.alpha so native wake/appear fades never get captured or broken on expand.
        val contentNewlyOccluded = occludedContentRows[row] != true
        if (contentNewlyOccluded) {
            occludedContentRows[row] = true
            if (deferInvalidate) {
                row.post { row.invalidate() }
            } else {
                row.invalidate()
            }
        }

        if (bgView != null) {
            val density = row.resources.displayMetrics.density
            val minBlurBgPx = (24f * density).toInt().coerceAtLeast(1)
            val liveRowH = runCatching { rowFields?.actualHeight?.getInt(row) ?: 0 }.getOrDefault(0)
            val clampedH = if (liveRowH > 0) {
                targetHeightPx.coerceIn(min(liveRowH, minBlurBgPx), liveRowH)
            } else {
                targetHeightPx.coerceAtLeast(minBlurBgPx)
            }

            val bf = bgFields
            val curH = runCatching { bf?.actualHeight?.getInt(bgView) ?: -1 }.getOrDefault(-1)
            val curTop = runCatching { bf?.clipTopAmount?.getInt(bgView) ?: 0 }.getOrDefault(0)
            val curBottom = runCatching { bf?.clipBottomAmount?.getInt(bgView) ?: 0 }.getOrDefault(0)
            var changed = false
            if (curH != clampedH) {
                runCatching { bf?.actualHeight?.setInt(bgView, clampedH) }
                changed = true
            }
            if (curTop != 0) {
                runCatching { bf?.clipTopAmount?.setInt(bgView, 0) }
                changed = true
            }
            if (curBottom != 0) {
                runCatching { bf?.clipBottomAmount?.setInt(bgView, 0) }
                changed = true
            }
            if (changed) {
                if (deferInvalidate) {
                    bgView.post { bgView.invalidate() }
                } else {
                    bgView.invalidate()
                }
            }
        }
    }

    private fun restoreOccludedStyle(row: View, deferInvalidate: Boolean = false) {
        val wasOccludedContent = occludedContentRows.remove(row) != null
        val state = occludedRowState.remove(row)
        if (!wasOccludedContent && state == null) return
        val bgView = state?.bgView?.get()
            ?: runCatching { rowFields?.backgroundNormal?.get(row) as? View }.getOrNull()
        if (bgView != null) {
            val bf = bgFields
            val liveRowH = runCatching { rowFields?.actualHeight?.getInt(row) ?: -1 }.getOrDefault(-1)
            val restoreH = if (liveRowH > 0) liveRowH else (state?.bgActualHeight ?: -1)
            if (restoreH >= 0) {
                runCatching { bf?.actualHeight?.setInt(bgView, restoreH) }
            }
            if (state != null) {
                runCatching { bf?.clipTopAmount?.setInt(bgView, state.bgClipTop) }
                runCatching { bf?.clipBottomAmount?.setInt(bgView, state.bgClipBottom) }
            }
            if (deferInvalidate) {
                bgView.post { bgView.invalidate() }
            } else {
                bgView.invalidate()
            }
        }
        if (deferInvalidate) {
            row.post { row.invalidate() }
        } else {
            row.invalidate()
        }
    }

    private fun restoreRow(row: View, saved: SavedRowStyle?, deferInvalidate: Boolean = false) {
        restoreOccludedStyle(row, deferInvalidate = deferInvalidate)
        val liveH = readRowHeight(row)
        if (liveH > 0f) {
            row.pivotY = liveH * 0.5f
        }
        row.scaleX = 1f
        row.scaleY = 1f
        row.alpha = 1f
        val restoreTransY = nativeTranslationY[row] ?: saved?.translationY
        if (restoreTransY != null) {
            row.translationY = restoreTransY
        }
        if (saved != null) {
            row.elevation = saved.elevation
            row.translationZ = saved.translationZ
            row.outlineAmbientShadowColor = saved.ambientShadowColor
            row.outlineSpotShadowColor = saved.spotShadowColor
        } else {
            row.translationZ = 0f
        }
    }

    private fun restoreListScrolledRowsBeforeLayout() {
        if (listScrolledRows.isEmpty()) return
        listScrolledRows.entries.toList().forEach { (row, appliedShift) ->
            val restored = nativeTranslationY[row] ?: (row.translationY + appliedShift)
            if (abs(row.translationY - restored) > 0.25f) {
                row.translationY = restored
            }
        }
        listScrolledRows.clear()
    }

    private fun restoreListScrollRows() {
        if (listScrolledRows.isEmpty()) return
        listScrolledRows.entries.toList().forEach { (row, appliedShift) ->
            val restored = nativeTranslationY[row] ?: (row.translationY + appliedShift)
            if (abs(row.translationY - restored) > 0.25f) {
                row.translationY = restored
            }
        }
        listScrolledRows.clear()
    }

    private fun restoreStackStyleRows(deferInvalidate: Boolean = false) {
        if (stackedRows.isNotEmpty()) {
            stackedRows.entries.toList().forEach { (row, saved) ->
                restoreRow(row, saved, deferInvalidate = deferInvalidate)
            }
            stackedRows.clear()
        }
        if (occludedRowState.isNotEmpty() || occludedContentRows.isNotEmpty()) {
            val residualRows = (occludedRowState.keys + occludedContentRows.keys).distinct()
            residualRows.forEach { row ->
                restoreOccludedStyle(row, deferInvalidate = deferInvalidate)
            }
            occludedRowState.clear()
            occludedContentRows.clear()
        }
        if (hiddenShelves.isNotEmpty() && !isKeyguardAllowingFullList(lastNsslRef?.get())) {
            hiddenShelves.keys.toList().forEach { shelf ->
                shelf.alpha = 1f
            }
            hiddenShelves.clear()
        }
    }

    private fun restoreAll(deferInvalidate: Boolean = false) {
        restoreListScrollRows()
        restoreStackStyleRows(deferInvalidate = deferInvalidate)
    }

    private fun hookAllDeclaredMethods(clazz: Class<*>, name: String, callback: XC_MethodHook): Int {
        var count = 0
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            for (method in current.declaredMethods) {
                if (method.name == name && !Modifier.isAbstract(method.modifiers)) {
                    runCatching {
                        method.isAccessible = true
                        XposedBridge.hookMethod(method, callback)
                        count++
                    }.onFailure {
                        XposedBridge.log("$LOG_TAG: Failed hooking ${current.simpleName}.$name: ${it.message}")
                    }
                }
            }
            if (count > 0) break
            current = current.superclass
        }
        return count
    }

    private fun hasDeclaredMethod(clazz: Class<*>, name: String, vararg paramTypes: Class<*>): Boolean {
        return runCatching {
            clazz.getDeclaredMethod(name, *paramTypes)
            true
        }.getOrDefault(false)
    }

    private fun findField(startClass: Class<*>, name: String): Field? {
        var current: Class<*>? = startClass
        while (current != null && current != Any::class.java) {
            val found = runCatching {
                current.getDeclaredField(name).apply { isAccessible = true }
            }.getOrNull()
            if (found != null) return found
            current = current.superclass
        }
        return null
    }

    private fun findMethodNoArgs(startClass: Class<*>, name: String): java.lang.reflect.Method? {
        return findMethod(startClass, name)
    }

    private fun findMethod(
        startClass: Class<*>,
        name: String,
        vararg paramTypes: Class<*>,
    ): java.lang.reflect.Method? {
        var current: Class<*>? = startClass
        while (current != null && current != Any::class.java) {
            val found = runCatching {
                current.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true }
            }.getOrNull()
            if (found != null) return found
            current = current.superclass
        }
        return null
    }

    companion object {
        private const val LOG_TAG = "LockBlur"
        private const val CLASS_NSSL =
            "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout"
        private const val CLASS_AMBIENT_STATE =
            "com.android.systemui.statusbar.notification.stack.AmbientState"
        private const val CLASS_EXPANDABLE_ROW =
            "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow"
        private const val CLASS_NOTIFICATION_BG_VIEW =
            "com.android.systemui.statusbar.notification.row.NotificationBackgroundView"
        private const val CLASS_STACK_SIZE_CALCULATOR =
            "com.android.systemui.statusbar.notification.stack.NotificationStackSizeCalculator"
        private const val CLASS_NOTIFICATION_SHELF =
            "com.android.systemui.statusbar.NotificationShelf"
        private const val STATE_KEYGUARD = 1
        private const val UNLIMITED_KEYGUARD_NOTIFICATIONS = 100

        private const val TOUCH_NONE = 0
        private const val TOUCH_WAIT_EXPAND = 1
        private const val TOUCH_LIST_PENDING = 2
        private const val TOUCH_LIST_SCROLL = 3
        private const val HANDLE_PASS = 0
        private const val HANDLE_CONSUMED = 1
        private const val HANDLE_REJECT = 2
        private const val TOUCH_HIT_SLOP_DP = 10f
        private const val SWIPE_TOGGLE_THRESHOLD_DP = 28f

        private const val METHOD_SET_FAKE_SHADOW_INTENSITY = "setFakeShadowIntensity"
        // Sub-pixel Z separation preserves card 0 > card 1 > card 2 stacking order without shadows.
        private const val Z_ORDER_CARD_0 = 0.04f
        private const val Z_ORDER_CARD_1 = 0.03f
        private const val Z_ORDER_CARD_2 = 0.02f

        const val STACK_BOTTOM_MARGIN_DP = 132f
        const val STACK_COLLAPSED_MAX_HEIGHT_DP = 96f
        const val STACK_RESERVED_TOTAL_DP = STACK_BOTTOM_MARGIN_DP + STACK_COLLAPSED_MAX_HEIGHT_DP
        private const val BOTTOM_MARGIN_DP = STACK_BOTTOM_MARGIN_DP
        const val BASELINE_STACK_RESERVED_HEIGHT_DP = STACK_COLLAPSED_MAX_HEIGHT_DP
        private const val LIST_BOTTOM_MARGIN_DP = 108f
        private const val LIST_FADE_EDGE_HEIGHT_DP = 40f
        private const val DEFAULT_ROW_GAP_DP = 8f
        private const val CARD_1_OFFSET_DP = 11f
        private const val CARD_2_OFFSET_DP = 20f
        private const val TOP_TUCK_CARD1_DP = 6f
        private const val TOP_TUCK_CARD2_DP = 10f
        private const val TOP_TUCK_STEP_DP = 4f
        private const val CARD_1_SCALE = 0.94f
        private const val CARD_2_SCALE = 0.88f
        private const val CARD_REST_SCALE = 0.85f
        private const val CARD_1_ALPHA = 0.88f
        private const val CARD_2_ALPHA = 0.70f

        const val GROUP_TRANSITION_DURATION_MS = 360L

        fun createGroupInterpolator(): Interpolator {
            return PathInterpolator(0.20f, 1.0f, 0.32f, 1.0f)
        }
    }
}
