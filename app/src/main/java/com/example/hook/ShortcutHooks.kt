package com.example.hook

import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import java.util.Collections
import java.util.WeakHashMap

/**
 * Hooks the two verified SystemUI bottom-area classes from the supplied One UI 6.1 Smali:
 *  - com.android.systemui.statusbar.phone.KeyguardSecBottomAreaView
 *  - com.android.systemui.statusbar.phone.KeyguardSecBottomAreaViewController
 *
 * Companion hooks for `KeyguardShortcutManager`, `KeyguardSecAffordanceView`, and
 * `KeyguardSecBottomAreaViewBinder` live in [ShortcutAffordanceHooks].
 */
internal object ShortcutHooks {
    private const val LOG_TAG = "LockBlur"
    const val CLASS_BOTTOM_AREA_VIEW =
        "com.android.systemui.statusbar.phone.KeyguardSecBottomAreaView"
    const val CLASS_BOTTOM_AREA_CONTROLLER =
        "com.android.systemui.statusbar.phone.KeyguardSecBottomAreaViewController"
    private const val CLASS_CONFIG_DIMENSIONS =
        "com.android.systemui.keyguard.ui.binder.KeyguardSecBottomAreaViewBinder\$ConfigurationBasedDimensions"
    private const val CLASS_AFFORDANCE_VIEW =
        "com.android.systemui.statusbar.KeyguardSecAffordanceView"

    private val hookedLoaders: MutableSet<ClassLoader> =
        Collections.newSetFromMap(WeakHashMap())

    @Synchronized
    fun install(
        classLoader: ClassLoader?,
        shortcutController: ShortcutBackdropController,
        runOnMain: (() -> Unit) -> Unit,
        reloadPrefs: () -> Unit,
        onViewBound: (ViewGroup) -> Unit,
        onViewDetached: () -> Unit,
    ): Boolean {
        if (classLoader == null) return false
        if (hookedLoaders.contains(classLoader)) return true

        val viewClass = XposedHelpers.findClassIfExists(CLASS_BOTTOM_AREA_VIEW, classLoader)
        val controllerClass = XposedHelpers.findClassIfExists(CLASS_BOTTOM_AREA_CONTROLLER, classLoader)
        if (viewClass == null && controllerClass == null) return false

        val actualLoader = viewClass?.classLoader ?: controllerClass?.classLoader ?: classLoader
        if (hookedLoaders.contains(actualLoader)) {
            hookedLoaders.add(classLoader)
            return true
        }
        hookedLoaders.add(actualLoader)
        hookedLoaders.add(classLoader)

        if (viewClass != null) {
            hookBottomAreaView(
                viewClass = viewClass,
                classLoader = actualLoader,
                shortcutController = shortcutController,
                runOnMain = runOnMain,
                reloadPrefs = reloadPrefs,
                onViewBound = onViewBound,
            )
        }
        if (controllerClass != null) {
            hookBottomAreaController(
                controllerClass = controllerClass,
                classLoader = actualLoader,
                shortcutController = shortcutController,
                runOnMain = runOnMain,
                reloadPrefs = reloadPrefs,
                onViewBound = onViewBound,
                onViewDetached = onViewDetached,
            )
        }

        XposedBridge.log(
            "$LOG_TAG: Installed verified shortcut hooks " +
                "(view=${viewClass != null}, controller=${controllerClass != null}) in $actualLoader",
        )
        return true
    }

