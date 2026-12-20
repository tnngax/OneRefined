package com.example.hook

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.view.View
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Hooks ONLY the verified SystemUI classes from the provided One UI 6.1 Smali files:
 *  - com.android.systemui.wallpaper.view.KeyguardImageWallpaper (live cropped wallpaper snapshot)
 *  - com.android.systemui.blur.SecQpBlurController (reduce-transparency & keyguard state)
 *  - com.android.systemui.statusbar.BlurUtils (read-only diagnostic capability log; NO spoofing)
 *  - com.android.systemui.statusbar.phone.CapturedBlurContainer (read-only diagnostic log)
 *
 * Companion hooks for `WallpaperUtils`, `KeyguardWallpaperController`, and
 * `CapturedBlurContainerController` live in [KeyguardWallpaperHooks].
 *
 * Safety contracts verified against KeyguardImageWallpaper.smali:
 *  - Never retains or recycles SystemUI's cached Bitmap directly (cleanUp() recycles mCache).
 *    Always blits a fresh downsampled copy (1/4 scale) and lets GC reclaim older copies.
 *  - Never calls getWallpaperBitmap() or view.draw(canvas) inside onDraw(Canvas).
 *  - Copies HARDWARE bitmaps temporarily before software blitting and recycles only the temp copy.
 *  - Caches getIntelligentCropHints() per bitmap/view key to avoid Binder IPC on repeated draws.
 *  - Never spoofs BlurUtils.supportsBlursOnWindows() or QpRune.QUICK_PANEL_BLUR_DEFAULT.
 */
internal object SystemUiBlurHooks {
    private const val LOG_TAG = "LockBlur"
    private const val CLASS_KEYGUARD_IMAGE_WALLPAPER =
        "com.android.systemui.wallpaper.view.KeyguardImageWallpaper"
    private const val CLASS_SEC_QP_BLUR_CONTROLLER =
        "com.android.systemui.blur.SecQpBlurController"
    private const val CLASS_BLUR_UTILS =
        "com.android.systemui.statusbar.BlurUtils"
    private const val CLASS_CAPTURED_BLUR_CONTAINER =
        "com.android.systemui.statusbar.phone.CapturedBlurContainer"
    private const val CLASS_WALLPAPER_UTILS =
        "com.android.systemui.wallpaper.WallpaperUtils"
    private const val CLASS_INTELLIGENT_CROP_HELPER =
        "com.android.systemui.wallpaper.utils.IntelligentCropHelper"
    private const val CLASS_LS_RUNE = "com.android.systemui.LsRune"
    private const val CLASS_QP_RUNE = "com.android.systemui.QpRune"

    private const val DRAWING_STATE_DRAWN = 1
    private const val WHICH_SUB_WATCHFACE = 6
    private const val STATE_KEYGUARD = 1
    private const val DOWNSAMPLE_DIVISOR = 4
    private const val MIN_SNAPSHOT_DIM = 120

    private val hookedLoaders: MutableSet<ClassLoader> =
        Collections.newSetFromMap(WeakHashMap())
    private val captureLock = Any()
    private val loggedDiagnostics = AtomicBoolean(false)
    private val loggedCapturedContainer = AtomicBoolean(false)
    private val loggedFirstSnapshot = AtomicBoolean(false)

    private var wallpaperProviderRef: WallpaperBlurProvider? = null
    private var runOnMainRef: (((() -> Unit)) -> Unit)? = null
    private var onWallpaperUpdatedRef: (() -> Unit)? = null
    private var activeWallpaperRef: WeakReference<View>? = null
    private var wallpaperUtilsClassRef: Class<*>? = null
    private var intelligentCropHelperClassRef: Class<*>? = null
    private var lsRuneClassRef: Class<*>? = null
    private var qpRuneClassRef: Class<*>? = null

    private var lastSignature: SnapshotSignature? = null
    private var lastCropHintKey: CropHintCacheKey? = null
    private var lastCropHintRect: Rect? = null
    private var lastBlurReduced: Boolean? = null

    private val matrixValues = FloatArray(9)
    private val workMatrix = Matrix()
    private val destRect = RectF()
    private val blitPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    private data class SnapshotSignature(
        val srcIdentity: Int,
        val srcGenerationId: Int,
        val srcWidth: Int,
        val srcHeight: Int,
        val viewWidth: Int,
        val viewHeight: Int,
        val which: Int,
        val rotation: Int,
        val orientation: Int,
        val matrixHash: Int,
        val smartCropLeft: Int,
        val smartCropTop: Int,
        val smartCropRight: Int,
        val smartCropBottom: Int,
        val colorFilterClassHash: Int,
        val colorFilterHash: Int,
    )

