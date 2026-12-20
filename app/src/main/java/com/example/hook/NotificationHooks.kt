package com.example.hook

import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.view.View
import java.lang.reflect.Field
import java.util.Collections
import java.util.WeakHashMap

/**
 * Hooks ONLY the three verified One UI 6.1 SystemUI notification classes from the supplied Smali:
 *  - com.android.systemui.statusbar.notification.row.NotificationBackgroundView
 *  - com.android.systemui.statusbar.notification.row.ActivatableNotificationView
 *  - com.android.systemui.statusbar.notification.row.ExpandableNotificationRow
 *
 * Strictly does NOT hook NotificationShelf, NotificationStackScrollLayout, NotificationColorPicker,
 * or SettingsHelper (Smali not supplied), and never replaces `NotificationBackgroundView.mBackground`.
 */
internal object NotificationHooks {
    private const val LOG_TAG = "LockBlur"
    private const val CLASS_NOTIFICATION_BG_VIEW =
        "com.android.systemui.statusbar.notification.row.NotificationBackgroundView"
    private const val CLASS_ACTIVATABLE_VIEW =
        "com.android.systemui.statusbar.notification.row.ActivatableNotificationView"
    private const val CLASS_EXPANDABLE_ROW =
        "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow"

    private val hookedLoaders: MutableSet<ClassLoader> =
        Collections.newSetFromMap(WeakHashMap())

    private class BgFields(
        val background: Field?,
        val onKeyguard: Field?,
        val isPinned: Field?,
        val expandAnimationRunning: Field?,
        val clipTopAmount: Field?,
        val clipBottomAmount: Field?,
        val actualHeight: Field?,
        val actualWidth: Field?,
        val bottomIsRounded: Field?,
        val bottomAmountClips: Field?,
        val cornerRadii: Field?,
        val tintColor: Field?,
        val drawableAlpha: Field?,
    )

    private class ActivatableFields(
        val backgroundNormal: Field?,
        val dimmed: Field?,
        val bgTint: Field?,
    )

    private class RowFields(
        val onKeyguard: Field?,
    )

    @Volatile
    private var bgFields: BgFields? = null

    @Volatile
    private var activatableFields: ActivatableFields? = null

    @Volatile
    private var rowFields: RowFields? = null

    @Volatile
    private var expandableRowClassRef: Class<*>? = null

    @Synchronized
    fun install(
        classLoader: ClassLoader?,
        controller: NotificationBackdropController,
        onViewBound: (View) -> Unit,
    ): Boolean {
        if (classLoader == null) return false
        if (hookedLoaders.contains(classLoader)) return true

        val bgClass = XposedHelpers.findClassIfExists(CLASS_NOTIFICATION_BG_VIEW, classLoader)
            ?: return false
        val activatableClass = XposedHelpers.findClassIfExists(CLASS_ACTIVATABLE_VIEW, classLoader)
        val rowClass = XposedHelpers.findClassIfExists(CLASS_EXPANDABLE_ROW, classLoader)

        val actualLoader = bgClass.classLoader ?: classLoader
        if (hookedLoaders.contains(actualLoader)) {
            hookedLoaders.add(classLoader)
            return true
        }
        hookedLoaders.add(actualLoader)
        hookedLoaders.add(classLoader)

        bgFields = resolveBgFields(bgClass)
        if (activatableClass != null) {
            activatableFields = resolveActivatableFields(activatableClass)
        }
        if (rowClass != null) {
            rowFields = resolveRowFields(rowClass)
            expandableRowClassRef = rowClass
        }

        hookBackgroundView(bgClass, controller, onViewBound)
        if (activatableClass != null) {
            hookActivatableView(activatableClass, controller)
        }
        if (rowClass != null) {
            hookExpandableRow(rowClass, controller, onViewBound)
        }

        XposedBridge.log(
            "$LOG_TAG: Installed verified notification hooks " +
                "(bgView=true, activatable=${activatableClass != null}, " +
                "row=${rowClass != null}) in $actualLoader",
        )
        return true
    }

