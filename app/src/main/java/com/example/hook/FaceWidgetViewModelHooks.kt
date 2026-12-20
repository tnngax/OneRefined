package com.example.hook

import android.view.View
import android.view.ViewGroup

/**
 * Hooks ONLY the verified lifecycle, visibility, AOD, and layout methods of
 * com.samsung.android.app.facewidget.FaceWidgetViewModel (from ClockPack Smali).
 *
 * Intentionally does NOT hook a(boolean) (onChangeEditMode) to hide backdrops because the
 * Smali ignores its boolean parameter and unconditionally sets z0 = true; only
 * onCancelEditMode() resets z0 = false.
 */
internal object FaceWidgetViewModelHooks {
    private const val LOG_TAG = "LockBlur"
    const val CLASS_VIEW_MODEL = "com.samsung.android.app.facewidget.FaceWidgetViewModel"

    fun install(
        classLoader: ClassLoader,
        statusViewClass: Class<*>,
        pageStateClass: Class<*>,
        runOnMain: (() -> Unit) -> Unit,
        onViewModelBound: (viewModel: Any, statusView: ViewGroup) -> Unit,
        onDarkAmountChanged: (Float) -> Unit,
        onDozingChanged: (Boolean) -> Unit,
        onStatusViewVisibleChanged: (Boolean) -> Unit,
        onClipLayoutVisibleChanged: (Boolean) -> Unit,
        onWakingUp: () -> Unit,
        onGoingToSleep: () -> Unit,
        onGeometryOrLayoutChanged: (viewModel: Any) -> Unit,
        onViewModelDestroyed: (viewModel: Any) -> Unit,
    ) {
        val vmClass = XposedHelpers.findClassIfExists(CLASS_VIEW_MODEL, classLoader)
        if (vmClass == null) {
            XposedBridge.log("$LOG_TAG: $CLASS_VIEW_MODEL not found in $classLoader; skipping ViewModel hooks.")
            return
        }

        // public final void o(SecKeyguardStatusView) -> binds R, S, U, W, and H.e
        runCatching {
            XposedHelpers.findAndHookMethod(
                vmClass,
                "o",
                statusViewClass,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val vm = param.thisObject ?: return
                        val statusView = param.args.firstOrNull() as? ViewGroup ?: return
                        runOnMain { onViewModelBound(vm, statusView) }
                    }
                },
            )
        }.onFailure { logHookError("FaceWidgetViewModel.o(SecKeyguardStatusView)", it) }

        // public final void setDarkAmount(float)
        runCatching {
            XposedHelpers.findAndHookMethod(
                vmClass,
                "setDarkAmount",
                Float::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val amount = param.args.firstOrNull() as? Float ?: return
                        runOnMain { onDarkAmountChanged(amount) }
                    }
                },
            )
        }.onFailure { logHookError("FaceWidgetViewModel.setDarkAmount(float)", it) }

        // public final void setDozing(boolean)
        runCatching {
            XposedHelpers.findAndHookMethod(
                vmClass,
                "setDozing",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val dozing = param.args.firstOrNull() as? Boolean ?: return
                        runOnMain { onDozingChanged(dozing) }
                    }
                },
            )
        }.onFailure { logHookError("FaceWidgetViewModel.setDozing(boolean)", it) }

        // public final void onKeyguardVisibilityHelperChanged(int) -> 0 means visible
        runCatching {
            XposedHelpers.findAndHookMethod(
                vmClass,
                "onKeyguardVisibilityHelperChanged",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val visibility = param.args.firstOrNull() as? Int ?: return
                        runOnMain { onStatusViewVisibleChanged(visibility == View.VISIBLE) }
                    }
                },
            )
        }.onFailure { logHookError("FaceWidgetViewModel.onKeyguardVisibilityHelperChanged(int)", it) }

        // public final void onStartedGoingToSleep() / onFinishedGoingToSleep()
        listOf("onStartedGoingToSleep", "onFinishedGoingToSleep").forEach { method ->
            runCatching {
                XposedHelpers.findAndHookMethod(
                    vmClass,
                    method,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            runOnMain { onGoingToSleep() }
                        }
                    },
                )
            }.onFailure { logHookError("FaceWidgetViewModel.$method()", it) }
        }

        // public final void onStartedWakingUp() / onFinishedWakingUp()
        listOf("onStartedWakingUp", "onFinishedWakingUp").forEach { method ->
            runCatching {
                XposedHelpers.findAndHookMethod(
                    vmClass,
                    method,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            runOnMain { onWakingUp() }
                        }
                    },
                )
            }.onFailure { logHookError("FaceWidgetViewModel.$method()", it) }
        }

        // public final void n(pages.d) -> setClipLayoutVisibility (writes h.b)
        runCatching {
            XposedHelpers.findAndHookMethod(
                vmClass,
                "n",
                pageStateClass,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val vm = param.thisObject ?: return
                        val visible = readClipLayoutVisible(vm) ?: return
                        runOnMain { onClipLayoutVisibleChanged(visible) }
                    }
                },
            )
        }.onFailure { logHookError("FaceWidgetViewModel.n(pages.d)", it) }

        // Layout, density, fold, scale, gravity, hidden-items, and edit-mode cancel hooks
        val refreshHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val vm = param.thisObject ?: return
                runOnMain { onGeometryOrLayoutChanged(vm) }
            }
        }
        listOf(
            "onDensityOrFontScaleChanged",
            "s",
            "onUpdateLockscreenHiddenItems",
            "onCancelEditMode",
        ).forEach { method ->
            runCatching {
                XposedHelpers.findAndHookMethod(vmClass, method, refreshHook)
            }.onFailure { logHookError("FaceWidgetViewModel.$method()", it) }
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                vmClass,
                "onFolderStateChanged",
                Boolean::class.javaPrimitiveType,
                refreshHook,
            )
        }.onFailure { logHookError("FaceWidgetViewModel.onFolderStateChanged(boolean)", it) }

        // x(boolean, boolean) -> updateLockClockScale
        runCatching {
            XposedHelpers.findAndHookMethod(
                vmClass,
                "x",
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                refreshHook,
            )
        }.onFailure { logHookError("FaceWidgetViewModel.x(boolean,boolean)", it) }

        // u(int, boolean) -> updateGravity
        runCatching {
            XposedHelpers.findAndHookMethod(
                vmClass,
                "u",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                refreshHook,
            )
        }.onFailure { logHookError("FaceWidgetViewModel.u(int,boolean)", it) }

        // v(int, String) -> updateInfoParameters
        runCatching {
            XposedHelpers.findAndHookMethod(
                vmClass,
                "v",
                Int::class.javaPrimitiveType,
                String::class.java,
                refreshHook,
            )
        }.onFailure { logHookError("FaceWidgetViewModel.v(int,String)", it) }

        // Cleanup on plugin destroy or classloader discard
        val destroyHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val vm = param.thisObject ?: return
                runOnMain { onViewModelDestroyed(vm) }
            }
        }
        listOf("onDestroy", "onClassLoaderDiscarded").forEach { method ->
            runCatching {
                XposedHelpers.findAndHookMethod(vmClass, method, destroyHook)
            }.onFailure { logHookError("FaceWidgetViewModel.$method()", it) }
        }
    }

    fun readDozing(viewModel: Any?): Boolean? {
        if (viewModel == null) return null
        return runCatching { XposedHelpers.getBooleanField(viewModel, "c0") }.getOrNull()
    }

    fun readDarkAmount(viewModel: Any?): Float? {
        if (viewModel == null) return null
        return runCatching { XposedHelpers.getFloatField(viewModel, "b0") }.getOrNull()
    }

    fun readClipLayoutVisible(viewModel: Any?): Boolean? {
        if (viewModel == null) return null
        return runCatching {
            val stateObj = XposedHelpers.getObjectField(viewModel, "h") ?: return null
            val clipVisibility = XposedHelpers.getIntField(stateObj, "b")
            clipVisibility == View.VISIBLE
        }.getOrNull()
    }

    private fun logHookError(where: String, error: Throwable) {
        XposedBridge.log("$LOG_TAG: Failed at $where: ${error.javaClass.simpleName}: ${error.message}")
    }
}
