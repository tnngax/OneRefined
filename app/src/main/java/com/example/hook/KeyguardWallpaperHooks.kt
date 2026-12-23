package com.example.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Hooks the three additional verified SystemUI wallpaper & blur-controller classes from the
 * supplied One UI 6.1 Smali files:
 *  - com.android.systemui.wallpaper.WallpaperUtils
 *  - com.android.systemui.wallpaper.KeyguardWallpaperController
 *  - com.android.systemui.statusbar.phone.CapturedBlurContainerController (read-only diagnostics +
 *    `mIsBlurReduced` sync; never calls `getWMScreenshot()` or hijacks `CapturedBlurContainer`)
 *
 * Strictly does NOT:
 *  - Hook `KeyguardWallpaperController.onTransitionAod(boolean)` (boolean polarity resides inside
 *    an unverified synthetic lambda `$$ExternalSyntheticLambda9`; AOD is already gated by verified
 *    `setDozing`, `darkAmount`, `onGoingToSleep`, and `onWakingUp` hooks).
 *  - Hook `applyBlur` / `applyBlurInternalOnUiThread` or spoof `LsRune.WALLPAPER_CAPTURED_BLUR` /
 *    `WALLPAPER_BLUR`.
 *  - Retain or recycle any Bitmap owned by SystemUI.
 */
internal object KeyguardWallpaperHooks {
    private const val LOG_TAG = "LockBlur"
    private const val CLASS_WALLPAPER_UTILS =
        "com.android.systemui.wallpaper.WallpaperUtils"
    private const val CLASS_KEYGUARD_WALLPAPER_CONTROLLER =
        "com.android.systemui.wallpaper.KeyguardWallpaperController"
    private const val CLASS_CAPTURED_BLUR_CONTROLLER =
        "com.android.systemui.statusbar.phone.CapturedBlurContainerController"
    private const val CLASS_CAPTURED_BLUR_TYPE =
        "com.android.systemui.statusbar.phone.CapturedBlurContainerController\$BlurType"
    private const val CLASS_SEM_WALLPAPER_COLORS = "android.app.SemWallpaperColors"

    private const val FLAG_LOCK = 2
    private const val WALLPAPER_TYPE_LIVE = 7
    private const val DOWNSAMPLE_DIVISOR = 4
    private const val MIN_SNAPSHOT_DIM = 120
    private const val FALLBACK_CAPTURE_DELAY_MS = 250L

    private val hookedLoaders: MutableSet<ClassLoader> =
        Collections.newSetFromMap(WeakHashMap())
    private val mainHandler = Handler(Looper.getMainLooper())
    private val fallbackLock = Any()
    private val loggedCapturedController = AtomicBoolean(false)
    private val loggedFirstCaptureType = AtomicBoolean(false)
    private val loggedFallbackCapture = AtomicBoolean(false)

    @Volatile
    private var wallpaperUtilsClassRef: Class<*>? = null

    @Volatile
    private var wallpaperControllerClassRef: Class<*>? = null

    @Volatile
    private var controllerRef: WeakReference<Any>? = null

    @Volatile
    private var fallbackWallpaperRef: WeakReference<Any>? = null

    private var wallpaperProviderRef: WallpaperBlurProvider? = null
    private var runOnMainRef: (((() -> Unit)) -> Unit)? = null
    private var onWallpaperUpdatedRef: (() -> Unit)? = null
    private var lastBlurReduced: Boolean? = null

    private val pendingFallbackRunnable = Runnable {
        runCatching { captureFallbackSnapshotIfMissing() }
    }