    private data class CropHintCacheKey(
        val srcIdentity: Int,
        val srcGenerationId: Int,
        val viewWidth: Int,
        val viewHeight: Int,
        val which: Int,
        val logicalWidth: Int,
        val logicalHeight: Int,
    )

    @Synchronized
    fun tryInstall(
        classLoader: ClassLoader?,
        wallpaperProvider: WallpaperBlurProvider,
        runOnMain: (() -> Unit) -> Unit,
        onWallpaperUpdated: () -> Unit,
        onBlurReducedChanged: (Boolean) -> Unit,
        onKeyguardStateEntered: () -> Unit,
        onKeyguardStateChanged: (Boolean) -> Unit = {},
    ): Boolean {
        if (classLoader == null) return false
        if (hookedLoaders.contains(classLoader)) return true

        val wallpaperClass = XposedHelpers.findClassIfExists(CLASS_KEYGUARD_IMAGE_WALLPAPER, classLoader)
        val qpBlurClass = XposedHelpers.findClassIfExists(CLASS_SEC_QP_BLUR_CONTROLLER, classLoader)
        val blurUtilsClass = XposedHelpers.findClassIfExists(CLASS_BLUR_UTILS, classLoader)
        val capturedContainerClass =
            XposedHelpers.findClassIfExists(CLASS_CAPTURED_BLUR_CONTAINER, classLoader)

        if (wallpaperClass == null && qpBlurClass == null && blurUtilsClass == null && capturedContainerClass == null) {
            return false
        }

        val actualLoader = wallpaperClass?.classLoader
            ?: qpBlurClass?.classLoader
            ?: blurUtilsClass?.classLoader
            ?: capturedContainerClass?.classLoader
            ?: classLoader

        if (hookedLoaders.contains(actualLoader)) {
            hookedLoaders.add(classLoader)
            return true
        }
        hookedLoaders.add(actualLoader)
        hookedLoaders.add(classLoader)

        wallpaperProviderRef = wallpaperProvider
        runOnMainRef = runOnMain
        onWallpaperUpdatedRef = onWallpaperUpdated
        wallpaperUtilsClassRef = XposedHelpers.findClassIfExists(CLASS_WALLPAPER_UTILS, actualLoader)
        intelligentCropHelperClassRef =
            XposedHelpers.findClassIfExists(CLASS_INTELLIGENT_CROP_HELPER, actualLoader)
        lsRuneClassRef = XposedHelpers.findClassIfExists(CLASS_LS_RUNE, actualLoader)
        qpRuneClassRef = XposedHelpers.findClassIfExists(CLASS_QP_RUNE, actualLoader)

        if (wallpaperClass != null) {
            hookKeyguardImageWallpaper(wallpaperClass)
        }
        if (qpBlurClass != null) {
            hookSecQpBlurController(
                qpBlurClass = qpBlurClass,
                runOnMain = runOnMain,
                onBlurReducedChanged = onBlurReducedChanged,
                onKeyguardStateEntered = onKeyguardStateEntered,
                onKeyguardStateChanged = onKeyguardStateChanged,
            )
        }
        if (blurUtilsClass != null) {
            hookBlurUtilsDiagnostics(blurUtilsClass)
        } else {
            logRuneDiagnosticsOnce(supportsWindowBlur = null)
        }
        if (capturedContainerClass != null) {
            hookCapturedBlurContainerDiagnostics(capturedContainerClass)
        }

        XposedBridge.log(
            "$LOG_TAG: Installed SystemUI hooks (wallpaper=${wallpaperClass != null}, " +
                "qpBlur=${qpBlurClass != null}, blurUtils=${blurUtilsClass != null}, " +
                "capturedBlur=${capturedContainerClass != null}) in $actualLoader",
        )
        return true
    }

    fun resetSignature() {
        synchronized(captureLock) {
            lastSignature = null
            lastCropHintKey = null
            lastCropHintRect = null
        }
    }

    fun refreshFromActiveWallpaper() {
        val runOnMain = runOnMainRef ?: return
        runOnMain {
            val view = activeWallpaperRef?.get() ?: return@runOnMain
            runCatching { captureSnapshot(view, force = true) }
        }
    }

