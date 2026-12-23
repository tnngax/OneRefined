package com.example.hook

import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout

/**
 * Installs verified LSPosed hooks for the three ClockPack Smali classes supplied later:
 *  - com.samsung.android.app.facewidget.pages.clock.FaceWidgetClockPage
 *  - com.samsung.android.app.facewidget.complication.ComplicationContainer
 *  - com.samsung.android.app.facewidget.complication.d
 */
internal object ClockPageAndComplicationHooks {
    const val CLASS_CLOCK_PAGE = "com.samsung.android.app.facewidget.pages.clock.FaceWidgetClockPage"
    const val CLASS_COMPLICATION_CONTAINER = "com.samsung.android.app.facewidget.complication.ComplicationContainer"
    private const val CLASS_COMPLICATION_CONTROLLER = "com.samsung.android.app.facewidget.complication.d"
    private const val CLASS_REFRESH_REASON_ENUM = "com.samsung.android.app.facewidget.e"
    private const val LOG_TAG = "LockBlur"

    fun install(
        classLoader: ClassLoader,
        clockController: ClockBackdropController,
        complicationController: ComplicationBackdropController,
        runOnMain: (() -> Unit) -> Unit,
        reloadPrefs: () -> Unit,
        isFullscreenClock: (FrameLayout) -> Boolean,
        isAodState: (Enum<*>?) -> Boolean,
        onClockGravityChanged: (() -> Unit)? = null,
    ) {
        val clockPageClass = XposedHelpers.findClassIfExists(CLASS_CLOCK_PAGE, classLoader)
        if (clockPageClass != null) {
            hookFaceWidgetClockPage(
                clockPageClass = clockPageClass,
                classLoader = classLoader,
                clockController = clockController,
                complicationController = complicationController,
                runOnMain = runOnMain,
                reloadPrefs = reloadPrefs,
                isFullscreenClock = isFullscreenClock,
                isAodState = isAodState,
                onClockGravityChanged = onClockGravityChanged,
            )
        }

        val containerClass = XposedHelpers.findClassIfExists(CLASS_COMPLICATION_CONTAINER, classLoader)
        if (containerClass != null) {
            hookComplicationContainer(containerClass, complicationController, runOnMain)
        }

        val compControllerClass = XposedHelpers.findClassIfExists(CLASS_COMPLICATION_CONTROLLER, classLoader)
        if (compControllerClass != null) {
            hookComplicationController(compControllerClass, complicationController, runOnMain)
        }
    }

    private fun bindClockPage(
        page: FrameLayout,
        clockController: ClockBackdropController,
        isFullscreenClock: (FrameLayout) -> Boolean,
        isAodState: (Enum<*>?) -> Boolean,
    ) {
        if (isFullscreenClock(page)) return
        val holder = runCatching { XposedHelpers.getObjectField(page, "D") as? ViewGroup }.getOrNull()
        val clockView = runCatching { XposedHelpers.getObjectField(page, "H") as? View }.getOrNull()
        val stateEnum = runCatching { XposedHelpers.getObjectField(page, "u") as? Enum<*> }.getOrNull()
        val isDozing = runCatching { XposedHelpers.getBooleanField(page, "k0") }.getOrNull() ?: false
        val darkAmount = runCatching { XposedHelpers.getFloatField(page, "f0") }.getOrNull() ?: 0f

        clockController.updatePageState(aodOrHidden = isAodState(stateEnum), fullscreen = false)
        clockController.updateDozing(isDozing)
        clockController.updateDarkAmount(darkAmount)
        clockController.attachClockPage(page, holder, clockView)
    }