    @Synchronized
    fun tryInstall(
        classLoader: ClassLoader?,
        wallpaperProvider: WallpaperBlurProvider,
        runOnMain: (() -> Unit) -> Unit,
        onWallpaperUpdated: () -> Unit,
        onBlurReducedChanged: (Boolean) -> Unit,
        onKeyguardStateEntered: () -> Unit,
        onDlsViewModeChanged: (Boolean) -> Unit,
        onBottomWhiteWallpaperChanged: () -> Unit,
    ): Boolean {
        if (classLoader == null) return false
        if (hookedLoaders.contains(classLoader)) return true

        val utilsClass = XposedHelpers.findClassIfExists(CLASS_WALLPAPER_UTILS, classLoader)
        val controllerClass =
            XposedHelpers.findClassIfExists(CLASS_KEYGUARD_WALLPAPER_CONTROLLER, classLoader)
        val capturedClass =
            XposedHelpers.findClassIfExists(CLASS_CAPTURED_BLUR_CONTROLLER, classLoader)
        if (utilsClass == null && controllerClass == null && capturedClass == null) return false

        val actualLoader = controllerClass?.classLoader
            ?: utilsClass?.classLoader
            ?: capturedClass?.classLoader
            ?: classLoader
        if (hookedLoaders.contains(actualLoader)) {
            hookedLoaders.add(classLoader)
            return true
        }
        hookedLoaders.add(actualLoader)
        hookedLoaders.add(classLoader)

        wallpaperUtilsClassRef = utilsClass
        wallpaperControllerClassRef = controllerClass
        wallpaperProviderRef = wallpaperProvider
        runOnMainRef = runOnMain
        onWallpaperUpdatedRef = onWallpaperUpdated

        if (utilsClass != null) {
            hookWallpaperUtils(utilsClass, wallpaperProvider, runOnMain, onWallpaperUpdated)
        }
        if (controllerClass != null) {
            hookKeyguardWallpaperController(
                controllerClass = controllerClass,
                classLoader = actualLoader,
                wallpaperProvider = wallpaperProvider,
                runOnMain = runOnMain,
                onWallpaperUpdated = onWallpaperUpdated,
                onKeyguardStateEntered = onKeyguardStateEntered,
                onDlsViewModeChanged = onDlsViewModeChanged,
                onBottomWhiteWallpaperChanged = onBottomWhiteWallpaperChanged,
            )
        }
        if (capturedClass != null) {
            hookCapturedBlurContainerController(
                capturedClass = capturedClass,
                classLoader = actualLoader,
                runOnMain = runOnMain,
                onBlurReducedChanged = onBlurReducedChanged,
            )
        }

        XposedBridge.log(
            "$LOG_TAG: Installed verified wallpaper/blur-controller hooks " +
                "(utils=${utilsClass != null}, controller=${controllerClass != null}, " +
                "capturedCtrl=${capturedClass != null}) in $actualLoader",
        )
        return true
    }

    /**
     * Checks whether the current lockscreen wallpaper should skip static bitmap capture (video,
     * live, external live, emergency mode, or ultra power saving mode).
     *
     * Pass [checkLockBinder] = false when calling from `onDraw(Canvas)` to avoid Binder IPC in
     * `WallpaperUtils.isLiveWallpaperAppliedOnLock(Context)`.
     */
    fun isVideoOrLiveWallpaper(
        utilsClass: Class<*>? = wallpaperUtilsClassRef,
        context: Context? = null,
        checkLockBinder: Boolean = false,
    ): Boolean {
        if (utilsClass == null) return false
        if (callStaticBool(utilsClass, "isVideoWallpaper") == true) return true
        val type = runCatching {
            XposedHelpers.getStaticIntField(utilsClass, "sWallpaperType")
        }.getOrNull()
        if (type == WALLPAPER_TYPE_LIVE) return true
        if (callStaticBool(utilsClass, "isLiveWallpaperEnabled") == true) return true
        if (callStaticBool(utilsClass, "isExternalLiveWallpaper") == true) return true
        if (readStaticBool(utilsClass, "mIsEmergencyMode") == true) return true
        if (readStaticBool(utilsClass, "mIsUltraPowerSavingMode") == true) return true
        if (checkLockBinder && context != null) {
            val appliedOnLock = runCatching {
                XposedHelpers.callStaticMethod(
                    utilsClass,
                    "isLiveWallpaperAppliedOnLock",
                    arrayOf<Class<*>>(Context::class.java),
                    context,
                ) as? Boolean
            }.getOrNull()
            if (appliedOnLock == true) return true
        }
        return false
    }

    /** Reads `WallpaperUtils.isWhiteKeyguardWallpaper(area)` (e.g. `"bottom"` for shortcuts). */
    fun isWhiteKeyguardWallpaper(area: String): Boolean? {
        val utilsClass = wallpaperUtilsClassRef ?: return null
        return runCatching {
            XposedHelpers.callStaticMethod(
                utilsClass,
                "isWhiteKeyguardWallpaper",
                arrayOf<Class<*>>(String::class.java),
                area,
            ) as? Boolean
        }.getOrNull()
    }

