package com.example.hook

import android.content.Context
import android.net.Uri
import kotlin.math.roundToInt

/**
 * ClockPack-side hooks verified against One UI 6.1 Smali:
 *  - com.samsung.android.app.facewidget.manager.KeyguardClockPositionManager
 *      Blocks external ("Hình nền và phong cách" / Dressroom) position overrides via m() & a(Uri)
 *      when OneRefined free clock positioning is enabled, without adding Dressroom to LSPosed scope.
 *  - com.samsung.android.app.facewidget.KeyguardSidePadding
 *      Loosens horizontal side padding clamp so the clock can move close to outer screen edges.
 *  - com.samsung.android.app.facewidget.SecKeyguardClockPositionAlgorithm
 *      Reads the native minimum top Y bound (`mClockMinY`, `mStatusBarHeight`, `getTopMargin()`).
 */
internal object ClockPositionHooks {
    private const val LOG_TAG = "LockBlur"
    private const val CLASS_POSITION_MANAGER =
        "com.samsung.android.app.facewidget.manager.KeyguardClockPositionManager"
    private const val CLASS_SIDE_PADDING =
        "com.samsung.android.app.facewidget.KeyguardSidePadding"
    private const val CLASS_POSITION_ALGORITHM =
        "com.samsung.android.app.facewidget.SecKeyguardClockPositionAlgorithm"
    private const val EDGE_MARGIN_DP = 6f

    @Volatile
    private var lastNativeMinTopPx: Int = 0

    @Volatile
    private var lastNativeStatusBarHeightPx: Int = 0

    @Volatile
    private var lastNativeClockY: Int = 0

    fun getNativeMinTopPx(): Int = lastNativeMinTopPx

    fun getNativeStatusBarHeightPx(): Int = lastNativeStatusBarHeightPx

    fun getNativeClockY(): Int = lastNativeClockY

    fun install(
        classLoader: ClassLoader,
        isCustomPositionActive: () -> Boolean,
    ) {
        val managerClass = XposedHelpers.findClassIfExists(CLASS_POSITION_MANAGER, classLoader)
        if (managerClass != null) {
            hookPositionManager(managerClass, isCustomPositionActive)
        } else {
            XposedBridge.log("$LOG_TAG: $CLASS_POSITION_MANAGER not found in $classLoader")
        }

        val sidePaddingClass = XposedHelpers.findClassIfExists(CLASS_SIDE_PADDING, classLoader)
        if (sidePaddingClass != null) {
            hookSidePadding(sidePaddingClass, isCustomPositionActive)
        } else {
            XposedBridge.log("$LOG_TAG: $CLASS_SIDE_PADDING not found in $classLoader")
        }

        val algoClass = XposedHelpers.findClassIfExists(CLASS_POSITION_ALGORITHM, classLoader)
        if (algoClass != null) {
            hookPositionAlgorithm(algoClass)
        } else {
            XposedBridge.log("$LOG_TAG: $CLASS_POSITION_ALGORITHM not found in $classLoader")
        }
    }

    private fun hookPositionManager(
        managerClass: Class<*>,
        isCustomPositionActive: () -> Boolean,
    ) {
        // Block Dressroom / external lock_clock_gravity_margin refreshes in m()
        runCatching {
            XposedHelpers.findAndHookMethod(
                managerClass,
                "m",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (isCustomPositionActive()) {
                            param.result = null
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardClockPositionManager.m()", it) }

        // Block external URI updates for u[0] (lock_clock_gravity_margin) only;
        // still allow u[1] (complication_enabled_list) updates.
        runCatching {
            XposedHelpers.findAndHookMethod(
                managerClass,
                "a",
                Uri::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!isCustomPositionActive()) return
                        val uri = param.args.firstOrNull() as? Uri ?: return
                        val uriStr = uri.toString()
                        if (uriStr.contains("lock_clock_gravity_margin")) {
                            param.result = null
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardClockPositionManager.a(Uri)", it) }
    }

    private fun hookSidePadding(
        sidePaddingClass: Class<*>,
        isCustomPositionActive: () -> Boolean,
    ) {
        runCatching {
            XposedHelpers.findAndHookMethod(
                sidePaddingClass,
                "getClockSidePadding",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!isCustomPositionActive()) return
                        val instance = param.thisObject ?: return
                        val original = param.result as? Int ?: return
                        val ctx = runCatching {
                            XposedHelpers.getObjectField(instance, "mContext") as? Context
                        }.getOrNull() ?: return
                        val loosened = (EDGE_MARGIN_DP * ctx.resources.displayMetrics.density)
                            .roundToInt()
                            .coerceAtLeast(0)
                        if (loosened < original) {
                            param.result = loosened
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardSidePadding.getClockSidePadding(boolean)", it) }
    }

    private fun hookPositionAlgorithm(algoClass: Class<*>) {
        // Capture native minimum top Y and native clockY without altering stackScrollerPaddingExpanded.
        runCatching {
            XposedHelpers.findAndHookMethod(
                algoClass,
                "run",
                java.util.ArrayList::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val algo = param.thisObject ?: return
                        val results = param.args.firstOrNull() as? java.util.ArrayList<*> ?: return
                        val statusBarH = runCatching {
                            XposedHelpers.getIntField(algo, "mStatusBarHeight")
                        }.getOrNull() ?: 0
                        val clockMinY = runCatching {
                            XposedHelpers.getIntField(algo, "mClockMinY")
                        }.getOrNull() ?: 0
                        val lockClockY = runCatching {
                            XposedHelpers.getIntField(algo, "mLockClockY")
                        }.getOrNull() ?: 0

                        val topMargin = runCatching {
                            XposedHelpers.callMethod(algo, "getTopMargin") as? Int
                        }.getOrNull() ?: 0

                        if (statusBarH > 0) {
                            lastNativeStatusBarHeightPx = statusBarH
                        }
                        val minTop = maxOf(statusBarH, clockMinY, topMargin.takeIf { it > 0 } ?: 0)
                        if (minTop > 0) {
                            lastNativeMinTopPx = minTop
                        }
                        val resultY = (results.getOrNull(1) as? Int) ?: lockClockY
                        if (resultY > 0) {
                            lastNativeClockY = resultY
                        }
                    }
                },
            )
        }.onFailure { logError("SecKeyguardClockPositionAlgorithm.run(ArrayList)", it) }
    }

    private fun logError(where: String, error: Throwable) {
        XposedBridge.log("$LOG_TAG: Failed at $where: ${error.javaClass.simpleName}: ${error.message}")
    }
}