    private fun hookFaceWidgetClockPage(
        clockPageClass: Class<*>,
        classLoader: ClassLoader,
        clockController: ClockBackdropController,
        complicationController: ComplicationBackdropController,
        runOnMain: (() -> Unit) -> Unit,
        reloadPrefs: () -> Unit,
        isFullscreenClock: (FrameLayout) -> Boolean,
        isAodState: (Enum<*>?) -> Boolean,
        onClockGravityChanged: (() -> Unit)?,
    ) {
        // public final void onAttachedToWindow()
        runCatching {
            XposedHelpers.findAndHookMethod(
                clockPageClass,
                "onAttachedToWindow",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            reloadPrefs()
                            bindClockPage(page, clockController, isFullscreenClock, isAodState)
                            page.post { bindClockPage(page, clockController, isFullscreenClock, isAodState) }
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetClockPage.onAttachedToWindow", it) }

        // public final void onDetachedFromWindow()
        runCatching {
            XposedHelpers.findAndHookMethod(
                clockPageClass,
                "onDetachedFromWindow",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            if (clockController.isAttachedTo(page)) {
                                clockController.detach()
                            }
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetClockPage.onDetachedFromWindow", it) }

        // public final void E() -> updateContentsView() (may return before calling super.E())
        runCatching {
            XposedHelpers.findAndHookMethod(
                clockPageClass,
                "E",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            bindClockPage(page, clockController, isFullscreenClock, isAodState)
                            page.post { bindClockPage(page, clockController, isFullscreenClock, isAodState) }
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetClockPage.E()", it) }

        // public final void g(View) -> initViews(rootView); updates H and Knox visibility
        runCatching {
            XposedHelpers.findAndHookMethod(
                clockPageClass,
                "g",
                View::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            bindClockPage(page, clockController, isFullscreenClock, isAodState)
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetClockPage.g(View)", it) }

        // public final void I() -> updateClockPadding()
        runCatching {
            XposedHelpers.findAndHookMethod(
                clockPageClass,
                "I",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            if (isFullscreenClock(page)) return@runOnMain
                            clockController.requestGeometryRefresh()
                            page.post { clockController.requestGeometryRefresh() }
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetClockPage.I()", it) }

        // public final void o() -> onGravityChanged()
        runCatching {
            XposedHelpers.findAndHookMethod(
                clockPageClass,
                "o",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            if (isFullscreenClock(page)) return@runOnMain
                            onClockGravityChanged?.invoke()
                            clockController.requestGeometryRefresh()
                            page.post { clockController.requestGeometryRefresh() }
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetClockPage.o()", it) }

        // public final void q() -> onPageTransitionEnded(); also resets complication translationY
        runCatching {
            XposedHelpers.findAndHookMethod(
                clockPageClass,
                "q",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            bindClockPage(page, clockController, isFullscreenClock, isAodState)
                            complicationController.sync(requestWallpaperIfMissing = false)
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetClockPage.q()", it) }

        // public void setDarkAmount(float) -> overrides FaceWidgetPage without calling super
        runCatching {
            XposedHelpers.findAndHookMethod(
                clockPageClass,
                "setDarkAmount",
                Float::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        val amount = param.args.firstOrNull() as? Float ?: return
                        runOnMain {
                            if (isFullscreenClock(page)) return@runOnMain
                            clockController.updateDarkAmount(amount)
                            complicationController.updateDarkAmount(amount)
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetClockPage.setDarkAmount(float)", it) }

        // public final void L(boolean) -> sets k0 (isDozing)
        runCatching {
            XposedHelpers.findAndHookMethod(
                clockPageClass,
                "L",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        val dozing = param.args.firstOrNull() as? Boolean ?: return
                        runOnMain {
                            if (isFullscreenClock(page)) return@runOnMain
                            clockController.updateDozing(dozing)
                            complicationController.updateDozing(dozing)
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetClockPage.L(boolean)", it) }

        // public final void s() -> onStartedGoingToSleep()
        runCatching {
            XposedHelpers.findAndHookMethod(
                clockPageClass,
                "s",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            if (isFullscreenClock(page)) return@runOnMain
                            clockController.updateDozing(true)
                            complicationController.updateDozing(true)
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetClockPage.s()", it) }

        // public final void u() -> onScreenTurnedOn()
        runCatching {
            XposedHelpers.findAndHookMethod(
                clockPageClass,
                "u",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            if (isFullscreenClock(page)) return@runOnMain
                            reloadPrefs()
                            clockController.updateDozing(false)
                            complicationController.updateDozing(false)
                            bindClockPage(page, clockController, isFullscreenClock, isAodState)
                            complicationController.sync(requestWallpaperIfMissing = true)
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetClockPage.u()", it) }

        // public final void onConfigurationChanged(Configuration)
        runCatching {
            XposedHelpers.findAndHookMethod(
                clockPageClass,
                "onConfigurationChanged",
                Configuration::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            if (isFullscreenClock(page)) return@runOnMain
                            clockController.requestGeometryRefresh()
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetClockPage.onConfigurationChanged", it) }

        // public final varargs void z(facewidget.e, Object[]) -> refreshViews (scale/color/ui_mode)
        val reasonClass = XposedHelpers.findClassIfExists(CLASS_REFRESH_REASON_ENUM, classLoader)
        if (reasonClass != null) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    clockPageClass,
                    "z",
                    reasonClass,
                    Array<Any>::class.java,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val page = param.thisObject as? FrameLayout ?: return
                            runOnMain {
                                if (isFullscreenClock(page)) return@runOnMain
                                clockController.requestGeometryRefresh()
                            }
                        }
                    },
                )
            }.onFailure { logError("FaceWidgetClockPage.z(e,Object[])", it) }
        }
    }

    private fun hookComplicationContainer(
        containerClass: Class<*>,
        complicationController: ComplicationBackdropController,
        runOnMain: (() -> Unit) -> Unit,
    ) {
        // public ComplicationContainer(Context, AttributeSet)
        runCatching {
            XposedBridge.hookAllConstructors(
                containerClass,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val container = param.thisObject as? ViewGroup ?: return
                        runOnMain {
                            complicationController.attach(container)
                            container.post { complicationController.attach(container) }
                        }
                    }
                },
            )
        }.onFailure { logError("ComplicationContainer.<init>", it) }
    }

    private fun hookComplicationController(
        controllerClass: Class<*>,
        complicationController: ComplicationBackdropController,
        runOnMain: (() -> Unit) -> Unit,
    ) {
        fun readContainer(controller: Any?): ViewGroup? {
            if (controller == null) return null
            return runCatching { XposedHelpers.getObjectField(controller, "e") as? ViewGroup }.getOrNull()
        }

        // public final void a() -> starts ComplicationWidgetPluginController
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "a",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val controller = param.thisObject
                        runOnMain {
                            val container = readContainer(controller) ?: return@runOnMain
                            complicationController.attach(container)
                            container.postDelayed({ complicationController.sync(false) }, 250L)
                        }
                    }
                },
            )
        }.onFailure { logError("complication.d.a()", it) }

        // public final void b(boolean) -> hides (alpha 0) or restores (alpha 1) when Rune c.X is false
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "b",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val controller = param.thisObject
                        val hide = param.args.firstOrNull() as? Boolean ?: return
                        runOnMain {
                            val container = readContainer(controller)
                            if (container != null) {
                                complicationController.attach(container)
                            }
                            val alphaHidden = hide && (container == null || container.alpha <= 0.01f)
                            complicationController.updateControllerHidden(alphaHidden)
                        }
                    }
                },
            )
        }.onFailure { logError("complication.d.b(boolean)", it) }

        // public final void c(boolean, boolean, boolean) -> sets container visibility (0 or 8)
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "c",
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val controller = param.thisObject
                        runOnMain {
                            val container = readContainer(controller) ?: return@runOnMain
                            complicationController.attach(container)
                            complicationController.updateControllerHidden(container.visibility != View.VISIBLE)
                            complicationController.sync(requestWallpaperIfMissing = false)
                        }
                    }
                },
            )
        }.onFailure { logError("complication.d.c(boolean,boolean,boolean)", it) }
    }

    private fun logError(where: String, error: Throwable) {
        XposedBridge.log("$LOG_TAG: Failed at $where: ${error.javaClass.simpleName}: ${error.message}")
    }
}