    fun readRawWallpaperBitmap(): Bitmap? {
        val controller = resolveController() ?: return null
        val src = runCatching {
            XposedHelpers.callMethod(controller, "getWallpaperBitmap") as? Bitmap
        }.getOrNull() ?: return null
        return if (src.isRecycled || src.width <= 0 || src.height <= 0) null else src
    }

    /**
     * Fallback snapshot capture via `KeyguardWallpaperController.getWallpaperBitmap()`, used only
     * outside `onDraw(Canvas)` when `KeyguardImageWallpaper` has not yet published a live snapshot
     * (e.g. DLS / Multipack rotation). Always blits a fresh downsampled 1/4 ARGB_8888 copy.
     */
    fun captureFallbackSnapshotIfMissing() {
        val provider = wallpaperProviderRef ?: return
        val controller = resolveController() ?: return
        val context = readControllerContext(controller) ?: return
        if (isVideoOrLiveWallpaper(wallpaperUtilsClassRef, context, checkLockBinder = true)) {
            SystemUiBlurHooks.resetSignature()
            if (provider.clearLiveSnapshot()) {
                runOnMainRef?.invoke { onWallpaperUpdatedRef?.invoke() }
            }
            return
        }

        val (displayW, displayH) = BackdropGeometry.readDisplaySize(context)
        if (displayW <= 0 || displayH <= 0) return
        if (provider.getCached(displayW, displayH)?.fromKeyguardWallpaper == true) return

        val src = runCatching {
            XposedHelpers.callMethod(controller, "getWallpaperBitmap") as? Bitmap
        }.getOrNull() ?: return
        if (src.isRecycled || src.width <= 0 || src.height <= 0) return

        var published = false
        synchronized(fallbackLock) {
            if (provider.getCached(displayW, displayH)?.fromKeyguardWallpaper == true) return
            val targetW = max(MIN_SNAPSHOT_DIM, displayW / DOWNSAMPLE_DIVISOR).coerceAtMost(displayW)
            val targetH = max(MIN_SNAPSHOT_DIM, displayH / DOWNSAMPLE_DIVISOR).coerceAtMost(displayH)
            if (targetW <= 0 || targetH <= 0) return

            val out = try {
                Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            } catch (_: OutOfMemoryError) {
                return
            }

            var tempSwBitmap: Bitmap? = null
            try {
                if (src.isRecycled) {
                    out.recycle()
                    return
                }
                val drawableBitmap = if (
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    src.config == Bitmap.Config.HARDWARE
                ) {
                    val copy = src.copy(Bitmap.Config.ARGB_8888, false)
                    if (copy == null) {
                        out.recycle()
                        return
                    }
                    tempSwBitmap = copy
                    copy
                } else {
                    src
                }

                val matrix = Matrix()
                if (!BackdropGeometry.computeCenterCropMatrix(
                        bitmapWidth = drawableBitmap.width,
                        bitmapHeight = drawableBitmap.height,
                        displayWidth = targetW,
                        displayHeight = targetH,
                        winX = 0f,
                        winY = 0f,
                        outMatrix = matrix,
                    )
                ) {
                    out.recycle()
                    return
                }
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                Canvas(out).drawBitmap(drawableBitmap, matrix, paint)
            } catch (t: Throwable) {
                out.recycle()
                throw t
            } finally {
                tempSwBitmap?.recycle()
            }

            provider.updateLiveSnapshot(
                WallpaperBlurProvider.WallpaperSnapshot(
                    bitmap = out,
                    displayWidth = displayW,
                    displayHeight = displayH,
                    fromKeyguardWallpaper = true,
                ),
            )
            published = true
            if (loggedFallbackCapture.compareAndSet(false, true)) {
                XposedBridge.log(
                    "$LOG_TAG: Captured fallback KeyguardWallpaperController snapshot " +
                        "${targetW}x$targetH (display=${displayW}x$displayH)",
                )
            }
        }

        if (published) {
            runOnMainRef?.invoke { onWallpaperUpdatedRef?.invoke() }
        }
    }

