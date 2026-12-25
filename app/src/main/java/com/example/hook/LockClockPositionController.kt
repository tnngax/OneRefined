package com.example.hook

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import com.example.data.BlurConfig
import com.example.data.PrefsContract
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Coordinates free Lock Screen clock positioning, scaling, and the in-place Lock Screen editor
 * overlay inside SystemUI.
 *
 * Verified One UI 6.1 hook targets:
 *  - com.android.systemui.shade.NotificationPanelViewController
 *  - com.android.systemui.shade.NotificationPanelView
 *  - com.android.keyguard.KeyguardStatusViewController
 *  - com.android.systemui.keyguard.KeyguardViewMediator (for immediate lock-to-Keyguard launch)
 */
internal class LockClockPositionController(
    private val readClockView: () -> View?,
    private val readStackedNotifsTopOnScreen: () -> Int?,
    private val isStackExpanded: () -> Boolean,
    private val runOnMain: (() -> Unit) -> Unit,
    private val bgExecutor: Executor,
    private val onHostContextBound: ((Context) -> Unit)? = null,
    private val depthController: LockDepthWallpaperController? = null,
    private val blurredBgProvider: (() -> Bitmap?)? = null,
) {
    private val hookedLoaders: MutableSet<ClassLoader> =
        Collections.newSetFromMap(WeakHashMap())
    private val prefsProviderUri: Uri = Uri.parse(PrefsContract.PREFS_PROVIDER_URI)
    private val retryHandler = Handler(Looper.getMainLooper())
    private val pendingRetries = ArrayList<Runnable>()

    @Volatile
    private var config: BlurConfig = BlurConfig()

    @Volatile
    private var pendingEditMode: Boolean = false

    @Volatile
    private var isEditing: Boolean = false

    @Volatile
    private var isDozing: Boolean = false

    @Volatile
    private var darkAmount: Float = 0f

    @Volatile
    private var stackTransitionProgress: Float = 0f

    @Volatile
    private var groupTransitionActive: Boolean = false

    private var npvcRef: WeakReference<Any>? = null
    private var panelViewRef: WeakReference<FrameLayout>? = null
    private var bottomAreaRef: WeakReference<View>? = null
    private var statusViewControllerRef: WeakReference<Any>? = null
    private var clockContainerRef: WeakReference<View>? = null
    private var complicationContainerRef: WeakReference<ViewGroup>? = null
    private var keyguardViewMediatorRef: WeakReference<Any>? = null
    private var overlayRef: WeakReference<LockClockPositionOverlay>? = null
    private var hostContextRef: WeakReference<Context>? = null

    private var hasNativeBase: Boolean = false
    private var nativeContainerX: Float = 0f
    private var nativeContainerY: Float = 0f
    private var savedTouchDisabled: Boolean = false
    private var savedOriginalClockGravity: Int? = null
    private var savedOriginalCompTx: Float? = null
    private var savedOriginalCompTy: Float? = null
    private data class SavedClipState(
        val clipChildren: Boolean,
        val clipToPadding: Boolean,
        val clipBounds: Rect?,
        val overlappingRendering: Boolean?,
    )

    private val savedClipStates = WeakHashMap<ViewGroup, SavedClipState>()
    private var lastAppliedClockGravity: Int = 0
    private var alignmentPostPending: Boolean = false
    private var lastDraggedTargetLeft: Float = 0f
    private var lastDraggedTargetTop: Float = 0f

    private var hasLastValidContainerPos: Boolean = false
    private var lastValidContainerViewRef: WeakReference<View>? = null
    private var lastValidContainerX: Float = 0f
    private var lastValidContainerY: Float = 0f
    private var lastValidXRatio: Float = PrefsContract.DEFAULT_CLOCK_POS_X_RATIO
    private var lastValidYRatio: Float = PrefsContract.DEFAULT_CLOCK_POS_Y_RATIO
    private var lastValidScale: Float = PrefsContract.DEFAULT_CLOCK_POS_SCALE
    private var lastValidScreenW: Int = 0
    private var lastValidScreenH: Int = 0

    private var editXRatio: Float = PrefsContract.DEFAULT_CLOCK_POS_X_RATIO
    private var editYRatio: Float = PrefsContract.DEFAULT_CLOCK_POS_Y_RATIO
    private var editScale: Float = PrefsContract.DEFAULT_CLOCK_POS_SCALE
    private var preEditXRatio: Float = PrefsContract.DEFAULT_CLOCK_POS_X_RATIO
    private var preEditYRatio: Float = PrefsContract.DEFAULT_CLOCK_POS_Y_RATIO
    private var preEditScale: Float = PrefsContract.DEFAULT_CLOCK_POS_SCALE
    private var preEditEnabled: Boolean = false
    private var preEditDepthEnabled: Boolean = false

    private val tmpLoc = IntArray(2)
    private val tmpWinLoc = IntArray(2)
    private val tmpClockRect = RectF()
    private val tmpSafeRect = RectF()
    private val tmpLeafRect = RectF()
    private val tmpLeafMatrix = Matrix()
    private val tmpVisualRect = RectF()
    private val tmpCompRect = RectF()

    data class ClockBlockGeometry(
        val active: Boolean,
        val isEditing: Boolean,
        val blockTopOnScreen: Float,
        val blockBottomOnScreen: Float,
        val bottomLimitOnScreen: Float,
        val minSafeTopOnScreen: Float,
    )

    var onClockGeometryChanged: (() -> Unit)? = null
    var isCollapsedStackActive: (() -> Boolean)? = null
    var isPointInCollapsedStack: ((panelView: View, x: Float, y: Float) -> Boolean)? = null
    var isExpandedStackActive: (() -> Boolean)? = null
    var isPointInExpandedStack: ((panelView: View, x: Float, y: Float) -> Boolean)? = null
    var isPointInVisibleMusic: ((panelView: View, x: Float, y: Float) -> Boolean)? = null

    fun isCustomPositionEnabled(): Boolean = config.clockPosEnabled || isEditing

    fun readClockBlockGeometry(): ClockBlockGeometry? {
        val npvc = npvcRef?.get() ?: return null
        if (isDozing || darkAmount > 0.35f) return null
        if (!isOnKeyguard(npvc) || isBouncerShowing(npvc)) return null
        val active = config.clockPosEnabled || isEditing
        if (!active) return null

        val container = clockContainerRef?.get() ?: return null
        val clockView = readClockView() ?: return null
        if (!hasNativeBase || !clockView.isAttachedToWindow || clockView.width <= 0 || clockView.height <= 0) {
            return null
        }
        val ctx = hostContextRef?.get() ?: container.context ?: return null
        val (screenW, screenH) = BackdropGeometry.readDisplaySize(ctx)
        if (screenW <= 0 || screenH <= 0) return null

        measureClockVisualRectOnScreen(clockView, tmpVisualRect)
        var blockTop = tmpVisualRect.top
        var blockBottom = tmpVisualRect.bottom

        if (measureComplicationRectOnScreen(container, tmpCompRect)) {
            if (tmpCompRect.top < blockTop) blockTop = tmpCompRect.top
            if (tmpCompRect.bottom > blockBottom) blockBottom = tmpCompRect.bottom
        }

        val safeBounds = computeSafeBounds(ctx, screenW, screenH)
        return ClockBlockGeometry(
            active = true,
            isEditing = isEditing,
            blockTopOnScreen = blockTop,
            blockBottomOnScreen = blockBottom,
            bottomLimitOnScreen = safeBounds.rect.bottom,
            minSafeTopOnScreen = safeBounds.rect.top,
        )
    }

    fun updateConfig(newConfig: BlurConfig) {
        val prev = config
        config = newConfig
        depthController?.setEnabledFlag(newConfig.depthWallpaperEnabled)
        if (prev.clockPosEnabled != newConfig.clockPosEnabled ||
            abs(prev.clockPosXRatio - newConfig.clockPosXRatio) > 0.0005f ||
            abs(prev.clockPosYRatio - newConfig.clockPosYRatio) > 0.0005f ||
            abs(prev.clockPosScale - newConfig.clockPosScale) > 0.005f ||
            prev.lockNotifStackEnabled != newConfig.lockNotifStackEnabled ||
            prev.depthWallpaperEnabled != newConfig.depthWallpaperEnabled
        ) {
            runOnMain {
                applyCurrentPosition()
                if (isEditing && prev.depthWallpaperEnabled != newConfig.depthWallpaperEnabled &&
                    depthController?.isProcessingNow() != true
                ) {
                    overlayRef?.get()?.setDepthEnabled(newConfig.depthWallpaperEnabled)
                    syncOverlayHasChanges()
                }
            }
        }
    }

    fun updateDozing(dozing: Boolean) {
        isDozing = dozing
        if (dozing && isEditing && !pendingEditMode) {
            exitEditMode(save = false)
        }
        runOnMain { applyCurrentPosition() }
    }

    fun updateDarkAmount(amount: Float) {
        darkAmount = amount.coerceIn(0f, 1f)
        if (amount > 0.5f && isEditing && !pendingEditMode) {
            exitEditMode(save = false)
        }
        runOnMain { applyCurrentPosition() }
    }

    fun onKeyguardStateChanged(onKeyguard: Boolean) {
        if (!onKeyguard) {
            if (isEditing) {
                exitEditMode(save = false)
            } else {
                runOnMain { syncDepthOverlay() }
            }
        } else {
            runOnMain {
                maybeEnterPendingEditMode()
                applyCurrentPosition()
                syncDepthOverlay()
            }
        }
    }

    fun onScreenOff() {
        // Do not cancel pendingEditMode on transient lockNow() screen-off while launching the editor.
        if (isEditing && !pendingEditMode) {
            exitEditMode(save = false)
        }
    }

    fun onStackLayoutChanged() {
        runOnMain {
            applyCurrentPosition()
            if (isEditing) refreshOverlayGeometry()
        }
    }

    fun onNativeClockGravityChanged() {
        if (!isCustomPositionEnabled() || isDozing || darkAmount > 0.35f) return
        lastAppliedClockGravity = 0
        runOnMain {
            applyCurrentPosition()
            if (isEditing) refreshOverlayGeometry()
        }
    }

    fun onGroupTransitionStart(expand: Boolean, @Suppress("UNUSED_PARAMETER") finalStackedTop: Int?) {
        groupTransitionActive = true
        stackTransitionProgress = if (expand) 0f else 1f
        runOnMain { applyCurrentPosition() }
    }

    fun onGroupTransitionTick(progress: Float) {
        groupTransitionActive = true
        stackTransitionProgress = progress.coerceIn(0f, 1f)
        runOnMain { applyCurrentPosition() }
    }

    fun onGroupTransitionEnd(expanded: Boolean) {
        groupTransitionActive = false
        stackTransitionProgress = if (expanded) 1f else 0f
        runOnMain { applyCurrentPosition() }
    }

    fun requestEnterEditMode(lockScreenNow: Boolean = false) {
        runOnMain {
            pendingEditMode = true
            clearPendingRetries()

            if (maybeEnterPendingEditMode()) {
                return@runOnMain
            }

            if (lockScreenNow) {
                triggerLockToKeyguard()
            }

            // Poll briefly while Keyguard appears, wakes up, and finishes laying out the clock.
            for (delayMs in longArrayOf(140L, 320L, 580L, 900L, 1300L, 1800L, 2500L)) {
                val r = Runnable {
                    if (!pendingEditMode || isEditing) {
                        clearPendingRetries()
                        return@Runnable
                    }
                    maybeEnterPendingEditMode()
                }
                pendingRetries.add(r)
                retryHandler.postDelayed(r, delayMs)
            }
        }
    }

    private fun clearPendingRetries() {
        for (r in pendingRetries) {
            retryHandler.removeCallbacks(r)
        }
        pendingRetries.clear()
    }

    private fun triggerLockToKeyguard() {
        val npvc = npvcRef?.get()
        if (npvc != null && isOnKeyguard(npvc) && !isDozing && darkAmount <= 0.3f) {
            return
        }

        // Primary: KeyguardViewMediator.doKeyguardLocked(null) — shows Lock Screen with screen ON.
        val mediator = keyguardViewMediatorRef?.get() ?: npvc?.let { findMediatorFromNpvc(it) }
        if (mediator != null) {
            val shown = runCatching {
                val method = findMethodInHierarchy(
                    mediator.javaClass,
                    "doKeyguardLocked",
                    Bundle::class.java,
                ) ?: return@runCatching false
                method.isAccessible = true
                method.invoke(mediator, null)
                true
            }.onFailure {
                logError("KeyguardViewMediator.doKeyguardLocked", it)
            }.getOrDefault(false)
            if (shown) {
                scheduleWakeIfNeeded(delayMs = 160L)
                retryHandler.postDelayed({
                    if (pendingEditMode && !isEditing) {
                        val stillUnlocked = npvcRef?.get()?.let { !isOnKeyguard(it) } ?: true
                        if (stillUnlocked) {
                            triggerWmLockAndWake()
                        }
                    }
                }, 320L)
                return
            }
        }

        // Fallback: WindowManagerService.lockNow(null) + PowerManager.wakeUp().
        triggerWmLockAndWake()
    }

    private fun findMediatorFromNpvc(npvc: Any): Any? {
        for (field in listOf("mKeyguardViewMediator", "mKeyguardStateController")) {
            val candidate = runCatching { XposedHelpers.getObjectField(npvc, field) }.getOrNull()
            if (candidate != null && candidate.javaClass.name.contains("KeyguardViewMediator")) {
                keyguardViewMediatorRef = WeakReference(candidate)
                return candidate
            }
        }
        return null
    }

    private fun triggerWmLockAndWake() {
        val locked = runCatching {
            val wmgClass = Class.forName("android.view.WindowManagerGlobal")
            val wm = wmgClass.getMethod("getWindowManagerService").invoke(null) ?: return@runCatching false
            val lockNow = wm.javaClass.getMethod("lockNow", Bundle::class.java)
            lockNow.invoke(wm, null)
            true
        }.onFailure {
            logError("WindowManagerService.lockNow", it)
        }.getOrDefault(false)

        if (locked) {
            scheduleWakeIfNeeded(delayMs = 260L)
        }
    }

    private fun scheduleWakeIfNeeded(delayMs: Long) {
        retryHandler.postDelayed({
            val ctx = hostContextRef?.get()
                ?: runCatching { AndroidAppHelper.currentApplication() }.getOrNull()
                ?: return@postDelayed
            runCatching {
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return@runCatching
                if (!pm.isInteractive || isDozing) {
                    val wakeUp = pm.javaClass.getMethod(
                        "wakeUp",
                        Long::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        String::class.java,
                    )
                    // PowerManager.WAKE_REASON_APPLICATION = 2
                    wakeUp.invoke(pm, SystemClock.uptimeMillis(), 2, "OneRefined:ClockEditor")
                }
            }.onFailure {
                // Alternate 1-arg wakeUp(long) signature fallback
                runCatching {
                    val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return@runCatching
                    if (!pm.isInteractive || isDozing) {
                        pm.javaClass.getMethod("wakeUp", Long::class.javaPrimitiveType)
                            .invoke(pm, SystemClock.uptimeMillis())
                    }
                }
            }
        }, delayMs)
    }

    fun install(classLoader: ClassLoader?): Boolean {
        if (classLoader == null) return false
        if (hookedLoaders.contains(classLoader)) return true

        val npvcClass = XposedHelpers.findClassIfExists(CLASS_NPVC, classLoader)
        val npvClass = XposedHelpers.findClassIfExists(CLASS_NPV, classLoader)
        val ksvcClass = XposedHelpers.findClassIfExists(CLASS_KSVC, classLoader)
        val mediatorClass = XposedHelpers.findClassIfExists(CLASS_KEYGUARD_VIEW_MEDIATOR, classLoader)
        if (npvcClass == null && ksvcClass == null && mediatorClass == null) return false

        val actualLoader = npvcClass?.classLoader ?: ksvcClass?.classLoader ?: mediatorClass?.classLoader ?: classLoader
        if (hookedLoaders.contains(actualLoader)) {
            hookedLoaders.add(classLoader)
            return true
        }
        hookedLoaders.add(actualLoader)
        hookedLoaders.add(classLoader)

        if (npvcClass != null) hookNpvc(npvcClass)
        if (npvClass != null) hookNpv(npvClass)
        if (ksvcClass != null) hookKsvc(ksvcClass)
        if (mediatorClass != null) hookKeyguardViewMediator(mediatorClass)

        XposedBridge.log(
            "$LOG_TAG: Installed LockClockPositionController hooks " +
                "(npvc=${npvcClass != null}, npv=${npvClass != null}, ksvc=${ksvcClass != null}, mediator=${mediatorClass != null})",
        )
        return true
    }

    private fun hookKeyguardViewMediator(mediatorClass: Class<*>) {
        val methodNames = setOf("start", "onSystemReady", "setupLocked", "doKeyguardLocked")
        val hook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val instance = param.thisObject ?: return
                keyguardViewMediatorRef = WeakReference(instance)
            }
        }
        runCatching {
            XposedBridge.hookAllConstructors(mediatorClass, hook)
            mediatorClass.declaredMethods
                .filter { it.name in methodNames }
                .forEach { method ->
                    runCatching { XposedBridge.hookMethod(method, hook) }
                }
        }
    }

    private fun hookNpvc(npvcClass: Class<*>) {
        runCatching {
            XposedHelpers.findAndHookMethod(
                npvcClass,
                "onFinishInflate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val npvc = param.thisObject ?: return
                        runOnMain { bindNpvc(npvc) }
                    }
                },
            )
        }.onFailure { logError("NPVC.onFinishInflate()", it) }

        runCatching {
            XposedHelpers.findAndHookMethod(
                npvcClass,
                "updateClockAppearance",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val npvc = param.thisObject ?: return
                        runOnMain {
                            bindNpvc(npvc)
                            if (isEditing && (!isOnKeyguard(npvc) || isBouncerShowing(npvc))) {
                                exitEditMode(save = false)
                                return@runOnMain
                            }
                            maybeEnterPendingEditMode()
                            applyCurrentPosition()
                            if (isEditing) refreshOverlayGeometry()
                        }
                    }
                },
            )
        }.onFailure { logError("NPVC.updateClockAppearance()", it) }

        runCatching {
            XposedHelpers.findAndHookMethod(
                npvcClass,
                "isInContentBounds",
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.result != true) return
                        val npvc = param.thisObject ?: return
                        if (!shouldAllowKeyguardSwipeOverride(npvc)) return
                        val inCollapsed = isCollapsedStackActive?.invoke() == true
                        val inExpanded = isExpandedStackActive?.invoke() == true
                        if (!inCollapsed && !inExpanded) return
                        val panelView = panelViewRef?.get() ?: return
                        val x = param.args[0] as? Float ?: return
                        val y = param.args[1] as? Float ?: return
                        val inClockOrWidgets = isPointInClockOrWidgets(panelView, x, y)
                        val inMusic = isPointInVisibleMusic?.invoke(panelView, x, y) == true
                        val inNotif = if (inCollapsed) {
                            isPointInCollapsedStack?.invoke(panelView, x, y) == true
                        } else {
                            isPointInExpandedStack?.invoke(panelView, x, y) == true
                        }
                        val inShortcut = isPointInBottomShortcut(panelView, x, y)
                        if (!inClockOrWidgets && !inMusic && !inNotif && !inShortcut) {
                            param.result = false
                        }
                    }
                },
            )
        }.onFailure { logError("NPVC.isInContentBounds(FF)", it) }

        runCatching {
            XposedHelpers.findAndHookMethod(
                npvcClass,
                "isInFaceWidgetContainer",
                MotionEvent::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.result != true) return
                        val npvc = param.thisObject ?: return
                        if (!shouldAllowKeyguardSwipeOverride(npvc)) return
                        val ev = param.args[0] as? MotionEvent ?: return
                        val panelView = panelViewRef?.get() ?: return
                        val inClockOrWidgets = isPointInClockOrWidgets(panelView, ev.x, ev.y)
                        val inMusic = isPointInVisibleMusic?.invoke(panelView, ev.x, ev.y) == true
                        if (inClockOrWidgets || inMusic) return
                        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                            runCatching {
                                XposedHelpers.setBooleanField(npvc, "mIsFaceWidgetOnTouchDown", false)
                            }
                        }
                        param.result = false
                    }
                },
            )
        }.onFailure { logError("NPVC.isInFaceWidgetContainer(MotionEvent)", it) }

        runCatching {
            XposedHelpers.findAndHookMethod(
                npvcClass,
                "isTouchOnEmptyArea",
                MotionEvent::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.result == true) return
                        val npvc = param.thisObject ?: return
                        if (!shouldAllowKeyguardSwipeOverride(npvc)) return
                        val inCollapsed = isCollapsedStackActive?.invoke() == true
                        val inExpanded = isExpandedStackActive?.invoke() == true
                        if (!inCollapsed && !inExpanded) return
                        val ev = param.args[0] as? MotionEvent ?: return
                        val panelView = panelViewRef?.get() ?: return
                        val inClockOrWidgets = isPointInClockOrWidgets(panelView, ev.x, ev.y)
                        val inMusic = isPointInVisibleMusic?.invoke(panelView, ev.x, ev.y) == true
                        val inNotif = if (inCollapsed) {
                            isPointInCollapsedStack?.invoke(panelView, ev.x, ev.y) == true
                        } else {
                            isPointInExpandedStack?.invoke(panelView, ev.x, ev.y) == true
                        }
                        if (inClockOrWidgets || inMusic || inNotif) return
                        val inShortcut = isPointInBottomShortcut(panelView, ev.x, ev.y)
                        if (inShortcut) return

                        val allowBottomSwipe = inExpanded || isPointAboveBottomArea(panelView, ev.y)
                        if (allowBottomSwipe) {
                            param.result = true
                        }
                    }
                },
            )
        }.onFailure { logError("NPVC.isTouchOnEmptyArea(MotionEvent)", it) }
    }

    private fun shouldAllowKeyguardSwipeOverride(npvc: Any): Boolean {
        return !isEditing &&
            !isDozing &&
            darkAmount <= 0.35f &&
            isOnKeyguard(npvc) &&
            !isBouncerShowing(npvc)
    }

    private fun isPointInClockOrWidgets(panelView: View, x: Float, y: Float): Boolean {
        val container = clockContainerRef?.get() ?: return false
        val clockView = readClockView() ?: return false
        if (!clockView.isAttachedToWindow || clockView.width <= 0 || clockView.height <= 0) {
            return false
        }
        panelView.getLocationOnScreen(tmpLoc)
        val screenX = x + tmpLoc[0]
        val screenY = y + tmpLoc[1]
        val pad = 4f * panelView.resources.displayMetrics.density

        measureClockVisualRectOnScreen(clockView, tmpVisualRect)
        if (screenX >= tmpVisualRect.left - pad &&
            screenX <= tmpVisualRect.right + pad &&
            screenY >= tmpVisualRect.top - pad &&
            screenY <= tmpVisualRect.bottom + pad
        ) {
            return true
        }
        if (measureComplicationRectOnScreen(container, tmpCompRect)) {
            if (screenX >= tmpCompRect.left - pad &&
                screenX <= tmpCompRect.right + pad &&
                screenY >= tmpCompRect.top - pad &&
                screenY <= tmpCompRect.bottom + pad
            ) {
                return true
            }
        }
        return false
    }

    private fun isPointAboveBottomArea(panelView: View, y: Float): Boolean {
        val ctx = hostContextRef?.get() ?: panelView.context ?: return false
        val (_, screenH) = BackdropGeometry.readDisplaySize(ctx)
        if (screenH <= 0) return false
        panelView.getLocationOnScreen(tmpLoc)
        val screenY = y + tmpLoc[1]
        val bottomExclusionTop = readOwnerInfoTopOnScreen(screenH, ctx.resources.displayMetrics.density)
        return screenY < bottomExclusionTop
    }

    private fun isPointInBottomShortcut(panelView: View, x: Float, y: Float): Boolean {
        val bottomArea = bottomAreaRef?.get()
        if (bottomArea == null || !bottomArea.isAttachedToWindow) {
            return !isPointAboveBottomArea(panelView, y)
        }
        val panelW = panelView.width.toFloat().coerceAtLeast(1f)
        val pad = 8f * panelView.resources.displayMetrics.density
        panelView.getLocationOnScreen(tmpLoc)
        val screenX = x + tmpLoc[0]
        val screenY = y + tmpLoc[1]

        fun hitsShortcut(view: View, depth: Int): Boolean {
            if (depth > 6 || view.visibility != View.VISIBLE || view.alpha <= 0.05f) return false
            if (view.id == ID_INDICATION_AREA || view.id == ID_INDICATION_UPPER_TEXT) return false
            if (view.width > 0 && view.height > 0 && view.width < panelW * 0.4f) {
                val isShortcut = view.javaClass.name.contains("Affordance", ignoreCase = true) ||
                    view.isClickable
                if (isShortcut) {
                    view.getLocationOnScreen(tmpWinLoc)
                    val l = tmpWinLoc[0].toFloat() - pad
                    val t = tmpWinLoc[1].toFloat() - pad
                    val r = tmpWinLoc[0].toFloat() + view.width + pad
                    val b = tmpWinLoc[1].toFloat() + view.height + pad
                    if (screenX in l..r && screenY in t..b) return true
                }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    if (hitsShortcut(view.getChildAt(i), depth + 1)) return true
                }
            }
            return false
        }
        return hitsShortcut(bottomArea, 0)
    }

    private fun hookNpv(npvClass: Class<*>) {
        runCatching {
            XposedHelpers.findAndHookMethod(
                npvClass,
                "onInterceptTouchEvent",
                MotionEvent::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (isEditing && param.thisObject === panelViewRef?.get()) {
                            param.result = false
                        }
                    }
                },
            )
        }.onFailure { logError("NPV.onInterceptTouchEvent(MotionEvent)", it) }
    }

    private fun hookKsvc(ksvcClass: Class<*>) {
        runCatching {
            XposedHelpers.findAndHookMethod(
                ksvcClass,
                "updatePosition",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                java.util.List::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val ksvc = param.thisObject ?: return
                        val clockX = param.args[0] as? Int ?: 0
                        val clockY = param.args[1] as? Int ?: 0
                        val posList = param.args[3] as? List<*>
                        runOnMain {
                            statusViewControllerRef = WeakReference(ksvc)
                            captureClockContainerAndNativeBase(ksvc, clockX, clockY, posList)
                            applyCurrentPosition()
                            if (isEditing) refreshOverlayGeometry()
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardStatusViewController.updatePosition", it) }
    }

    private fun bindNpvc(npvc: Any) {
        npvcRef = WeakReference(npvc)
        val panelView = runCatching {
            XposedHelpers.getObjectField(npvc, "mView") as? FrameLayout
        }.getOrNull()
        if (panelView != null) {
            panelViewRef = WeakReference(panelView)
            val appCtx = panelView.context.applicationContext ?: panelView.context
            hostContextRef = WeakReference(appCtx)
            onHostContextBound?.invoke(appCtx)
        }
        runCatching {
            XposedHelpers.getObjectField(npvc, "mKeyguardBottomArea") as? View
        }.getOrNull()?.let { bottomAreaRef = WeakReference(it) }
        runCatching {
            XposedHelpers.getObjectField(npvc, "mKeyguardStatusViewController")
        }.getOrNull()?.let { statusViewControllerRef = WeakReference(it) }
    }

    private fun captureClockContainerAndNativeBase(
        ksvc: Any,
        clockX: Int,
        clockY: Int,
        posList: List<*>?,
    ) {
        val wrapper = runCatching {
            XposedHelpers.getObjectField(ksvc, "mKeyguardStatusBase")
        }.getOrNull() ?: return

        val contentsList = runCatching {
            XposedHelpers.getObjectField(wrapper, "mContentsContainerList") as? List<*>
        }.getOrNull()

        val useList = contentsList != null && contentsList.size > 1 &&
            posList != null && contentsList.size == posList.size

        val container = if (useList) {
            contentsList?.getOrNull(0) as? View
        } else {
            runCatching {
                XposedHelpers.getObjectField(wrapper, "mFaceWidgetContainer") as? View
            }.getOrNull()
        } ?: return

        if (clockContainerRef?.get() !== container) {
            clearLastValidContainerPos()
        }
        clockContainerRef = WeakReference(container)
        val point0 = if (useList) posList?.getOrNull(0) as? Point else null
        nativeContainerX = (point0?.x ?: clockX).toFloat()
        nativeContainerY = (point0?.y ?: clockY).toFloat()
        hasNativeBase = true
    }

    private fun clearLastValidContainerPos() {
        hasLastValidContainerPos = false
        lastValidContainerViewRef = null
        lastValidScreenW = 0
        lastValidScreenH = 0
    }

    private fun recordLastValidContainerPos(
        container: View,
        xRatio: Float,
        yRatio: Float,
        targetScale: Float,
        screenW: Int,
        screenH: Int,
    ) {
        if (!container.x.isFinite() || !container.y.isFinite()) return
        lastValidContainerViewRef = WeakReference(container)
        lastValidContainerX = container.x
        lastValidContainerY = container.y
        lastValidXRatio = xRatio
        lastValidYRatio = yRatio
        lastValidScale = targetScale
        lastValidScreenW = screenW
        lastValidScreenH = screenH
        hasLastValidContainerPos = true
    }

    private fun pinToLastValidPositionIfMatching(
        container: View,
        clockView: View,
        xRatio: Float,
        yRatio: Float,
        targetScale: Float,
    ) {
        if (!hasLastValidContainerPos) return
        if (lastValidContainerViewRef?.get() !== container) return
        val ctx = hostContextRef?.get() ?: container.context
        if (ctx != null) {
            val (screenW, screenH) = BackdropGeometry.readDisplaySize(ctx)
            if (screenW != lastValidScreenW || screenH != lastValidScreenH) {
                clearLastValidContainerPos()
                return
            }
        }
        val yMatch = (yRatio < 0f && lastValidYRatio < 0f) || abs(lastValidYRatio - yRatio) <= 0.001f
        if (abs(lastValidXRatio - xRatio) > 0.001f || !yMatch || abs(lastValidScale - targetScale) > 0.005f) {
            return
        }
        if (abs(container.x - lastValidContainerX) > 0.25f) container.x = lastValidContainerX
        if (abs(container.y - lastValidContainerY) > 0.25f) container.y = lastValidContainerY
        syncComplicationVerticalGap(container, clockView)
    }

    private fun maybeEnterPendingEditMode(): Boolean {
        if (!pendingEditMode || isEditing) return isEditing
        val npvc = npvcRef?.get() ?: return false
        val panelView = panelViewRef?.get() ?: return false
        if (!panelView.isAttachedToWindow) return false
        if (!isOnKeyguard(npvc) || isDozing || darkAmount > 0.3f || isBouncerShowing(npvc)) return false

        val clockView = readClockView() ?: return false
        if (!clockView.isAttachedToWindow || clockView.width <= 0 || clockView.height <= 0) return false

        pendingEditMode = false
        clearPendingRetries()
        enterEditMode(npvc, panelView)
        return true
    }

    private fun enterEditMode(npvc: Any, panelView: FrameLayout) {
        if (isEditing) return
        isEditing = true
        preEditEnabled = config.clockPosEnabled
        preEditXRatio = config.clockPosXRatio
        preEditYRatio = config.clockPosYRatio
        preEditScale = config.clockPosScale
        preEditDepthEnabled = config.depthWallpaperEnabled
        editXRatio = config.clockPosXRatio
        editYRatio = config.clockPosYRatio
        editScale = config.clockPosScale.coerceIn(
            PrefsContract.MIN_CLOCK_POS_SCALE,
            PrefsContract.MAX_CLOCK_POS_SCALE,
        )

        savedTouchDisabled = runCatching {
            XposedHelpers.getBooleanField(npvc, "mTouchDisabled")
        }.getOrNull() ?: false
        runCatching { XposedHelpers.setBooleanField(npvc, "mTouchDisabled", true) }

        val ctx = panelView.context
        val isVi = Locale.getDefault().language.equals("vi", ignoreCase = true)
        val overlay = LockClockPositionOverlay(
            context = ctx,
            isVietnamese = isVi,
            onDragStart = { /* keep live dragging smooth */ },
            onDragTo = { targetLeft, targetTop ->
                handleOverlayDrag(targetLeft, targetTop)
            },
            onDragEnd = {
                refreshOverlayGeometry()
            },
            onResizeTo = { targetScale, anchorLeft, anchorTop ->
                handleOverlayResize(targetScale, anchorLeft, anchorTop)
            },
            onResizeEnd = {
                refreshOverlayGeometry()
            },
            onToggleDepth = {
                handleToggleDepth(panelView, isVi)
            },
            onCancelDepthProcessing = {
                handleCancelDepthProcessing()
            },
            onReset = {
                editXRatio = PrefsContract.DEFAULT_CLOCK_POS_X_RATIO
                editYRatio = PrefsContract.DEFAULT_CLOCK_POS_Y_RATIO
                editScale = PrefsContract.DEFAULT_CLOCK_POS_SCALE
                applyTransformToClock(editXRatio, editYRatio, editScale, blendToTop = 0f, forceApply = true)
                syncOverlayHasChanges()
                panelView.post { refreshOverlayGeometry() }
            },
            onCancel = {
                exitEditMode(save = false)
            },
            onDone = {
                exitEditMode(save = true)
            },
            blurredBgProvider = blurredBgProvider,
        )
        overlay.setDepthEnabled(config.depthWallpaperEnabled)
        overlay.setHasChanges(false)
        overlayRef = WeakReference(overlay)
        panelView.addView(
            overlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        applyTransformToClock(editXRatio, editYRatio, editScale, blendToTop = 0f, forceApply = true)
        panelView.post { refreshOverlayGeometry() }
    }

    private fun handleToggleDepth(panelView: FrameLayout, isVi: Boolean) {
        val controller = depthController ?: return
        val overlay = overlayRef?.get() ?: return
        if (controller.isProcessingNow()) return

        if (config.depthWallpaperEnabled) {
            val updated = config.copy(depthWallpaperEnabled = false)
            config = updated
            controller.setEnabledFlag(false)
            overlay.setDepthEnabled(false)
            syncOverlayHasChanges()
            persistDepthEnabledAsync(false)
            syncDepthOverlay()
            return
        }

        val ctx = hostContextRef?.get() ?: panelView.context
        overlay.setDepthProcessing(true)
        controller.generateAsync(ctx) { status ->
            val currentOverlay = overlayRef?.get()
            if (status == PrefsContract.DEPTH_STATUS_OK) {
                val updated = config.copy(depthWallpaperEnabled = true)
                config = updated
                controller.setEnabledFlag(true)
                persistDepthEnabledAsync(true)
                currentOverlay?.setDepthProcessing(false)
                currentOverlay?.setDepthEnabled(true)
                syncOverlayHasChanges()
                syncDepthOverlay()
            } else {
                controller.setEnabledFlag(false)
                currentOverlay?.setDepthProcessing(false)
                currentOverlay?.setDepthEnabled(false)
                val msg = if (status == PrefsContract.DEPTH_STATUS_NO_SUBJECT) {
                    if (isVi) "Không tìm thấy chủ thể nổi bật" else "No clear subject found"
                } else {
                    if (isVi) "Không thể tạo Hình nền chiều sâu" else "Could not create Depth wallpaper"
                }
                currentOverlay?.showDepthStatusBriefly(msg)
                syncDepthOverlay()
            }
        }
    }

    private fun handleCancelDepthProcessing() {
        depthController?.cancelProcessing()
        overlayRef?.get()?.setDepthProcessing(false)
        overlayRef?.get()?.setDepthEnabled(config.depthWallpaperEnabled)
        syncDepthOverlay()
    }

    private fun exitEditMode(save: Boolean) {
        if (!isEditing) return
        isEditing = false

        depthController?.cancelProcessing()

        val overlay = overlayRef?.get()
        overlayRef = null
        if (overlay != null) {
            overlay.setDepthProcessing(false)
            (overlay.parent as? ViewGroup)?.removeView(overlay)
        }

        npvcRef?.get()?.let { npvc ->
            runCatching { XposedHelpers.setBooleanField(npvc, "mTouchDisabled", savedTouchDisabled) }
        }

        if (save) {
            val newX = editXRatio.coerceIn(0f, 1f)
            val newY = if (editYRatio < 0f) -1f else editYRatio.coerceIn(0f, 1f)
            val newScale = editScale.coerceIn(
                PrefsContract.MIN_CLOCK_POS_SCALE,
                PrefsContract.MAX_CLOCK_POS_SCALE,
            )
            val updated = config.copy(
                clockPosEnabled = true,
                clockPosXRatio = newX,
                clockPosYRatio = newY,
                clockPosScale = newScale,
            )
            config = updated
            persistClockPositionAsync(enabled = true, xRatio = newX, yRatio = newY, scale = newScale)
        } else {
            val depthChanged = config.depthWallpaperEnabled != preEditDepthEnabled
            config = config.copy(
                clockPosEnabled = preEditEnabled,
                clockPosXRatio = preEditXRatio,
                clockPosYRatio = preEditYRatio,
                clockPosScale = preEditScale,
                depthWallpaperEnabled = preEditDepthEnabled,
            )
            if (depthChanged) {
                depthController?.setEnabledFlag(preEditDepthEnabled)
                persistDepthEnabledAsync(preEditDepthEnabled)
            }
        }
        applyCurrentPosition()
    }

    private fun hasUnsavedEditorChanges(): Boolean {
        val xChanged = abs(editXRatio - preEditXRatio) > 0.002f
        val yChanged = when {
            (editYRatio < 0f) != (preEditYRatio < 0f) -> true
            editYRatio < 0f && preEditYRatio < 0f -> false
            else -> abs(editYRatio - preEditYRatio) > 0.002f
        }
        val scaleChanged = abs(editScale - preEditScale) > 0.005f
        val depthChanged = config.depthWallpaperEnabled != preEditDepthEnabled
        return xChanged || yChanged || scaleChanged || depthChanged
    }

    private fun syncOverlayHasChanges() {
        overlayRef?.get()?.setHasChanges(hasUnsavedEditorChanges())
    }

    private fun handleOverlayDrag(targetClockLeft: Float, targetClockTop: Float) {
        val ctx = hostContextRef?.get() ?: panelViewRef?.get()?.context ?: return
        val container = clockContainerRef?.get() ?: return
        val clockView = readClockView() ?: return
        if (!hasNativeBase) return

        val (screenW, screenH) = BackdropGeometry.readDisplaySize(ctx)
        if (screenW <= 0 || screenH <= 0) return

        syncComplicationVerticalGap(container, clockView)
        measureClockVisualRectOnScreen(clockView, tmpVisualRect)
        val clockW = tmpVisualRect.width().coerceAtLeast(1f)
        val clockH = tmpVisualRect.height().coerceAtLeast(1f)
        val safeBounds = computeSafeBounds(ctx, screenW, screenH)
        val extents = measureClockVerticalExtents(container, tmpVisualRect)

        val minLeft = safeBounds.rect.left
        val maxLeft = safeBounds.rect.right - clockW
        val minTop = safeBounds.rect.top + extents.extraAboveClock
        val maxTop = maxOf(minTop, safeBounds.rect.bottom - clockH - extents.extraBelowClock)

        val clampedLeft = if (maxLeft >= minLeft) {
            targetClockLeft.coerceIn(minLeft, maxLeft)
        } else {
            (safeBounds.rect.left + safeBounds.rect.right - clockW) * 0.5f
        }
        val clampedTop = targetClockTop.coerceIn(minTop, maxTop)

        editXRatio = if (maxLeft > minLeft + 0.5f) {
            ((clampedLeft - minLeft) / (maxLeft - minLeft)).coerceIn(0f, 1f)
        } else {
            0.5f
        }
        editYRatio = if (maxTop > minTop + 0.5f) {
            ((clampedTop - minTop) / (maxTop - minTop)).coerceIn(0f, 1f)
        } else {
            0f
        }

        moveContainerSoClockLandsAt(container, tmpVisualRect, clampedLeft, clampedTop)
        lastDraggedTargetLeft = clampedLeft
        lastDraggedTargetTop = clampedTop

        val visualCenterX = clampedLeft + clockW * 0.5f
        val targetGravity = computeTargetGravity(visualCenterX, screenW, ctx.resources.displayMetrics.density, blendToTop = 0f)
        val gravityChanged = applyClockGravity(clockView, targetGravity)
        tmpVisualRect.offsetTo(clampedLeft, clampedTop)
        alignComplicationContainer(container, tmpVisualRect, targetGravity, safeBounds.rect)
        if (gravityChanged) {
            schedulePostGravityResync(container, clockView)
        }
        syncOverlayHasChanges()
        refreshOverlayGeometry()
        onClockGeometryChanged?.invoke()
    }

    private fun handleOverlayResize(targetScale: Float, anchorClockLeft: Float, anchorClockTop: Float) {
        val ctx = hostContextRef?.get() ?: panelViewRef?.get()?.context ?: return
        val container = clockContainerRef?.get() ?: return
        val clockView = readClockView() ?: return
        if (!hasNativeBase || clockView.width <= 0 || clockView.height <= 0) return

        val (screenW, screenH) = BackdropGeometry.readDisplaySize(ctx)
        if (screenW <= 0 || screenH <= 0) return

        val safeBounds = computeSafeBounds(ctx, screenW, screenH)
        val maxAllowedScale = computeMaxScaleForBounds(container, clockView, safeBounds.rect)
        val clampedScale = targetScale.coerceIn(PrefsContract.MIN_CLOCK_POS_SCALE, maxAllowedScale)
        editScale = clampedScale

        applyClockScale(clockView, clampedScale)
        syncComplicationVerticalGap(container, clockView)
        measureClockVisualRectOnScreen(clockView, tmpVisualRect)
        val extents = measureClockVerticalExtents(container, tmpVisualRect)

        val scaledW = tmpVisualRect.width().coerceAtLeast(1f)
        val scaledH = tmpVisualRect.height().coerceAtLeast(1f)
        val minLeft = safeBounds.rect.left
        val maxLeft = safeBounds.rect.right - scaledW
        val minTop = safeBounds.rect.top + extents.extraAboveClock
        val maxTop = maxOf(minTop, safeBounds.rect.bottom - scaledH - extents.extraBelowClock)

        val clampedLeft = if (maxLeft >= minLeft) {
            anchorClockLeft.coerceIn(minLeft, maxLeft)
        } else {
            (safeBounds.rect.left + safeBounds.rect.right - scaledW) * 0.5f
        }
        val clampedTop = anchorClockTop.coerceIn(minTop, maxTop)

        editXRatio = if (maxLeft > minLeft + 0.5f) {
            ((clampedLeft - minLeft) / (maxLeft - minLeft)).coerceIn(0f, 1f)
        } else {
            0.5f
        }
        editYRatio = if (maxTop > minTop + 0.5f) {
            ((clampedTop - minTop) / (maxTop - minTop)).coerceIn(0f, 1f)
        } else {
            0f
        }

        moveContainerSoClockLandsAt(container, tmpVisualRect, clampedLeft, clampedTop)
        lastDraggedTargetLeft = clampedLeft
        lastDraggedTargetTop = clampedTop

        val visualCenterX = clampedLeft + scaledW * 0.5f
        val targetGravity = computeTargetGravity(visualCenterX, screenW, ctx.resources.displayMetrics.density, blendToTop = 0f)
        val gravityChanged = applyClockGravity(clockView, targetGravity)
        tmpVisualRect.offsetTo(clampedLeft, clampedTop)
        alignComplicationContainer(container, tmpVisualRect, targetGravity, safeBounds.rect)
        if (gravityChanged) {
            schedulePostGravityResync(container, clockView)
        }
        syncOverlayHasChanges()
        refreshOverlayGeometry()
        onClockGeometryChanged?.invoke()
    }

    private fun applyCurrentPosition() {
        val container = clockContainerRef?.get() ?: return
        if (!hasNativeBase) return

        if (isEditing) {
            applyTransformToClock(editXRatio, editYRatio, editScale, blendToTop = 0f, forceApply = true)
            syncDepthOverlay()
            return
        }

        if (!config.clockPosEnabled || isDozing || darkAmount > 0.35f) {
            clearLastValidContainerPos()
            restoreNativeContainer(container)
            readClockView()?.let {
                restoreClockScale(it)
                restoreClockGravityAndWidgets(container, it)
            }
            syncDepthOverlay()
            onClockGeometryChanged?.invoke()
            return
        }

        // During an active expand/collapse animation, always follow stackTransitionProgress
        // instead of snapping straight to 1f when stackUserExpanded flips early.
        val expandBlend = if (groupTransitionActive) {
            stackTransitionProgress.coerceIn(0f, 1f)
        } else if (isStackExpanded()) {
            1f
        } else {
            stackTransitionProgress.coerceIn(0f, 1f)
        }

        applyTransformToClock(
            xRatio = config.clockPosXRatio,
            yRatio = config.clockPosYRatio,
            targetScale = config.clockPosScale,
            blendToTop = expandBlend,
            forceApply = false,
        )
        syncDepthOverlay(expandBlend = expandBlend)
    }

    private fun syncDepthOverlay(expandBlend: Float = computeCurrentExpandBlend()) {
        val controller = depthController ?: return
        val panelView = panelViewRef?.get() ?: return
        val npvc = npvcRef?.get()
        val visible = npvc != null &&
            !isDozing &&
            darkAmount <= 0.35f &&
            isOnKeyguard(npvc) &&
            !isBouncerShowing(npvc)
        val alpha = if (isEditing) {
            1f
        } else {
            ((1f - darkAmount) * (1f - expandBlend * 0.85f)).coerceIn(0f, 1f)
        }
        controller.syncOverlay(
            panelView = panelView,
            clockView = readClockView(),
            visible = visible,
            alpha = alpha,
        )
    }

    private fun computeCurrentExpandBlend(): Float {
        return when {
            groupTransitionActive -> stackTransitionProgress.coerceIn(0f, 1f)
            isStackExpanded() -> 1f
            else -> stackTransitionProgress.coerceIn(0f, 1f)
        }
    }

    private fun applyTransformToClock(
        xRatio: Float,
        yRatio: Float,
        targetScale: Float,
        blendToTop: Float,
        forceApply: Boolean,
    ) {
        val container = clockContainerRef?.get() ?: return
        val clockView = readClockView() ?: return
        val ctx = hostContextRef?.get() ?: container.context ?: return
        if (!hasNativeBase || clockView.width <= 0 || clockView.height <= 0) return

        val ancestorOffset = if (!isEditing) {
            readUnshiftedAncestorOffsetOrNull(container, clockView) ?: run {
                if (config.clockPosEnabled && !isDozing && darkAmount <= 0.35f) {
                    pinToLastValidPositionIfMatching(container, clockView, xRatio, yRatio, targetScale)
                }
                return
            }
        } else {
            0f to 0f
        }

        val (screenW, screenH) = BackdropGeometry.readDisplaySize(ctx)
        if (screenW <= 0 || screenH <= 0) return

        val safeBounds = computeSafeBounds(ctx, screenW, screenH)
        val baseScale = if (isEditing) {
            val maxAllowedScale = computeMaxScaleForBounds(container, clockView, safeBounds.rect)
            targetScale.coerceIn(PrefsContract.MIN_CLOCK_POS_SCALE, maxAllowedScale)
        } else {
            targetScale.coerceIn(PrefsContract.MIN_CLOCK_POS_SCALE, PrefsContract.MAX_CLOCK_POS_SCALE)
        }
        // Gently ease oversized clocks back toward <= 1.0x when notifications expand.
        val expandedScale = min(baseScale, 1f)
        val effectiveScale = if (blendToTop > 0.001f) {
            lerp(baseScale, expandedScale, blendToTop)
        } else {
            baseScale
        }

        if (!forceApply &&
            yRatio < 0f &&
            abs(xRatio - 0.5f) <= 0.005f &&
            abs(effectiveScale - 1f) <= 0.01f &&
            blendToTop <= 0.001f
        ) {
            clearLastValidContainerPos()
            restoreClockScale(clockView)
            restoreClockGravityAndWidgets(container, clockView)
            restoreNativeContainer(container)
            onClockGeometryChanged?.invoke()
            return
        }

        applyClockScale(clockView, effectiveScale)
        syncComplicationVerticalGap(container, clockView)
        measureClockVisualRectOnScreen(clockView, tmpVisualRect)
        tmpVisualRect.offset(-ancestorOffset.first, -ancestorOffset.second)
        val extents = measureClockVerticalExtents(container, tmpVisualRect)

        val clockW = tmpVisualRect.width().coerceAtLeast(1f)
        val clockH = tmpVisualRect.height().coerceAtLeast(1f)

        val minLeft = safeBounds.rect.left
        val maxLeft = safeBounds.rect.right - clockW
        val minTop = safeBounds.rect.top + extents.extraAboveClock
        val maxTop = maxOf(minTop, safeBounds.rect.bottom - clockH - extents.extraBelowClock)

        val customLeft = if (maxLeft >= minLeft) {
            minLeft + xRatio.coerceIn(0f, 1f) * (maxLeft - minLeft)
        } else {
            (safeBounds.rect.left + safeBounds.rect.right - clockW) * 0.5f
        }
        val customTop = if (yRatio >= 0f) {
            minTop + yRatio.coerceIn(0f, 1f) * (maxTop - minTop)
        } else {
            tmpVisualRect.top.coerceIn(minTop, maxTop)
        }

        val fixedCenterLeft = (screenW - clockW) * 0.5f
        val finalLeft = if (blendToTop > 0.001f) {
            lerp(customLeft, fixedCenterLeft, blendToTop)
        } else {
            customLeft
        }
        val finalTop = if (blendToTop > 0.001f) {
            lerp(customTop, minTop, blendToTop)
        } else {
            customTop
        }

        val clampedLeft = if (maxLeft >= minLeft) {
            finalLeft.coerceIn(minLeft, maxLeft)
        } else {
            (safeBounds.rect.left + safeBounds.rect.right - clockW) * 0.5f
        }
        val clampedTop = finalTop.coerceIn(minTop, maxTop)

        moveContainerSoClockLandsAt(container, tmpVisualRect, clampedLeft, clampedTop)
        if (!isEditing) {
            recordLastValidContainerPos(container, xRatio, yRatio, targetScale, screenW, screenH)
        }
        val visualCenterX = clampedLeft + clockW * 0.5f
        val targetGravity = computeTargetGravity(visualCenterX, screenW, ctx.resources.displayMetrics.density, blendToTop)
        val gravityChanged = applyClockGravity(clockView, targetGravity)
        tmpVisualRect.offsetTo(clampedLeft, clampedTop)
        alignComplicationContainer(container, tmpVisualRect, targetGravity, safeBounds.rect)
        if (gravityChanged) {
            schedulePostGravityResync(container, clockView)
        }
        onClockGeometryChanged?.invoke()
    }

    private fun computeTargetGravity(
        visualCenterX: Float,
        screenW: Int,
        density: Float,
        blendToTop: Float,
    ): Int {
        if (blendToTop > 0.5f) return Gravity.CENTER_HORIZONTAL
        val centerDeadZone = CENTER_SNAP_DP * density
        val screenCenter = screenW * 0.5f
        return when {
            abs(visualCenterX - screenCenter) <= centerDeadZone -> Gravity.CENTER_HORIZONTAL
            visualCenterX < screenCenter -> Gravity.START
            else -> Gravity.END
        }
    }

    private fun applyClockGravity(clockView: View, gravity: Int): Boolean {
        val lp = clockView.layoutParams as? FrameLayout.LayoutParams
        if (savedOriginalClockGravity == null && lp != null) {
            savedOriginalClockGravity = lp.gravity
        }
        if (lastAppliedClockGravity == gravity && (lp == null || lp.gravity == gravity)) {
            return false
        }
        lastAppliedClockGravity = gravity

        runCatching {
            val method = findMethodInHierarchy(
                clockView.javaClass,
                "setClockGravity",
                Int::class.javaPrimitiveType!!,
            )
            if (method != null) {
                method.isAccessible = true
                method.invoke(clockView, gravity)
            }
        }

        if (lp != null && lp.gravity != gravity) {
            lp.gravity = gravity
            clockView.layoutParams = lp
        }
        clockView.requestLayout()
        return true
    }

    private fun schedulePostGravityResync(container: View, clockView: View) {
        if (alignmentPostPending) return
        alignmentPostPending = true
        clockView.post {
            alignmentPostPending = false
            val ctx = hostContextRef?.get() ?: container.context ?: return@post
            val (screenW, screenH) = BackdropGeometry.readDisplaySize(ctx)
            if (screenW <= 0 || screenH <= 0) return@post
            val safeBounds = computeSafeBounds(ctx, screenW, screenH)

            if (isEditing) {
                syncComplicationVerticalGap(container, clockView)
                measureClockVisualRectOnScreen(clockView, tmpVisualRect)
                val extents = measureClockVerticalExtents(container, tmpVisualRect)
                val clockW = tmpVisualRect.width().coerceAtLeast(1f)
                val clockH = tmpVisualRect.height().coerceAtLeast(1f)
                val minLeft = safeBounds.rect.left
                val maxLeft = safeBounds.rect.right - clockW
                val minTop = safeBounds.rect.top + extents.extraAboveClock
                val maxTop = maxOf(minTop, safeBounds.rect.bottom - clockH - extents.extraBelowClock)
                val keepLeft = if (maxLeft >= minLeft) {
                    lastDraggedTargetLeft.coerceIn(minLeft, maxLeft)
                } else {
                    (safeBounds.rect.left + safeBounds.rect.right - clockW) * 0.5f
                }
                val keepTop = lastDraggedTargetTop.coerceIn(minTop, maxTop)
                moveContainerSoClockLandsAt(container, tmpVisualRect, keepLeft, keepTop)
                tmpVisualRect.offsetTo(keepLeft, keepTop)
                val gravity = lastAppliedClockGravity.takeIf { it != 0 } ?: Gravity.CENTER_HORIZONTAL
                alignComplicationContainer(container, tmpVisualRect, gravity, safeBounds.rect)
                refreshOverlayGeometry()
                onClockGeometryChanged?.invoke()
            } else if (config.clockPosEnabled && !isDozing && darkAmount <= 0.35f) {
                val ancestorOffset = readUnshiftedAncestorOffsetOrNull(container, clockView) ?: run {
                    pinToLastValidPositionIfMatching(
                        container,
                        clockView,
                        config.clockPosXRatio,
                        config.clockPosYRatio,
                        config.clockPosScale,
                    )
                    return@post
                }
                syncComplicationVerticalGap(container, clockView)
                measureClockVisualRectOnScreen(clockView, tmpVisualRect)
                tmpVisualRect.offset(-ancestorOffset.first, -ancestorOffset.second)
                val gravity = lastAppliedClockGravity.takeIf { it != 0 } ?: Gravity.CENTER_HORIZONTAL
                alignComplicationContainer(container, tmpVisualRect, gravity, safeBounds.rect)
                onClockGeometryChanged?.invoke()
            }
        }
    }

    /**
     * Returns accumulated ancestor `(translationX, translationY)` for small resting offsets
     * (e.g. burn-in shifts), or `null` when an unlock/bouncer/swipe-up transition is actively
     * displacing, fading, or scaling an ancestor (so we never bake transient offsets into `container.y`).
     */
    private fun readUnshiftedAncestorOffsetOrNull(container: View, clockView: View): Pair<Float, Float>? {
        val npvc = npvcRef?.get()
        if (npvc != null && isBouncerShowing(npvc)) return null
        if (container.alpha < 0.95f) return null
        if (abs(clockView.translationY) > 1f) return null

        var sumTx = 0f
        var sumTy = 0f
        var p = container.parent
        while (p is View) {
            if (p.alpha < 0.95f ||
                abs(p.scaleX - 1f) > 0.01f ||
                abs(p.scaleY - 1f) > 0.01f
            ) {
                return null
            }
            sumTx += p.translationX
            sumTy += p.translationY
            p = p.parent
        }
        val density = container.resources.displayMetrics.density
        val maxRestingShiftPx = 12f * density
        if (abs(sumTy) > maxRestingShiftPx || abs(sumTx) > maxRestingShiftPx) {
            return null
        }
        return sumTx to sumTy
    }

    private fun findComplicationContainer(container: View): ViewGroup? {
        val cached = complicationContainerRef?.get()
        if (cached != null && cached.isAttachedToWindow) {
            return cached
        }
        val byId = container.findViewById<ViewGroup>(ID_COMPLICATION_CONTAINER)
        if (byId != null) {
            complicationContainerRef = WeakReference(byId)
            return byId
        }
        val found = findViewByClassName(container, "ComplicationContainer") as? ViewGroup
        if (found != null) {
            complicationContainerRef = WeakReference(found)
        }
        return found
    }

    private fun findViewByClassName(root: View, namePart: String): View? {
        if (root.javaClass.name.contains(namePart)) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val child = root.getChildAt(i) ?: continue
                val match = findViewByClassName(child, namePart)
                if (match != null) return match
            }
        }
        return null
    }

    private fun measureComplicationRectOnScreen(container: View, outRect: RectF): Boolean {
        val comp = findComplicationContainer(container) ?: return false
        if (comp.visibility != View.VISIBLE || comp.childCount == 0) return false

        comp.getLocationOnScreen(tmpLoc)
        comp.getLocationInWindow(tmpWinLoc)
        val winToScreenX = (tmpLoc[0] - tmpWinLoc[0]).toFloat()
        val winToScreenY = (tmpLoc[1] - tmpWinLoc[1]).toFloat()
        outRect.setEmpty()
        for (i in 0 until comp.childCount) {
            val child = comp.getChildAt(i) ?: continue
            if (child.visibility != View.VISIBLE || child.alpha <= 0.01f || child.width <= 0 || child.height <= 0) {
                continue
            }
            tmpLeafMatrix.reset()
            child.transformMatrixToGlobal(tmpLeafMatrix)
            tmpLeafRect.set(0f, 0f, child.width.toFloat(), child.height.toFloat())
            tmpLeafMatrix.mapRect(tmpLeafRect)
            tmpLeafRect.offset(winToScreenX, winToScreenY)
            if (outRect.isEmpty) {
                outRect.set(tmpLeafRect)
            } else {
                outRect.union(tmpLeafRect)
            }
        }
        return !outRect.isEmpty && outRect.width() >= 2f
    }

    private fun alignComplicationContainer(
        container: View,
        clockVisualRect: RectF,
        targetGravity: Int,
        safeRect: RectF,
    ) {
        val comp = findComplicationContainer(container) ?: return
        if (!measureComplicationRectOnScreen(container, tmpCompRect)) return

        if (savedOriginalCompTx == null) {
            savedOriginalCompTx = comp.translationX
        }

        val widgetW = tmpCompRect.width()
        val rawTargetLeft = when (targetGravity) {
            Gravity.START -> clockVisualRect.left
            Gravity.END -> clockVisualRect.right - widgetW
            else -> clockVisualRect.centerX() - widgetW * 0.5f
        }
        val minWLeft = safeRect.left
        val maxWLeft = safeRect.right - widgetW
        val clampedTargetLeft = if (maxWLeft >= minWLeft) {
            rawTargetLeft.coerceIn(minWLeft, maxWLeft)
        } else {
            (safeRect.left + safeRect.right - widgetW) * 0.5f
        }
        val deltaX = clampedTargetLeft - tmpCompRect.left
        if (abs(deltaX) > 0.5f) {
            comp.translationX = comp.translationX + deltaX
        }
    }

    private fun disableClippingForWidgetAncestors(comp: ViewGroup, @Suppress("UNUSED_PARAMETER") container: View) {
        val panelView = panelViewRef?.get()
        var current: View? = comp
        var steps = 0
        while (current is ViewGroup && steps < 10) {
            if (panelView != null && current === panelView) {
                break
            }
            val disableOverlapping = current !== comp
            if (!savedClipStates.containsKey(current)) {
                savedClipStates[current] = SavedClipState(
                    clipChildren = current.clipChildren,
                    clipToPadding = current.clipToPadding,
                    clipBounds = current.clipBounds?.let { Rect(it) },
                    overlappingRendering = if (disableOverlapping) current.hasOverlappingRendering() else null,
                )
            }
            if (current.clipChildren) current.clipChildren = false
            if (current.clipToPadding) current.clipToPadding = false
            if (current.clipBounds != null) current.clipBounds = null
            // Prevent HWUI from allocating a bounds-clipped saveLayerAlpha when fading
            // ancestors during swipe-up-and-hold (which slices off the shifted widget bottom).
            if (disableOverlapping && current.hasOverlappingRendering()) {
                current.forceHasOverlappingRendering(false)
            }
            current = current.parent as? View
            steps += 1
        }
    }

    private fun restoreClippingStates() {
        if (savedClipStates.isEmpty()) return
        val entries = savedClipStates.entries.toList()
        savedClipStates.clear()
        for ((vg, orig) in entries) {
            if (vg.clipChildren != orig.clipChildren) vg.clipChildren = orig.clipChildren
            if (vg.clipToPadding != orig.clipToPadding) vg.clipToPadding = orig.clipToPadding
            val currentBounds = vg.clipBounds
            if (currentBounds != orig.clipBounds) {
                vg.clipBounds = orig.clipBounds
            }
            orig.overlappingRendering?.let { origOverlap ->
                if (vg.hasOverlappingRendering() != origOverlap) {
                    vg.forceHasOverlappingRendering(origOverlap)
                }
            }
        }
    }

    private fun syncComplicationVerticalGap(container: View, clockView: View) {
        val comp = findComplicationContainer(container) ?: return
        disableClippingForWidgetAncestors(comp, container)
        if (savedOriginalCompTy == null) {
            savedOriginalCompTy = comp.translationY
        }
        val origTy = savedOriginalCompTy ?: 0f
        val scaleOffsetY = if (clockView.height > 0 && abs(clockView.scaleY - 1f) > 0.002f) {
            (clockView.height - clockView.pivotY) * (clockView.scaleY - 1f)
        } else {
            0f
        }
        val targetTy = origTy + scaleOffsetY
        if (abs(comp.translationY - targetTy) > 0.5f) {
            comp.translationY = targetTy
        }
    }

    private fun restoreClockGravityAndWidgets(container: View, clockView: View) {
        val origGravity = savedOriginalClockGravity
        if (origGravity != null && lastAppliedClockGravity != 0) {
            lastAppliedClockGravity = 0
            runCatching {
                val method = findMethodInHierarchy(
                    clockView.javaClass,
                    "setClockGravity",
                    Int::class.javaPrimitiveType!!,
                )
                if (method != null) {
                    method.isAccessible = true
                    method.invoke(clockView, origGravity)
                }
            }
            val lp = clockView.layoutParams as? FrameLayout.LayoutParams
            if (lp != null && lp.gravity != origGravity) {
                lp.gravity = origGravity
                clockView.layoutParams = lp
            }
            clockView.requestLayout()
        }
        savedOriginalClockGravity = null

        val origTx = savedOriginalCompTx
        val origTy = savedOriginalCompTy
        if (origTx != null || origTy != null) {
            findComplicationContainer(container)?.let { comp ->
                if (origTx != null && abs(comp.translationX - origTx) > 0.5f) {
                    comp.translationX = origTx
                }
                if (origTy != null && abs(comp.translationY - origTy) > 0.5f) {
                    comp.translationY = origTy
                }
            }
        }
        savedOriginalCompTx = null
        savedOriginalCompTy = null
        restoreClippingStates()
    }

    private fun applyClockScale(clockView: View, scale: Float) {
        val pivotX = clockView.width * 0.5f
        val pivotY = clockView.height * 0.5f
        if (abs(clockView.pivotX - pivotX) > 0.5f) clockView.pivotX = pivotX
        if (abs(clockView.pivotY - pivotY) > 0.5f) clockView.pivotY = pivotY
        if (abs(clockView.scaleX - scale) > 0.002f) clockView.scaleX = scale
        if (abs(clockView.scaleY - scale) > 0.002f) clockView.scaleY = scale
    }

    private fun restoreClockScale(clockView: View) {
        if (abs(clockView.scaleX - 1f) > 0.002f) clockView.scaleX = 1f
        if (abs(clockView.scaleY - 1f) > 0.002f) clockView.scaleY = 1f
    }

    private fun computeBaseVisualSize(clockView: View): Pair<Float, Float> {
        measureClockVisualRectOnScreen(clockView, tmpVisualRect)
        val sx = clockView.scaleX.takeIf { it > 0.05f } ?: 1f
        val sy = clockView.scaleY.takeIf { it > 0.05f } ?: 1f
        val baseW = (tmpVisualRect.width() / sx).coerceAtLeast(1f)
        val baseH = (tmpVisualRect.height() / sy).coerceAtLeast(1f)
        return baseW to baseH
    }

    private data class ClockVerticalExtents(
        val extraAboveClock: Float,
        val extraBelowClock: Float,
    )

    private fun measureClockVerticalExtents(
        container: View,
        clockVisualRect: RectF,
    ): ClockVerticalExtents {
        if (!measureComplicationRectOnScreen(container, tmpCompRect)) {
            return ClockVerticalExtents(0f, 0f)
        }
        val extraAbove = (clockVisualRect.top - tmpCompRect.top).coerceAtLeast(0f)
        val extraBelow = (tmpCompRect.bottom - clockVisualRect.bottom).coerceAtLeast(0f)
        return ClockVerticalExtents(extraAboveClock = extraAbove, extraBelowClock = extraBelow)
    }

    private fun computeMaxScaleForBounds(
        container: View,
        clockView: View,
        safeRect: RectF,
    ): Float {
        val (baseW, baseH) = computeBaseVisualSize(clockView)
        val maxW = safeRect.width() / baseW
        var maxH = safeRect.height() / baseH
        if (measureComplicationRectOnScreen(container, tmpCompRect)) {
            measureClockVisualRectOnScreen(clockView, tmpVisualRect)
            val extraAbove = (tmpVisualRect.top - tmpCompRect.top).coerceAtLeast(0f)
            val gapBelowClock = (tmpCompRect.bottom - tmpVisualRect.bottom).coerceAtLeast(0f)
            val totalExtra = extraAbove + gapBelowClock
            if (totalExtra > 0f) {
                val availForClock = (safeRect.height() - totalExtra)
                    .coerceAtLeast(baseH * PrefsContract.MIN_CLOCK_POS_SCALE)
                maxH = minOf(maxH, availForClock / baseH)
            }
        }
        return minOf(PrefsContract.MAX_CLOCK_POS_SCALE, maxW, maxH)
            .coerceAtLeast(PrefsContract.MIN_CLOCK_POS_SCALE)
    }

    private fun moveContainerSoClockLandsAt(
        container: View,
        currentVisualRect: RectF,
        targetClockLeft: Float,
        targetClockTop: Float,
    ) {
        val deltaX = targetClockLeft - currentVisualRect.left
        val deltaY = targetClockTop - currentVisualRect.top
        val nextX = container.x + deltaX
        val nextY = container.y + deltaY
        if (!nextX.isFinite() || !nextY.isFinite()) return
        if (abs(deltaX) > 0.25f) container.x = nextX
        if (abs(deltaY) > 0.25f) container.y = nextY
    }

    private fun restoreNativeContainer(container: View) {
        if (!hasNativeBase) return
        if (abs(container.x - nativeContainerX) > 0.25f) container.x = nativeContainerX
        if (abs(container.y - nativeContainerY) > 0.25f) container.y = nativeContainerY
    }

    /**
     * Computes the tight screen-space bounding box of actually visible clock content
     * (excluding empty asymmetric padding inside One UI clock views such as
     * DigitalHorizontalSmallClockView) so left, center, and right alignment stay accurate.
     */
    private fun measureClockVisualRectOnScreen(clockView: View, outRect: RectF) {
        clockView.getLocationOnScreen(tmpLoc)
        clockView.getLocationInWindow(tmpWinLoc)
        val winToScreenX = (tmpLoc[0] - tmpWinLoc[0]).toFloat()
        val winToScreenY = (tmpLoc[1] - tmpWinLoc[1]).toFloat()

        outRect.setEmpty()
        collectVisibleLeafBounds(clockView, winToScreenX, winToScreenY, outRect)

        if (outRect.isEmpty || outRect.width() < 2f || outRect.height() < 2f) {
            tmpLeafMatrix.reset()
            clockView.transformMatrixToGlobal(tmpLeafMatrix)
            outRect.set(0f, 0f, clockView.width.toFloat(), clockView.height.toFloat())
            tmpLeafMatrix.mapRect(outRect)
            outRect.offset(winToScreenX, winToScreenY)
        }
    }

    private fun collectVisibleLeafBounds(
        view: View,
        winToScreenX: Float,
        winToScreenY: Float,
        outUnion: RectF,
    ) {
        if (view.visibility != View.VISIBLE || view.alpha <= 0.01f || view.width <= 0 || view.height <= 0) {
            return
        }
        if (view is ViewGroup && view.childCount > 0) {
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i) ?: continue
                if (child.visibility == View.VISIBLE && child.alpha > 0.01f && child.width > 0 && child.height > 0) {
                    collectVisibleLeafBounds(child, winToScreenX, winToScreenY, outUnion)
                }
            }
            return
        }

        if (view is TextView) {
            val text = view.text
            val hasDrawable = view.compoundDrawablesRelative.any { it != null } ||
                view.compoundDrawables.any { it != null }
            if (text.isNullOrBlank() && !hasDrawable) return

            val layout = view.layout
            if (layout != null && layout.lineCount > 0 && !text.isNullOrBlank()) {
                var minLineX = Float.MAX_VALUE
                var maxLineX = Float.MIN_VALUE
                for (i in 0 until layout.lineCount) {
                    val l = layout.getLineLeft(i)
                    val r = layout.getLineRight(i)
                    if (r > l) {
                        if (l < minLineX) minLineX = l
                        if (r > maxLineX) maxLineX = r
                    }
                }
                if (minLineX < maxLineX) {
                    val padL = view.compoundPaddingLeft.toFloat() - view.scrollX.toFloat()
                    val padT = view.compoundPaddingTop.toFloat() - view.scrollY.toFloat()
                    val top = (padT + layout.getLineTop(0)).coerceAtLeast(0f)
                    val bottom = (padT + layout.getLineBottom(layout.lineCount - 1))
                        .coerceAtMost(view.height.toFloat())
                    tmpLeafRect.set(
                        (padL + minLineX).coerceAtLeast(0f),
                        top,
                        (padL + maxLineX).coerceAtMost(view.width.toFloat()),
                        maxOf(top + 1f, bottom),
                    )
                } else {
                    tmpLeafRect.set(0f, 0f, view.width.toFloat(), view.height.toFloat())
                }
            } else {
                tmpLeafRect.set(0f, 0f, view.width.toFloat(), view.height.toFloat())
            }
        } else {
            tmpLeafRect.set(0f, 0f, view.width.toFloat(), view.height.toFloat())
        }

        tmpLeafMatrix.reset()
        view.transformMatrixToGlobal(tmpLeafMatrix)
        tmpLeafMatrix.mapRect(tmpLeafRect)
        tmpLeafRect.offset(winToScreenX, winToScreenY)
        if (outUnion.isEmpty) {
            outUnion.set(tmpLeafRect)
        } else {
            outUnion.union(tmpLeafRect)
        }
    }

    private fun refreshOverlayGeometry() {
        val overlay = overlayRef?.get() ?: return
        val container = clockContainerRef?.get() ?: return
        val clockView = readClockView() ?: return
        val ctx = overlay.context ?: return
        val (screenW, screenH) = BackdropGeometry.readDisplaySize(ctx)
        if (screenW <= 0 || screenH <= 0) return

        measureClockVisualRectOnScreen(clockView, tmpClockRect)
        val extents = measureClockVerticalExtents(container, tmpClockRect)
        val sx = clockView.scaleX.takeIf { it > 0.05f } ?: 1f
        val sy = clockView.scaleY.takeIf { it > 0.05f } ?: 1f
        val baseW = (tmpClockRect.width() / sx).coerceAtLeast(1f)
        val baseH = (tmpClockRect.height() / sy).coerceAtLeast(1f)

        val safeBounds = computeSafeBounds(ctx, screenW, screenH)
        tmpSafeRect.set(safeBounds.rect)
        val centerSnapPx = 10f * ctx.resources.displayMetrics.density
        val isCentered = abs(tmpClockRect.centerX() - screenW * 0.5f) <= centerSnapPx
        val maxScale = computeMaxScaleForBounds(container, clockView, safeBounds.rect)

        overlay.updateState(
            LockClockPositionOverlay.BoundsState(
                clockRect = tmpClockRect,
                safeRect = tmpSafeRect,
                screenWidth = screenW.toFloat(),
                hasStackLimit = safeBounds.hasStackLimit,
                isStackEnabled = config.lockNotifStackEnabled,
                isCentered = isCentered,
                currentScale = editScale,
                baseClockWidth = baseW,
                baseClockHeight = baseH,
                minScale = PrefsContract.MIN_CLOCK_POS_SCALE,
                maxScale = maxScale,
                extraAboveClock = extents.extraAboveClock,
                extraBelowClock = extents.extraBelowClock,
            ),
        )
    }

    private data class SafeBoundsResult(
        val rect: RectF,
        val hasStackLimit: Boolean,
    )

    private fun computeSafeBounds(ctx: Context, screenW: Int, screenH: Int): SafeBoundsResult {
        val density = ctx.resources.displayMetrics.density
        val sideMargin = SIDE_MARGIN_DP * density
        val bottomGap = BOTTOM_GAP_DP * density

        val statusBarFallback = ClockPositionHooks.getNativeStatusBarHeightPx()
            .takeIf { it > 0 }
            ?: run {
                val resId = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
                if (resId > 0) ctx.resources.getDimensionPixelSize(resId) else (32f * density).roundToInt()
            }

        val nativeMinTop = ClockPositionHooks.getNativeMinTopPx()
            .takeIf { it > statusBarFallback / 2 }
            ?: maxOf(statusBarFallback, (screenH * 0.088f).roundToInt())

        val ownerInfoTop = readOwnerInfoTopOnScreen(screenH, density)
        var hasStackLimit = false
        val bottomLimit = if (config.lockNotifStackEnabled) {
            hasStackLimit = true
            val stackLimitTop = screenH.toFloat() - (LockNotifStackController.STACK_RESERVED_TOTAL_DP * density)
            (stackLimitTop - bottomGap).coerceAtMost(ownerInfoTop - bottomGap)
        } else {
            ownerInfoTop - bottomGap
        }

        val clampedBottom = bottomLimit.coerceAtLeast(nativeMinTop.toFloat() + 64f * density)
        return SafeBoundsResult(
            rect = RectF(
                sideMargin,
                nativeMinTop.toFloat(),
                (screenW.toFloat() - sideMargin).coerceAtLeast(sideMargin + 80f * density),
                clampedBottom,
            ),
            hasStackLimit = hasStackLimit,
        )
    }

    private fun readOwnerInfoTopOnScreen(screenH: Int, density: Float): Float {
        val bottomArea = bottomAreaRef?.get()
        if (bottomArea != null && bottomArea.isAttachedToWindow) {
            for (id in listOf(ID_INDICATION_UPPER_TEXT, ID_INDICATION_AREA)) {
                val child = bottomArea.findViewById<View>(id) ?: continue
                if (child.visibility != View.VISIBLE || child.height <= 0) continue
                if (child is TextView && child.text.isNullOrBlank()) continue
                child.getLocationOnScreen(tmpLoc)
                val top = tmpLoc[1].toFloat()
                if (top > screenH * 0.55f && top < screenH) {
                    return top
                }
            }
            if (bottomArea.height > 0) {
                bottomArea.getLocationOnScreen(tmpLoc)
                val top = tmpLoc[1].toFloat()
                if (top > screenH * 0.6f && top < screenH) {
                    return top
                }
            }
        }
        return screenH.toFloat() - (112f * density)
    }

    private fun isOnKeyguard(npvc: Any): Boolean {
        val barState = runCatching { XposedHelpers.getIntField(npvc, "mBarState") }.getOrNull()
        return barState == BAR_STATE_KEYGUARD
    }

    private fun isBouncerShowing(npvc: Any): Boolean {
        return runCatching { XposedHelpers.getBooleanField(npvc, "mBouncerShowing") }.getOrNull() == true
    }

    private fun persistClockPositionAsync(
        enabled: Boolean,
        xRatio: Float,
        yRatio: Float,
        scale: Float,
    ) {
        val ctx = hostContextRef?.get()
            ?: runCatching { AndroidAppHelper.currentApplication() }.getOrNull()
            ?: return
        val values = ContentValues().apply {
            put(PrefsContract.KEY_CLOCK_POS_ENABLED, enabled)
            put(PrefsContract.KEY_CLOCK_POS_X_RATIO, xRatio)
            put(PrefsContract.KEY_CLOCK_POS_Y_RATIO, yRatio)
            put(PrefsContract.KEY_CLOCK_POS_SCALE, scale)
        }
        bgExecutor.execute {
            runCatching {
                ctx.contentResolver.update(prefsProviderUri, values, null, null)
            }.onFailure {
                logError("persistClockPositionAsync", it)
            }
        }
    }

    private fun persistDepthEnabledAsync(enabled: Boolean) {
        val ctx = hostContextRef?.get()
            ?: runCatching { AndroidAppHelper.currentApplication() }.getOrNull()
            ?: return
        val values = ContentValues().apply {
            put(PrefsContract.KEY_DEPTH_WALLPAPER_ENABLED, enabled)
        }
        bgExecutor.execute {
            runCatching {
                ctx.contentResolver.update(prefsProviderUri, values, null, null)
            }.onFailure {
                logError("persistDepthEnabledAsync", it)
            }
        }
    }

    private fun findMethodInHierarchy(
        startClass: Class<*>,
        name: String,
        vararg params: Class<*>,
    ): java.lang.reflect.Method? {
        var current: Class<*>? = startClass
        while (current != null) {
            val found = runCatching { current.getDeclaredMethod(name, *params) }.getOrNull()
            if (found != null) return found
            current = current.superclass
        }
        return null
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun logError(where: String, error: Throwable) {
        XposedBridge.log("$LOG_TAG: Failed at $where: ${error.javaClass.simpleName}: ${error.message}")
    }

    companion object {
        private const val LOG_TAG = "LockBlur"
        private const val CLASS_NPVC = "com.android.systemui.shade.NotificationPanelViewController"
        private const val CLASS_NPV = "com.android.systemui.shade.NotificationPanelView"
        private const val CLASS_KSVC = "com.android.keyguard.KeyguardStatusViewController"
        private const val CLASS_KEYGUARD_VIEW_MEDIATOR = "com.android.systemui.keyguard.KeyguardViewMediator"
        private const val BAR_STATE_KEYGUARD = 1
        private const val ID_INDICATION_AREA = 0x7f0a0510
        private const val ID_INDICATION_UPPER_TEXT = 0x7f0a0544
        private const val ID_COMPLICATION_CONTAINER = 0x7f0a0337
        private const val SIDE_MARGIN_DP = 16f
        private const val CENTER_SNAP_DP = 10f
        private const val BOTTOM_GAP_DP = 14f
    }
}