    private fun hookBackgroundView(
        bgClass: Class<*>,
        controller: NotificationBackdropController,
        onViewBound: (View) -> Unit,
    ) {
        // public final void setCustomBackground(Drawable)
        runCatching {
            XposedHelpers.findAndHookMethod(
                bgClass,
                "setCustomBackground",
                Drawable::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        if (expandableRowClassRef?.isInstance(view.parent) != true) return
                        val onKeyguard = runCatching {
                            bgFields?.onKeyguard?.getBoolean(view)
                        }.getOrNull()
                        onViewBound(view)
                        controller.registerView(view, onKeyguard)
                        controller.invalidateView(view)
                    }
                },
            )
        }.onFailure { logError("NotificationBackgroundView.setCustomBackground", it) }

        // public final void onDraw(Canvas)
        runCatching {
            XposedHelpers.findAndHookMethod(
                bgClass,
                "onDraw",
                Canvas::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        if (!controller.isGloballyActive()) {
                            controller.markInactiveIfTracked(view)
                            return
                        }
                        val canvas = param.args.firstOrNull() as? Canvas ?: return
                        val fields = bgFields ?: return
                        val actFields = activatableFields ?: return

                        val parent = view.parent
                        if (parent == null || expandableRowClassRef?.isInstance(parent) != true) {
                            controller.markInactiveIfTracked(view)
                            return
                        }

                        val params = runCatching {
                            val onKeyguard = fields.onKeyguard?.getBoolean(view) == true
                            if (!onKeyguard) return@runCatching null
                            val expandRunning = fields.expandAnimationRunning?.getBoolean(view) == true
                            if (expandRunning) return@runCatching null
                            val isPinned = fields.isPinned?.getBoolean(view) == true
                            if (isPinned) return@runCatching null
                            val background = fields.background?.get(view) as? Drawable
                                ?: return@runCatching null

                            val dimmed = actFields.dimmed?.getBoolean(parent) == true
                            val bgTint = actFields.bgTint?.getInt(parent) ?: 0
                            NotificationBackdropController.DrawParams(
                                background = background,
                                onKeyguard = true,
                                dimmed = dimmed,
                                isPinned = false,
                                expandAnimationRunning = false,
                                clipTop = fields.clipTopAmount?.getInt(view) ?: 0,
                                clipBottom = fields.clipBottomAmount?.getInt(view) ?: 0,
                                actualHeight = fields.actualHeight?.getInt(view) ?: -1,
                                actualWidth = fields.actualWidth?.getInt(view) ?: -1,
                                bottomIsRounded = fields.bottomIsRounded?.getBoolean(view) == true,
                                bottomAmountClips = fields.bottomAmountClips?.getBoolean(view) != false,
                                cornerRadii = fields.cornerRadii?.get(view) as? FloatArray,
                                tintColor = fields.tintColor?.getInt(view) ?: 0,
                                bgTint = bgTint,
                                drawableAlpha = fields.drawableAlpha?.getInt(view) ?: 255,
                            )
                        }.getOrNull()

                        if (params == null) {
                            controller.markInactiveIfTracked(view)
                            return
                        }

                        onViewBound(view)
                        val drawn = runCatching {
                            controller.drawIfActive(view, canvas, params)
                        }.onFailure { logError("NotificationBackdropController.drawIfActive", it) }
                            .getOrDefault(false)
                        if (drawn) {
                            param.result = null
                        }
                    }
                },
            )
        }.onFailure { logError("NotificationBackgroundView.onDraw", it) }
    }

    private fun hookActivatableView(
        activatableClass: Class<*>,
        controller: NotificationBackdropController,
    ) {
        val invalidateIfRow = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val instance = param.thisObject ?: return
                if (expandableRowClassRef?.isInstance(instance) != true) return
                val bg = readBackgroundNormal(instance) ?: return
                controller.invalidateView(bg)
            }
        }

        // public final void setDimmed(boolean, boolean)
        runCatching {
            XposedHelpers.findAndHookMethod(
                activatableClass,
                "setDimmed",
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val instance = param.thisObject ?: return
                        if (expandableRowClassRef?.isInstance(instance) != true) return
                        val bg = readBackgroundNormal(instance) ?: return
                        controller.registerView(bg)
                        controller.invalidateView(bg)
                    }
                },
            )
        }.onFailure { logError("ActivatableNotificationView.setDimmed", it) }

        // public final void updateCurrentBackgroundDimmedAlpha()
        runCatching {
            XposedHelpers.findAndHookMethod(
                activatableClass,
                "updateCurrentBackgroundDimmedAlpha",
                invalidateIfRow,
            )
        }.onFailure { logError("ActivatableNotificationView.updateCurrentBackgroundDimmedAlpha", it) }

        // public final void updateBackground()
        runCatching {
            XposedHelpers.findAndHookMethod(
                activatableClass,
                "updateBackground",
                invalidateIfRow,
            )
        }.onFailure { logError("ActivatableNotificationView.updateBackground", it) }

        // public void setBackgroundTintColor(int)
        runCatching {
            XposedHelpers.findAndHookMethod(
                activatableClass,
                "setBackgroundTintColor",
                Int::class.javaPrimitiveType,
                invalidateIfRow,
            )
        }.onFailure { logError("ActivatableNotificationView.setBackgroundTintColor", it) }
    }

    private fun hookExpandableRow(
        rowClass: Class<*>,
        controller: NotificationBackdropController,
        onViewBound: (View) -> Unit,
    ) {
        // public final void setOnKeyguard(boolean)
        runCatching {
            XposedHelpers.findAndHookMethod(
                rowClass,
                "setOnKeyguard",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val row = param.thisObject ?: return
                        val onKeyguard = param.args.firstOrNull() as? Boolean ?: return
                        val bg = readBackgroundNormal(row) ?: return
                        onViewBound(bg)
                        controller.registerView(bg, onKeyguard = onKeyguard)
                        controller.invalidateView(bg)
                    }
                },
            )
        }.onFailure { logError("ExpandableNotificationRow.setOnKeyguard", it) }

        // public final void setExpandAnimationRunning(boolean)
        runCatching {
            XposedHelpers.findAndHookMethod(
                rowClass,
                "setExpandAnimationRunning",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val row = param.thisObject ?: return
                        controller.invalidateView(readBackgroundNormal(row))
                    }
                },
            )
        }.onFailure { logError("ExpandableNotificationRow.setExpandAnimationRunning", it) }

        val invalidateOnKeyguardMove = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (!controller.isGloballyActive()) return
                val row = param.thisObject ?: return
                val onKeyguard = runCatching { rowFields?.onKeyguard?.getBoolean(row) }.getOrNull() == true
                if (!onKeyguard) return
                controller.invalidateView(readBackgroundNormal(row))
            }
        }

        // public final void setTranslation(float)
        runCatching {
            XposedHelpers.findAndHookMethod(
                rowClass,
                "setTranslation",
                Float::class.javaPrimitiveType,
                invalidateOnKeyguardMove,
            )
        }.onFailure { logError("ExpandableNotificationRow.setTranslation", it) }

        // public final void resetTranslation()
        runCatching {
            XposedHelpers.findAndHookMethod(
                rowClass,
                "resetTranslation",
                invalidateOnKeyguardMove,
            )
        }.onFailure { logError("ExpandableNotificationRow.resetTranslation", it) }
    }

    private fun readBackgroundNormal(activatable: Any): View? {
        return runCatching { activatableFields?.backgroundNormal?.get(activatable) as? View }.getOrNull()
    }

    private fun resolveBgFields(clazz: Class<*>): BgFields {
        return BgFields(
            background = findField(clazz, "mBackground"),
            onKeyguard = findField(clazz, "mOnKeyguard"),
            isPinned = findField(clazz, "mIsPinned"),
            expandAnimationRunning = findField(clazz, "mExpandAnimationRunning"),
            clipTopAmount = findField(clazz, "mClipTopAmount"),
            clipBottomAmount = findField(clazz, "mClipBottomAmount"),
            actualHeight = findField(clazz, "mActualHeight"),
            actualWidth = findField(clazz, "mActualWidth"),
            bottomIsRounded = findField(clazz, "mBottomIsRounded"),
            bottomAmountClips = findField(clazz, "mBottomAmountClips"),
            cornerRadii = findField(clazz, "mCornerRadii"),
            tintColor = findField(clazz, "mTintColor"),
            drawableAlpha = findField(clazz, "mDrawableAlpha"),
        )
    }

    private fun resolveActivatableFields(clazz: Class<*>): ActivatableFields {
        return ActivatableFields(
            backgroundNormal = findField(clazz, "mBackgroundNormal"),
            dimmed = findField(clazz, "mDimmed"),
            bgTint = findField(clazz, "mBgTint"),
        )
    }

    private fun resolveRowFields(clazz: Class<*>): RowFields {
        return RowFields(
            onKeyguard = findField(clazz, "mOnKeyguard"),
        )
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

    private fun logError(where: String, error: Throwable) {
        XposedBridge.log("$LOG_TAG: Failed at $where: ${error.javaClass.simpleName}: ${error.message}")
    }
}