    private fun scheduleFallbackCapture() {
        mainHandler.removeCallbacks(pendingFallbackRunnable)
        mainHandler.postDelayed(pendingFallbackRunnable, FALLBACK_CAPTURE_DELAY_MS)
    }

    private fun hookWallpaperUtils(
        utilsClass: Class<*>,
        wallpaperProvider: WallpaperBlurProvider,
        runOnMain: (() -> Unit) -> Unit,
        onWallpaperUpdated: () -> Unit,
    ) {
        // public static void setCachedWallpaper(Bitmap, int)
        runCatching {
            XposedHelpers.findAndHookMethod(
                utilsClass,
                "setCachedWallpaper",
                Bitmap::class.java,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val which = param.args.getOrNull(1) as? Int ?: return
                        if ((which and FLAG_LOCK) == 0) return
                        val bmp = param.args.getOrNull(0) as? Bitmap
                        SystemUiBlurHooks.resetSignature()
                        if (bmp == null) {
                            if (wallpaperProvider.clearLiveSnapshot()) {
                                runOnMain { onWallpaperUpdated() }
                            }
                        } else {
                            SystemUiBlurHooks.refreshFromActiveWallpaper()
                            scheduleFallbackCapture()
                        }
                    }
                },
            )
        }.onFailure { logError("WallpaperUtils.setCachedWallpaper", it) }

        // public static void clearCachedWallpaper(int)
        runCatching {
            XposedHelpers.findAndHookMethod(
                utilsClass,
                "clearCachedWallpaper",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val which = param.args.firstOrNull() as? Int ?: return
                        if ((which and FLAG_LOCK) == 0) return
                        SystemUiBlurHooks.resetSignature()
                        if (wallpaperProvider.clearLiveSnapshot()) {
                            runOnMain { onWallpaperUpdated() }
                        }
                    }
                },
            )
        }.onFailure { logError("WallpaperUtils.clearCachedWallpaper", it) }

        val deviceOrLiveHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val ctx = param.args.getOrNull(1) as? Context
                if (isVideoOrLiveWallpaper(utilsClass, ctx, checkLockBinder = true)) {
                    SystemUiBlurHooks.resetSignature()
                    if (wallpaperProvider.clearLiveSnapshot()) {
                        runOnMain { onWallpaperUpdated() }
                    }
                }
            }
        }

        // public static void loadDeviceState(int, Context)
        runCatching {
            XposedHelpers.findAndHookMethod(
                utilsClass,
                "loadDeviceState",
                Int::class.javaPrimitiveType,
                Context::class.java,
                deviceOrLiveHook,
            )
        }.onFailure { logError("WallpaperUtils.loadDeviceState", it) }

        // public static void loadLiveWallpaperSettings(int, Context)
        runCatching {
            XposedHelpers.findAndHookMethod(
                utilsClass,
                "loadLiveWallpaperSettings",
                Int::class.javaPrimitiveType,
                Context::class.java,
                deviceOrLiveHook,
            )
        }.onFailure { logError("WallpaperUtils.loadLiveWallpaperSettings", it) }
    }

    private fun hookKeyguardWallpaperController(
        controllerClass: Class<*>,
        classLoader: ClassLoader,
        wallpaperProvider: WallpaperBlurProvider,
        runOnMain: (() -> Unit) -> Unit,
        onWallpaperUpdated: () -> Unit,
        onKeyguardStateEntered: () -> Unit,
        onDlsViewModeChanged: (Boolean) -> Unit,
        onBottomWhiteWallpaperChanged: () -> Unit,
    ) {
        runCatching {
            XposedBridge.hookAllConstructors(
                controllerClass,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val instance = param.thisObject ?: return
                        controllerRef = WeakReference(instance)
                    }
                },
            )
        }.onFailure { logError("KeyguardWallpaperController.<init>", it) }

        // public final void onSemWallpaperChanged(int type, int which)
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "onSemWallpaperChanged",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        param.thisObject?.let { controllerRef = WeakReference(it) }
                        val which = param.args.getOrNull(1) as? Int ?: return
                        if ((which and FLAG_LOCK) == 0) return
                        SystemUiBlurHooks.resetSignature()
                        wallpaperProvider.invalidate()
                        SystemUiBlurHooks.refreshFromActiveWallpaper()
                        scheduleFallbackCapture()
                        runOnMain { onWallpaperUpdated() }
                    }
                },
            )
        }.onFailure { logError("KeyguardWallpaperController.onSemWallpaperChanged", it) }

        // public final void onWallpaperUpdate(boolean cacheClear) -> DLS / Multipack rotation
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "onWallpaperUpdate",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        param.thisObject?.let { controllerRef = WeakReference(it) }
                        val cacheClear = param.args.firstOrNull() as? Boolean ?: false
                        SystemUiBlurHooks.resetSignature()
                        if (cacheClear) {
                            wallpaperProvider.invalidate()
                        }
                        SystemUiBlurHooks.refreshFromActiveWallpaper()
                        scheduleFallbackCapture()
                    }
                },
            )
        }.onFailure { logError("KeyguardWallpaperController.onWallpaperUpdate", it) }

        // public final void handleWallpaperResourceUpdated()
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "handleWallpaperResourceUpdated",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        param.thisObject?.let { controllerRef = WeakReference(it) }
                        SystemUiBlurHooks.resetSignature()
                        SystemUiBlurHooks.refreshFromActiveWallpaper()
                        scheduleFallbackCapture()
                    }
                },
            )
        }.onFailure { logError("KeyguardWallpaperController.handleWallpaperResourceUpdated", it) }

        // public final void handleWallpaperTypeChanged(int, boolean)
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "handleWallpaperTypeChanged",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val controller = param.thisObject ?: return
                        controllerRef = WeakReference(controller)
                        SystemUiBlurHooks.resetSignature()
                        val ctx = readControllerContext(controller)
                        if (isVideoOrLiveWallpaper(wallpaperUtilsClassRef, ctx, checkLockBinder = true)) {
                            if (wallpaperProvider.clearLiveSnapshot()) {
                                runOnMain { onWallpaperUpdated() }
                            }
                        } else {
                            SystemUiBlurHooks.refreshFromActiveWallpaper()
                            scheduleFallbackCapture()
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardWallpaperController.handleWallpaperTypeChanged", it) }

        // public final void onSemWallpaperColorsChanged(SemWallpaperColors, int which, int userId)
        val semColorsClass = XposedHelpers.findClassIfExists(CLASS_SEM_WALLPAPER_COLORS, classLoader)
        if (semColorsClass != null) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    controllerClass,
                    "onSemWallpaperColorsChanged",
                    semColorsClass,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val which = param.args.getOrNull(1) as? Int ?: return
                            if ((which and FLAG_LOCK) == 0) return
                            runOnMain {
                                onBottomWhiteWallpaperChanged()
                                onWallpaperUpdated()
                            }
                        }
                    },
                )
            }.onFailure { logError("KeyguardWallpaperController.onSemWallpaperColorsChanged", it) }
        }

        // public final void setKeyguardShowing(boolean)
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "setKeyguardShowing",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val showing = param.args.firstOrNull() as? Boolean ?: return
                        if (showing) {
                            runOnMain { onKeyguardStateEntered() }
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardWallpaperController.setKeyguardShowing", it) }

        // public final void handleDlsViewMode(int mode, boolean)
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "handleDlsViewMode",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val mode = param.args.firstOrNull() as? Int ?: return
                        runOnMain { onDlsViewModeChanged(mode == 1) }
                    }
                },
            )
        }.onFailure { logError("KeyguardWallpaperController.handleDlsViewMode", it) }

        // public final void onResume()
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "onResume",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        param.thisObject?.let { controllerRef = WeakReference(it) }
                        SystemUiBlurHooks.refreshFromActiveWallpaper()
                        scheduleFallbackCapture()
                    }
                },
            )
        }.onFailure { logError("KeyguardWallpaperController.onResume", it) }

        // public final void cleanUp(boolean)
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "cleanUp",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val controller = param.thisObject ?: return
                        SystemUiBlurHooks.resetSignature()
                        val wallpaperView = runCatching {
                            XposedHelpers.getObjectField(controller, "mWallpaperView")
                        }.getOrNull()
                        if (wallpaperView == null && wallpaperProvider.clearLiveSnapshot()) {
                            runOnMain { onWallpaperUpdated() }
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardWallpaperController.cleanUp", it) }
    }

    private fun hookCapturedBlurContainerController(
        capturedClass: Class<*>,
        classLoader: ClassLoader,
        runOnMain: (() -> Unit) -> Unit,
        onBlurReducedChanged: (Boolean) -> Unit,
    ) {
        val syncBlurReduced: (Any) -> Unit = { instance ->
            val reduced = readBlurReducedFromCapturedController(instance)
            if (reduced != null && reduced != lastBlurReduced) {
                lastBlurReduced = reduced
                runOnMain { onBlurReducedChanged(reduced) }
            }
        }

        runCatching {
            XposedBridge.hookAllConstructors(
                capturedClass,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val instance = param.thisObject ?: return
                        if (controllerRef?.get() == null) {
                            val kw = runCatching {
                                XposedHelpers.getObjectField(instance, "mKeyguardWallpaper")
                            }.getOrNull()
                            if (kw != null) {
                                fallbackWallpaperRef = WeakReference(kw)
                            }
                        }
                        if (loggedCapturedController.compareAndSet(false, true)) {
                            XposedBridge.log(
                                "$LOG_TAG: CapturedBlurContainerController initialized (read-only; " +
                                    "Quick Panel / Bouncer only, no getWMScreenshot calls)",
                            )
                        }
                        syncBlurReduced(instance)
                    }
                },
            )
        }.onFailure { logError("CapturedBlurContainerController.<init>", it) }

        // public final void updateContainerVisibility()
        runCatching {
            XposedHelpers.findAndHookMethod(
                capturedClass,
                "updateContainerVisibility",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val instance = param.thisObject ?: return
                        syncBlurReduced(instance)
                    }
                },
            )
        }.onFailure { logError("CapturedBlurContainerController.updateContainerVisibility", it) }

        // public final void captureAndSetBackground(CapturedBlurContainerController$BlurType)
        val blurTypeClass = XposedHelpers.findClassIfExists(CLASS_CAPTURED_BLUR_TYPE, classLoader)
        if (blurTypeClass != null) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    capturedClass,
                    "captureAndSetBackground",
                    blurTypeClass,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (loggedFirstCaptureType.compareAndSet(false, true)) {
                                val typeName = (param.args.firstOrNull() as? Enum<*>)?.name
                                    ?: param.args.firstOrNull()?.toString()
                                XposedBridge.log(
                                    "$LOG_TAG: CapturedBlurContainerController first capture " +
                                        "(read-only): type=$typeName",
                                )
                            }
                        }
                    },
                )
            }.onFailure { logError("CapturedBlurContainerController.captureAndSetBackground", it) }
        }
    }

    private fun readBlurReducedFromCapturedController(instance: Any): Boolean? {
        return runCatching {
            val blurUtils = XposedHelpers.getObjectField(instance, "mBlurUtils") ?: return null
            val qpController = XposedHelpers.getObjectField(blurUtils, "this\$0") ?: return null
            XposedHelpers.getBooleanField(qpController, "mIsBlurReduced")
        }.getOrNull()
    }

    private fun resolveController(): Any? {
        controllerRef?.get()?.let { return it }
        fallbackWallpaperRef?.get()?.let { return it }
        val clazz = wallpaperControllerClassRef ?: return null
        val singleton = runCatching {
            XposedHelpers.getStaticObjectField(clazz, "sController")
        }.getOrNull()
        if (singleton != null) {
            controllerRef = WeakReference(singleton)
        }
        return singleton
    }

    private fun readControllerContext(controller: Any): Context? {
        val fromField = runCatching {
            XposedHelpers.getObjectField(controller, "mContext") as? Context
        }.getOrNull()
        if (fromField != null) return fromField
        return runCatching { AndroidAppHelper.currentApplication() }.getOrNull()
    }

    private fun callStaticBool(clazz: Class<*>, methodName: String): Boolean? {
        return runCatching { XposedHelpers.callStaticMethod(clazz, methodName) as? Boolean }.getOrNull()
    }

    private fun readStaticBool(clazz: Class<*>, fieldName: String): Boolean? {
        return runCatching { XposedHelpers.getStaticBooleanField(clazz, fieldName) }.getOrNull()
    }

    private fun logError(where: String, error: Throwable) {
        XposedBridge.log("$LOG_TAG: Failed at $where: ${error.javaClass.simpleName}: ${error.message}")
    }
}