    private fun hookKeyguardImageWallpaper(wallpaperClass: Class<*>) {
        // public final boolean init(int)
        runCatching {
            XposedHelpers.findAndHookMethod(
                wallpaperClass,
                "init",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.result != true) return
                        val view = param.thisObject as? View ?: return
                        activeWallpaperRef = WeakReference(view)
                        resetSignature()
                        runOnMainRef?.invoke {
                            runCatching { captureSnapshot(view, force = false) }
                        }
                    }
                },
            )
        }.onFailure { logHookError("KeyguardImageWallpaper.init(int)", it) }

        // public final void onDraw(Canvas)
        runCatching {
            XposedHelpers.findAndHookMethod(
                wallpaperClass,
                "onDraw",
                Canvas::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        activeWallpaperRef = WeakReference(view)
                        val drawingState = runCatching {
                            XposedHelpers.getIntField(view, "mDrawingState")
                        }.getOrNull() ?: return
                        if (drawingState != DRAWING_STATE_DRAWN) return
                        runCatching { captureSnapshot(view, force = false) }
                    }
                },
            )
        }.onFailure { logHookError("KeyguardImageWallpaper.onDraw(Canvas)", it) }

        // public final void update()
        runCatching {
            XposedHelpers.findAndHookMethod(
                wallpaperClass,
                "update",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        resetSignature()
                    }
                },
            )
        }.onFailure { logHookError("KeyguardImageWallpaper.update()", it) }

        // public final void updateWallpaper(int)
        runCatching {
            XposedHelpers.findAndHookMethod(
                wallpaperClass,
                "updateWallpaper",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        resetSignature()
                    }
                },
            )
        }.onFailure { logHookError("KeyguardImageWallpaper.updateWallpaper(int)", it) }

        // public final void cleanUp()
        runCatching {
            XposedHelpers.findAndHookMethod(
                wallpaperClass,
                "cleanUp",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View
                        if (view != null && activeWallpaperRef?.get() === view) {
                            activeWallpaperRef = null
                        }
                        resetSignature()
                        val provider = wallpaperProviderRef ?: return
                        if (provider.clearLiveSnapshot()) {
                            runOnMainRef?.invoke { onWallpaperUpdatedRef?.invoke() }
                        }
                    }
                },
            )
        }.onFailure { logHookError("KeyguardImageWallpaper.cleanUp()", it) }

        // public final void onConfigurationChanged(Configuration)
        runCatching {
            XposedHelpers.findAndHookMethod(
                wallpaperClass,
                "onConfigurationChanged",
                Configuration::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        resetSignature()
                    }
                },
            )
        }.onFailure { logHookError("KeyguardImageWallpaper.onConfigurationChanged(Configuration)", it) }
    }

    private fun captureSnapshot(view: View, force: Boolean) {
        val provider = wallpaperProviderRef ?: return
        val utilsClass = wallpaperUtilsClassRef ?: return

        if (KeyguardWallpaperHooks.isVideoOrLiveWallpaper(utilsClass, view.context, checkLockBinder = false)) {
            resetSignature()
            if (provider.clearLiveSnapshot()) {
                runOnMainRef?.invoke { onWallpaperUpdatedRef?.invoke() }
            }
            return
        }

        val isSubWatchface = lsRuneClassRef?.let {
            runCatching { XposedHelpers.getStaticBooleanField(it, "WALLPAPER_SUB_WATCHFACE") }.getOrNull()
        } == true
        val which = if (isSubWatchface) {
            WHICH_SUB_WATCHFACE
        } else {
            runCatching { XposedHelpers.getStaticIntField(utilsClass, "sCurrentWhich") }.getOrNull()
                ?: runCatching { XposedHelpers.getIntField(view, "mCurrentWhich") }.getOrNull()
                ?: return
        }

        val available = runCatching {
            XposedHelpers.callStaticMethod(utilsClass, "isCachedWallpaperAvailable", which) as? Boolean
        }.getOrNull() == true
        if (!available) return

        val src = runCatching {
            XposedHelpers.callStaticMethod(utilsClass, "getCachedWallpaper", which) as? Bitmap
        }.getOrNull() ?: return
        if (src.isRecycled || src.width <= 0 || src.height <= 0) return

        val viewW = runCatching { XposedHelpers.getIntField(view, "mViewWidth") }.getOrNull()
            ?.takeIf { it > 0 } ?: view.width
        val viewH = runCatching { XposedHelpers.getIntField(view, "mViewHeight") }.getOrNull()
            ?.takeIf { it > 0 } ?: view.height
        if (viewW <= 0 || viewH <= 0) return

        val displayInfo = runCatching { XposedHelpers.getObjectField(view, "mCurDisplayInfo") }.getOrNull()
        val rotation = displayInfo?.let {
            runCatching { XposedHelpers.getIntField(it, "rotation") }.getOrNull()
        } ?: 0
        val logicalW = displayInfo?.let {
            runCatching { XposedHelpers.getIntField(it, "logicalWidth") }.getOrNull()
        } ?: viewW
        val logicalH = displayInfo?.let {
            runCatching { XposedHelpers.getIntField(it, "logicalHeight") }.getOrNull()
        } ?: viewH
        val orientation = runCatching { XposedHelpers.getIntField(view, "mOrientation") }.getOrNull() ?: 0

        val srcDrawMatrix = runCatching {
            XposedHelpers.getObjectField(view, "mDrawMatrix") as? Matrix
        }.getOrNull()
        val smartCrop = runCatching {
            XposedHelpers.getObjectField(view, "mSmartCroppedResult") as? Rect
        }.getOrNull()
        val colorFilter = runCatching {
            (XposedHelpers.getObjectField(view, "mDrawPaint") as? Paint)?.colorFilter
        }.getOrNull()

        val srcIdentity = System.identityHashCode(src)
        val srcGenId = src.generationId
        val srcW = src.width
        val srcH = src.height

        var published = false
        synchronized(captureLock) {
            val matrixHash = if (srcDrawMatrix != null) {
                srcDrawMatrix.getValues(matrixValues)
                matrixValues.contentHashCode()
            } else {
                0
            }
            val sig = SnapshotSignature(
                srcIdentity = srcIdentity,
                srcGenerationId = srcGenId,
                srcWidth = srcW,
                srcHeight = srcH,
                viewWidth = viewW,
                viewHeight = viewH,
                which = which,
                rotation = rotation,
                orientation = orientation,
                matrixHash = matrixHash,
                smartCropLeft = smartCrop?.left ?: Int.MIN_VALUE,
                smartCropTop = smartCrop?.top ?: Int.MIN_VALUE,
                smartCropRight = smartCrop?.right ?: Int.MIN_VALUE,
                smartCropBottom = smartCrop?.bottom ?: Int.MIN_VALUE,
                colorFilterClassHash = colorFilter?.javaClass?.name?.hashCode() ?: 0,
                colorFilterHash = colorFilter?.hashCode() ?: 0,
            )
            if (!force && sig == lastSignature &&
                provider.getCached(viewW, viewH)?.fromKeyguardWallpaper == true
            ) {
                return
            }

            val cropHint = resolveNearestCropHint(
                view = view,
                hasDisplayInfo = displayInfo != null,
                key = CropHintCacheKey(srcIdentity, srcGenId, viewW, viewH, which, logicalW, logicalH),
            )

            val targetW = max(MIN_SNAPSHOT_DIM, viewW / DOWNSAMPLE_DIVISOR).coerceAtMost(viewW)
            val targetH = max(MIN_SNAPSHOT_DIM, viewH / DOWNSAMPLE_DIVISOR).coerceAtMost(viewH)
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

                val canvas = Canvas(out)
                blitPaint.reset()
                blitPaint.isFilterBitmap = true
                blitPaint.colorFilter = colorFilter

                val sx = targetW.toFloat() / viewW.toFloat()
                val sy = targetH.toFloat() / viewH.toFloat()

                if (cropHint != null && cropHint.width() > 0 && cropHint.height() > 0) {
                    val cw = cropHint.width().toFloat()
                    val ch = cropHint.height().toFloat()
                    val scale = max(viewW.toFloat() / cw, viewH.toFloat() / ch)
                    var tx = (-cropHint.left).toFloat() * scale
                    val scaledW = cw * scale
                    if (scaledW > viewW.toFloat()) {
                        tx = (tx.toDouble() - (scaledW - viewW.toFloat()).toDouble() / 2.0).toFloat()
                    }
                    var ty = (-cropHint.top).toFloat() * scale
                    val scaledH = ch * scale
                    if (scaledH > viewH.toFloat()) {
                        ty = (ty.toDouble() - (scaledH - viewH.toFloat()).toDouble() / 2.0).toFloat()
                    }
                    workMatrix.reset()
                    workMatrix.postScale(scale, scale)
                    workMatrix.postTranslate(Math.round(tx).toFloat(), Math.round(ty).toFloat())
                    workMatrix.postScale(sx, sy)
                    canvas.drawBitmap(drawableBitmap, workMatrix, blitPaint)
                } else {
                    val isLandscape = rotation == 1 || rotation == 3 || orientation == 2
                    val useSmartCrop = isLandscape &&
                        smartCrop != null &&
                        !smartCrop.isEmpty &&
                        runCatching { XposedHelpers.callMethod(view, "canRotate") as? Boolean }.getOrNull() == true &&
                        runCatching { XposedHelpers.callMethod(view, "isSmartCropRequired") as? Boolean }.getOrNull() == true

                    if (useSmartCrop) {
                        destRect.set(0f, 0f, targetW.toFloat(), targetH.toFloat())
                        canvas.drawBitmap(drawableBitmap, smartCrop, destRect, blitPaint)
                    } else {
                        workMatrix.reset()
                        if (srcDrawMatrix != null) {
                            workMatrix.set(srcDrawMatrix)
                        } else {
                            BackdropGeometry.computeCenterCropMatrix(
                                bitmapWidth = drawableBitmap.width,
                                bitmapHeight = drawableBitmap.height,
                                displayWidth = viewW,
                                displayHeight = viewH,
                                winX = 0f,
                                winY = 0f,
                                outMatrix = workMatrix,
                            )
                        }
                        workMatrix.postScale(sx, sy)
                        canvas.drawBitmap(drawableBitmap, workMatrix, blitPaint)
                    }
                }
            } catch (t: Throwable) {
                out.recycle()
                throw t
            } finally {
                blitPaint.colorFilter = null
                tempSwBitmap?.recycle()
            }

            lastSignature = sig
            provider.updateLiveSnapshot(
                WallpaperBlurProvider.WallpaperSnapshot(
                    bitmap = out,
                    displayWidth = viewW,
                    displayHeight = viewH,
                    fromKeyguardWallpaper = true,
                ),
            )
            published = true
            if (loggedFirstSnapshot.compareAndSet(false, true)) {
                XposedBridge.log(
                    "$LOG_TAG: Captured live KeyguardImageWallpaper snapshot " +
                        "${targetW}x$targetH (view=${viewW}x$viewH, which=$which, " +
                        "cropHint=${cropHint != null}, darkFilter=${colorFilter != null})",
                )
            }
        }

        if (published) {
            runOnMainRef?.invoke { onWallpaperUpdatedRef?.invoke() }
        }
    }

    private fun resolveNearestCropHint(
        view: View,
        hasDisplayInfo: Boolean,
        key: CropHintCacheKey,
    ): Rect? {
        if (lastCropHintKey == key) {
            return lastCropHintRect
        }
        val helperClass = intelligentCropHelperClassRef
        val hints = runCatching {
            XposedHelpers.callMethod(view, "getIntelligentCropHints") as? java.util.ArrayList<*>
        }.getOrNull()
        val nearest = if (helperClass != null && !hints.isNullOrEmpty()) {
            val point = if (hasDisplayInfo) Point(key.logicalWidth, key.logicalHeight) else null
            runCatching {
                XposedHelpers.callStaticMethod(
                    helperClass,
                    "getNearestCropHint",
                    arrayOf<Class<*>>(Point::class.java, java.util.ArrayList::class.java),
                    point,
                    hints,
                ) as? Rect
            }.getOrNull()
        } else {
            null
        }
        lastCropHintKey = key
        lastCropHintRect = nearest?.let { Rect(it) }
        return lastCropHintRect
    }

    private fun hookSecQpBlurController(
        qpBlurClass: Class<*>,
        runOnMain: (() -> Unit) -> Unit,
        onBlurReducedChanged: (Boolean) -> Unit,
        onKeyguardStateEntered: () -> Unit,
        onKeyguardStateChanged: (Boolean) -> Unit,
    ) {
        val notifyBlurReduced: (Any) -> Unit = { controller ->
            val reduced = runCatching {
                XposedHelpers.getBooleanField(controller, "mIsBlurReduced")
            }.getOrNull()
            if (reduced != null && reduced != lastBlurReduced) {
                lastBlurReduced = reduced
                runOnMain { onBlurReducedChanged(reduced) }
            }
        }

        // 12-arg constructor -> capture initial mIsBlurReduced state
        runCatching {
            XposedBridge.hookAllConstructors(
                qpBlurClass,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val controller = param.thisObject ?: return
                        notifyBlurReduced(controller)
                    }
                },
            )
        }.onFailure { logHookError("SecQpBlurController.<init>", it) }

        // public final void onChanged(Uri) -> accessibility_reduce_transparency / power saving
        runCatching {
            XposedHelpers.findAndHookMethod(
                qpBlurClass,
                "onChanged",
                Uri::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val controller = param.thisObject ?: return
                        notifyBlurReduced(controller)
                    }
                },
            )
        }.onFailure { logHookError("SecQpBlurController.onChanged(Uri)", it) }

        // public final void onStateChanged(int) -> 1 == KEYGUARD
        runCatching {
            XposedHelpers.findAndHookMethod(
                qpBlurClass,
                "onStateChanged",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val state = param.args.firstOrNull() as? Int ?: return
                        val isKeyguard = state == STATE_KEYGUARD
                        runOnMain {
                            onKeyguardStateChanged(isKeyguard)
                            if (isKeyguard) {
                                onKeyguardStateEntered()
                            }
                        }
                    }
                },
            )
        }.onFailure { logHookError("SecQpBlurController.onStateChanged(int)", it) }
    }

    private fun hookBlurUtilsDiagnostics(blurUtilsClass: Class<*>) {
        // Read-only diagnostics; strictly does NOT alter supportsBlursOnWindows() or applyBlur().
        runCatching {
            XposedBridge.hookAllConstructors(
                blurUtilsClass,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val instance = param.thisObject ?: return
                        val supports = runCatching {
                            XposedHelpers.callMethod(instance, "supportsBlursOnWindows") as? Boolean
                        }.getOrNull()
                        logRuneDiagnosticsOnce(supports)
                    }
                },
            )
        }.onFailure { logHookError("BlurUtils.<init>", it) }
    }

    private fun hookCapturedBlurContainerDiagnostics(capturedContainerClass: Class<*>) {
        // Read-only diagnostics; CapturedBlurContainer only runs for Quick Panel / Bouncer.
        runCatching {
            XposedBridge.hookAllConstructors(
                capturedContainerClass,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!loggedCapturedContainer.compareAndSet(false, true)) return
                        val view = param.thisObject as? View
                        val massive = readStaticBool(qpRuneClassRef, "QUICK_PANEL_BLUR_MASSIVE")
                        XposedBridge.log(
                            "$LOG_TAG: CapturedBlurContainer initialized " +
                                "(visibility=${view?.visibility}, QUICK_PANEL_BLUR_MASSIVE=$massive)",
                        )
                    }
                },
            )
        }.onFailure { logHookError("CapturedBlurContainer.<init>", it) }
    }

    private fun logRuneDiagnosticsOnce(supportsWindowBlur: Boolean?) {
        if (!loggedDiagnostics.compareAndSet(false, true)) return
        val qpBlur = readStaticBool(qpRuneClassRef, "QUICK_PANEL_BLUR")
        val qpDefault = readStaticBool(qpRuneClassRef, "QUICK_PANEL_BLUR_DEFAULT")
        val qpMassive = readStaticBool(qpRuneClassRef, "QUICK_PANEL_BLUR_MASSIVE")
        val capturedWallpaper = readStaticBool(lsRuneClassRef, "WALLPAPER_CAPTURED_BLUR")
        XposedBridge.log(
            "$LOG_TAG: Blur diagnostics (read-only): supportsBlursOnWindows=$supportsWindowBlur, " +
                "QUICK_PANEL_BLUR=$qpBlur, QUICK_PANEL_BLUR_DEFAULT=$qpDefault, " +
                "QUICK_PANEL_BLUR_MASSIVE=$qpMassive, WALLPAPER_CAPTURED_BLUR=$capturedWallpaper",
        )
    }

    private fun readStaticBool(clazz: Class<*>?, fieldName: String): Boolean? {
        if (clazz == null) return null
        return runCatching { XposedHelpers.getStaticBooleanField(clazz, fieldName) }.getOrNull()
    }

    private fun logHookError(where: String, error: Throwable) {
        XposedBridge.log("$LOG_TAG: Failed at $where: ${error.javaClass.simpleName}: ${error.message}")
    }
}