    private fun hookBottomAreaView(
        viewClass: Class<*>,
        classLoader: ClassLoader,
        shortcutController: ShortcutBackdropController,
        runOnMain: (() -> Unit) -> Unit,
        reloadPrefs: () -> Unit,
        onViewBound: (ViewGroup) -> Unit,
    ) {
        // public final void onFinishInflate()
        runCatching {
            XposedHelpers.findAndHookMethod(
                viewClass,
                "onFinishInflate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? ViewGroup ?: return
                        runOnMain {
                            bindView(view, shortcutController, onViewBound)
                            view.post { bindView(view, shortcutController, onViewBound) }
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardSecBottomAreaView.onFinishInflate", it) }

        // public final void onVisibilityChanged(View, int)
        runCatching {
            XposedHelpers.findAndHookMethod(
                viewClass,
                "onVisibilityChanged",
                View::class.java,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? ViewGroup ?: return
                        val changedView = param.args.getOrNull(0) as? View
                        if (changedView !== view) return
                        val visibility = param.args.getOrNull(1) as? Int ?: return
                        runOnMain {
                            if (visibility == View.VISIBLE) {
                                reloadPrefs()
                                bindView(view, shortcutController, onViewBound)
                            } else {
                                shortcutController.sync(requestWallpaperIfMissing = false)
                            }
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardSecBottomAreaView.onVisibilityChanged", it) }

        // public final void onConfigurationChanged(Configuration)
        runCatching {
            XposedHelpers.findAndHookMethod(
                viewClass,
                "onConfigurationChanged",
                Configuration::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? ViewGroup ?: return
                        runOnMain {
                            shortcutController.sync(requestWallpaperIfMissing = false)
                            view.post { shortcutController.sync(requestWallpaperIfMissing = false) }
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardSecBottomAreaView.onConfigurationChanged", it) }

        // public final WindowInsets onApplyWindowInsets(WindowInsets)
        runCatching {
            XposedHelpers.findAndHookMethod(
                viewClass,
                "onApplyWindowInsets",
                WindowInsets::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        runOnMain {
                            shortcutController.sync(requestWallpaperIfMissing = false)
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardSecBottomAreaView.onApplyWindowInsets", it) }

        // public final void updateLayout()
        runCatching {
            XposedHelpers.findAndHookMethod(
                viewClass,
                "updateLayout",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? ViewGroup ?: return
                        runOnMain {
                            shortcutController.sync(requestWallpaperIfMissing = false)
                            view.post { shortcutController.sync(requestWallpaperIfMissing = false) }
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardSecBottomAreaView.updateLayout", it) }

        // public final void updateShortcutPosition(ConfigurationBasedDimensions)
        val dimensionsClass = XposedHelpers.findClassIfExists(CLASS_CONFIG_DIMENSIONS, classLoader)
        if (dimensionsClass != null) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    viewClass,
                    "updateShortcutPosition",
                    dimensionsClass,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val view = param.thisObject as? ViewGroup ?: return
                            runOnMain {
                                readPluginLockOverlay(view)?.let {
                                    shortcutController.updatePluginLockOverlay(it)
                                }
                                shortcutController.sync(requestWallpaperIfMissing = false)
                                view.post { shortcutController.sync(requestWallpaperIfMissing = false) }
                            }
                        }
                    },
                )
            }.onFailure { logError("KeyguardSecBottomAreaView.updateShortcutPosition", it) }
        }
    }

    private fun hookBottomAreaController(
        controllerClass: Class<*>,
        classLoader: ClassLoader,
        shortcutController: ShortcutBackdropController,
        runOnMain: (() -> Unit) -> Unit,
        reloadPrefs: () -> Unit,
        onViewBound: (ViewGroup) -> Unit,
        onViewDetached: () -> Unit,
    ) {
        // public final void onInit()
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "onInit",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val controller = param.thisObject ?: return
                        runOnMain {
                            bindFromController(controller, shortcutController, onViewBound)
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardSecBottomAreaViewController.onInit", it) }

        // public final void onViewAttached()
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "onViewAttached",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val controller = param.thisObject ?: return
                        runOnMain {
                            reloadPrefs()
                            val view = bindFromController(controller, shortcutController, onViewBound)
                            view?.post { bindFromController(controller, shortcutController, onViewBound) }
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardSecBottomAreaViewController.onViewAttached", it) }

        // public final void onViewDetached()
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "onViewDetached",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val controller = param.thisObject ?: return
                        runOnMain {
                            val view = readControllerView(controller)
                            if (view == null || shortcutController.isAttachedTo(view)) {
                                shortcutController.detach()
                                onViewDetached()
                            }
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardSecBottomAreaViewController.onViewDetached", it) }

        // public final void onViewModeChanged(int)
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "onViewModeChanged",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val controller = param.thisObject ?: return
                        val mode = param.args.firstOrNull() as? Int ?: return
                        runOnMain {
                            shortcutController.updatePluginLockOverlay(mode == 1)
                            syncControllerFlags(controller, readControllerView(controller), shortcutController)
                            shortcutController.sync(requestWallpaperIfMissing = false)
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardSecBottomAreaViewController.onViewModeChanged", it) }

        // public final void setAffordanceAlpha(float)
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "setAffordanceAlpha",
                Float::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        runOnMain {
                            shortcutController.sync(requestWallpaperIfMissing = false)
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardSecBottomAreaViewController.setAffordanceAlpha", it) }

        // public final void setDozing(boolean) -> hide BEFORE visibility swap when entering AOD
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "setDozing",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val dozing = param.args.firstOrNull() as? Boolean ?: return
                        if (dozing) {
                            runOnMain { shortcutController.updateControllerDozing(true) }
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val controller = param.thisObject ?: return
                        val dozing = param.args.firstOrNull() as? Boolean ?: return
                        if (!dozing) {
                            runOnMain {
                                shortcutController.updateControllerDozing(false)
                                syncControllerFlags(controller, readControllerView(controller), shortcutController)
                                shortcutController.sync(requestWallpaperIfMissing = true)
                            }
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardSecBottomAreaViewController.setDozing", it) }

        // public final void setUserSetupComplete(boolean)
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "setUserSetupComplete",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val controller = param.thisObject ?: return
                        runOnMain {
                            syncControllerFlags(controller, readControllerView(controller), shortcutController)
                            shortcutController.sync(requestWallpaperIfMissing = false)
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardSecBottomAreaViewController.setUserSetupComplete", it) }

        // public final void onUnlockedChanged()
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "onUnlockedChanged",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val controller = param.thisObject ?: return
                        runOnMain {
                            syncControllerFlags(controller, readControllerView(controller), shortcutController)
                            shortcutController.sync(requestWallpaperIfMissing = false)
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardSecBottomAreaViewController.onUnlockedChanged", it) }

        // public final void onDensityOrFontScaleChanged(boolean)
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "onDensityOrFontScaleChanged",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val controller = param.thisObject ?: return
                        runOnMain {
                            val view = bindFromController(controller, shortcutController, onViewBound)
                            view?.post { shortcutController.sync(requestWallpaperIfMissing = false) }
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardSecBottomAreaViewController.onDensityOrFontScaleChanged", it) }

        // public final void updateBottomView()
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "updateBottomView",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        runOnMain {
                            shortcutController.sync(requestWallpaperIfMissing = false)
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardSecBottomAreaViewController.updateBottomView", it) }

        // public final void updateCustomShortcutIcon(KeyguardSecAffordanceView, int, boolean)
        val affordanceClass = XposedHelpers.findClassIfExists(CLASS_AFFORDANCE_VIEW, classLoader)
        if (affordanceClass != null) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    controllerClass,
                    "updateCustomShortcutIcon",
                    affordanceClass,
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val controller = param.thisObject ?: return
                            runOnMain {
                                val view = bindFromController(controller, shortcutController, onViewBound)
                                view?.post { shortcutController.sync(requestWallpaperIfMissing = false) }
                            }
                        }
                    },
                )
            }.onFailure { logError("KeyguardSecBottomAreaViewController.updateCustomShortcutIcon", it) }
        }
    }

    private fun bindView(
        view: ViewGroup,
        shortcutController: ShortcutBackdropController,
        onViewBound: (ViewGroup) -> Unit,
    ) {
        onViewBound(view)
        readPluginLockOverlay(view)?.let { shortcutController.updatePluginLockOverlay(it) }
        shortcutController.attach(view)
    }

    private fun bindFromController(
        controller: Any,
        shortcutController: ShortcutBackdropController,
        onViewBound: (ViewGroup) -> Unit,
    ): ViewGroup? {
        val view = readControllerView(controller)
        if (view != null) {
            onViewBound(view)
        }
        syncControllerFlags(controller, view, shortcutController)
        if (view != null) {
            shortcutController.attach(view)
        }
        return view
    }

    private fun syncControllerFlags(
        controller: Any,
        view: ViewGroup?,
        shortcutController: ShortcutBackdropController,
    ) {
        val dozing = runCatching { XposedHelpers.getBooleanField(controller, "isDozing") }.getOrNull()
        val allDisabled = runCatching {
            XposedHelpers.getBooleanField(controller, "isAllShortcutDisabled")
        }.getOrNull()
        val shouldDisable = if (view != null) {
            runCatching {
                XposedHelpers.callMethod(controller, "shouldDisableShortcut") as? Boolean
            }.getOrNull()
        } else {
            null
        }
        val overlay = view?.let { readPluginLockOverlay(it) }
        shortcutController.updateControllerFlags(
            dozing = dozing,
            allDisabled = allDisabled,
            shouldDisable = shouldDisable,
            pluginLockOverlay = overlay,
        )
    }

    private fun readControllerView(controller: Any): ViewGroup? {
        return runCatching { XposedHelpers.getObjectField(controller, "mView") as? ViewGroup }.getOrNull()
    }

    private fun readPluginLockOverlay(view: ViewGroup): Boolean? {
        return runCatching { XposedHelpers.getBooleanField(view, "isPluginLockOverlayView") }.getOrNull()
    }

    private fun logError(where: String, error: Throwable) {
        XposedBridge.log("$LOG_TAG: Failed at $where: ${error.javaClass.simpleName}: ${error.message}")
    }
}
