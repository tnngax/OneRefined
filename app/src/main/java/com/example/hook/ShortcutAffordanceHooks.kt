package com.example.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * Hooks the three additional verified SystemUI shortcut classes from the supplied One UI 6.1 Smali:
 *  - com.android.systemui.statusbar.KeyguardShortcutManager
 *  - com.android.systemui.statusbar.KeyguardSecAffordanceView
 *  - com.android.systemui.keyguard.ui.binder.KeyguardSecBottomAreaViewBinder
 *
 * Strictly does NOT hook unverified inner classes or synthetic lambdas (such as
 * `KeyguardSecBottomAreaViewBinder$bind$disposableHandle$1` or `KeyguardSecAffordanceView$$ExternalSyntheticLambda*`).
 */
internal object ShortcutAffordanceHooks {
    private const val LOG_TAG = "LockBlur"
    private const val CLASS_SHORTCUT_MANAGER =
        "com.android.systemui.statusbar.KeyguardShortcutManager"
    private const val CLASS_AFFORDANCE_VIEW =
        "com.android.systemui.statusbar.KeyguardSecAffordanceView"
    private const val CLASS_BOTTOM_AREA_BINDER =
        "com.android.systemui.keyguard.ui.binder.KeyguardSecBottomAreaViewBinder"
    private const val CLASS_BOTTOM_AREA_VIEW_MODEL =
        "com.android.systemui.keyguard.ui.viewmodel.KeyguardBottomAreaViewModel"
    private const val CLASS_SEM_WALLPAPER_COLORS = "android.app.SemWallpaperColors"
    private const val CLASS_WALLPAPER_UTILS = "com.android.systemui.wallpaper.WallpaperUtils"

    // Verified translucent idle circular background resources in KeyguardShortcutManager.getBlendingFgIcon.
    // Opaque active-task / Reduce Transparency pills (0x7f08068c / 0x7f080694) are never stripped.
    private const val RES_BG_TRANSLUCENT_WHITE = 0x7f08068b
    private const val RES_BG_TRANSLUCENT_DARK = 0x7f080692
    private const val RES_SHADOW_WHITE_BG = 0x7f0607fa
    private const val RES_SHADOW_DARK_BG = 0x7f0607f7

    private const val EXTRA_ORIG_RECT_ALPHA = "lockblur_orig_rect_alpha"
    private const val EXPAND_TINT_ALPHA_RATIO = 0.25f
    private const val EXPAND_FADE_THRESHOLD = 204

    private val SHADOW_DARK_OVERRIDE_PACKAGES = setOf(
        "com.samsung.android.oneconnect",
        "com.samsung.android.tvplus",
        "com.samsung.android.aremoji",
        "com.sec.android.mimage.avatarstickers",
    )

    private val hookedLoaders: MutableSet<ClassLoader> =
        Collections.newSetFromMap(WeakHashMap())

    @Volatile
    private var shortcutManagerRef: WeakReference<Any>? = null

    @Volatile
    private var runOnMainRef: (((() -> Unit)) -> Unit)? = null

    private var wallpaperUtilsClassRef: Class<*>? = null

    private class AffordanceFields(
        val isTargetView: Field?,
        val blurPanelView: Field?,
        val rectangleBounds: Field?,
        val rectangleCornerRadius: Field?,
        val rectanglePaint: Field?,
        val centerXOnScreen: Field?,
        val centerYOnScreen: Field?,
        val isRight: Field?,
        val shortcutManager: Field?,
    )

    @Volatile
    private var affordanceFields: AffordanceFields? = null

    @Synchronized
    fun install(
        classLoader: ClassLoader?,
        shortcutController: ShortcutBackdropController,
        runOnMain: (() -> Unit) -> Unit,
        onViewBound: (ViewGroup) -> Unit,
        onBottomWhiteWallpaperRefresh: () -> Unit,
    ): Boolean {
        if (classLoader == null) return false
        if (hookedLoaders.contains(classLoader)) return true

        val managerClass = XposedHelpers.findClassIfExists(CLASS_SHORTCUT_MANAGER, classLoader)
        val affordanceClass = XposedHelpers.findClassIfExists(CLASS_AFFORDANCE_VIEW, classLoader)
        val binderClass = XposedHelpers.findClassIfExists(CLASS_BOTTOM_AREA_BINDER, classLoader)
        if (managerClass == null && affordanceClass == null && binderClass == null) return false

        val actualLoader = managerClass?.classLoader
            ?: affordanceClass?.classLoader
            ?: binderClass?.classLoader
            ?: classLoader
        if (hookedLoaders.contains(actualLoader)) {
            hookedLoaders.add(classLoader)
            return true
        }
        hookedLoaders.add(actualLoader)
        hookedLoaders.add(classLoader)

        runOnMainRef = runOnMain
        wallpaperUtilsClassRef = XposedHelpers.findClassIfExists(CLASS_WALLPAPER_UTILS, actualLoader)

        if (managerClass != null) {
            hookShortcutManager(managerClass, shortcutController, runOnMain)
        }
        if (affordanceClass != null) {
            affordanceFields = resolveAffordanceFields(affordanceClass)
            hookAffordanceView(
                affordanceClass = affordanceClass,
                classLoader = actualLoader,
                shortcutController = shortcutController,
                runOnMain = runOnMain,
                onBottomWhiteWallpaperRefresh = onBottomWhiteWallpaperRefresh,
            )
        }
        if (binderClass != null) {
            hookBottomAreaViewBinder(
                binderClass = binderClass,
                classLoader = actualLoader,
                shortcutController = shortcutController,
                runOnMain = runOnMain,
                onViewBound = onViewBound,
            )
        }

        XposedBridge.log(
            "$LOG_TAG: Installed verified shortcut affordance hooks " +
                "(manager=${managerClass != null}, affordance=${affordanceClass != null}, " +
                "binder=${binderClass != null}) in $actualLoader",
        )
        return true
    }

    /** Asks Samsung's `KeyguardShortcutManager` to re-render both shortcut icons asynchronously. */
    fun requestShortcutIconsRefresh() {
        val invokeRefresh = {
            val manager = shortcutManagerRef?.get()
            if (manager != null) {
                runCatching { XposedHelpers.callMethod(manager, "updateShortcutIcons") }
                    .onFailure { logError("KeyguardShortcutManager.updateShortcutIcons()", it) }
            }
        }
        val runOnMain = runOnMainRef
        if (runOnMain != null) {
            runOnMain(invokeRefresh)
        } else {
            invokeRefresh()
        }
    }

    private fun hookShortcutManager(
        managerClass: Class<*>,
        shortcutController: ShortcutBackdropController,
        runOnMain: (() -> Unit) -> Unit,
    ) {
        runCatching {
            XposedBridge.hookAllConstructors(
                managerClass,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val manager = param.thisObject ?: return
                        shortcutManagerRef = WeakReference(manager)
                    }
                },
            )
        }.onFailure { logError("KeyguardShortcutManager.<init>", it) }

        // public final Drawable getBlendingFgIcon(String, Drawable, boolean, boolean)
        // Executed on mExecutor (background thread). Strip only the translucent idle circle when
        // shortcut blur is active; leave active task toggles and Reduce Transparency pills untouched.
        runCatching {
            XposedHelpers.findAndHookMethod(
                managerClass,
                "getBlendingFgIcon",
                String::class.java,
                Drawable::class.java,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val manager = param.thisObject ?: return
                        shortcutManagerRef = WeakReference(manager)
                        if (!shortcutController.shouldStripNativeIconBackground()) return

                        val isTask = param.args.getOrNull(2) as? Boolean ?: return
                        val isTaskEnabled = param.args.getOrNull(3) as? Boolean ?: return
                        if (isTask && isTaskEnabled) return

                        val drawable = param.args.getOrNull(1) as? Drawable ?: return
                        val pkg = param.args.getOrNull(0) as? String

                        val rendered = runCatching {
                            buildForegroundOnlyIcon(manager, managerClass, pkg, drawable)
                        }.getOrNull() ?: return
                        param.result = rendered
                    }
                },
            )
        }.onFailure { logError("KeyguardShortcutManager.getBlendingFgIcon", it) }

        val syncAfterHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                param.thisObject?.let { shortcutManagerRef = WeakReference(it) }
                runOnMain { shortcutController.sync(requestWallpaperIfMissing = false) }
            }
        }

        // public final void updateShortcuts()
        runCatching {
            XposedHelpers.findAndHookMethod(managerClass, "updateShortcuts", syncAfterHook)
        }.onFailure { logError("KeyguardShortcutManager.updateShortcuts", it) }

        // public final void updateShortcutIcons()
        runCatching {
            XposedHelpers.findAndHookMethod(managerClass, "updateShortcutIcons", syncAfterHook)
        }.onFailure { logError("KeyguardShortcutManager.updateShortcutIcons", it) }

        // public final void updateShortcutIcon(int)
        runCatching {
            XposedHelpers.findAndHookMethod(
                managerClass,
                "updateShortcutIcon",
                Int::class.javaPrimitiveType,
                syncAfterHook,
            )
        }.onFailure { logError("KeyguardShortcutManager.updateShortcutIcon(int)", it) }

        // public final void sendUpdateShortcutViewToCallback(int)
        runCatching {
            XposedHelpers.findAndHookMethod(
                managerClass,
                "sendUpdateShortcutViewToCallback",
                Int::class.javaPrimitiveType,
                syncAfterHook,
            )
        }.onFailure { logError("KeyguardShortcutManager.sendUpdateShortcutViewToCallback(int)", it) }
    }

    private fun buildForegroundOnlyIcon(
        manager: Any,
        managerClass: Class<*>,
        pkg: String?,
        drawable: Drawable,
    ): Drawable? {
        val context = XposedHelpers.getObjectField(manager, "mContext") as? Context ?: return null
        val settingsHelper = XposedHelpers.getObjectField(manager, "mSettingsHelper")
        val reduceTransparency = settingsHelper?.let {
            runCatching { XposedHelpers.callMethod(it, "isReduceTransparencyEnabled") as? Boolean }
                .getOrNull()
        } == true
        if (reduceTransparency) return null

        val isWhite = KeyguardWallpaperHooks.isWhiteKeyguardWallpaper("bottom")
            ?: wallpaperUtilsClassRef?.let { utils ->
                runCatching {
                    XposedHelpers.callStaticMethod(utils, "isWhiteKeyguardWallpaper", "bottom") as? Boolean
                }.getOrNull()
            } ?: return null

        val res = context.resources
        val bgResId = if (isWhite) RES_BG_TRANSLUCENT_WHITE else RES_BG_TRANSLUCENT_DARK
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeResource(res, bgResId, boundsOpts)
        val bgW = boundsOpts.outWidth
        val bgH = boundsOpts.outHeight
        if (bgW <= 0 || bgH <= 0) return null

        val srcBitmap = drawableToBitmap(drawable) ?: return null
        val grayBitmap = XposedHelpers.callMethod(
            manager,
            "grayInvertDrawable",
            arrayOf<Class<*>>(
                Bitmap::class.java,
                Boolean::class.javaPrimitiveType!!,
                String::class.java,
                Boolean::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
            ),
            srcBitmap,
            isWhite,
            pkg,
            false,
            false,
        ) as? Bitmap ?: return null

        val cropped = XposedHelpers.callMethod(
            manager,
            "getCropFg",
            arrayOf<Class<*>>(Bitmap::class.java),
            grayBitmap,
        ) as? Bitmap ?: return null

        val scaled = Bitmap.createScaledBitmap(cropped, bgW, bgH, true)
        val shadowColorRes = if (isWhite && pkg !in SHADOW_DARK_OVERRIDE_PACKAGES) {
            RES_SHADOW_WHITE_BG
        } else {
            RES_SHADOW_DARK_BG
        }
        val shadowColor = context.getColor(shadowColorRes)
        val shadowed = XposedHelpers.callStaticMethod(
            managerClass,
            "imgShadow",
            arrayOf<Class<*>>(Bitmap::class.java, Int::class.javaPrimitiveType!!),
            scaled,
            shadowColor,
        ) as? Bitmap ?: return null

        val output = Bitmap.createBitmap(res.displayMetrics, bgW, bgH, Bitmap.Config.ARGB_8888)
        Canvas(output).drawBitmap(shadowed, 0f, 0f, null)
        return BitmapDrawable(res, output)
    }

    private fun drawableToBitmap(drawable: Drawable): Bitmap? {
        if (drawable is BitmapDrawable) {
            val existing = drawable.bitmap
            if (existing != null && !existing.isRecycled) {
                return existing
            }
        }
        val width = drawable.intrinsicWidth.takeIf { it > 0 } ?: drawable.bounds.width()
        val height = drawable.intrinsicHeight.takeIf { it > 0 } ?: drawable.bounds.height()
        if (width <= 0 || height <= 0) return null
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val oldLeft = drawable.bounds.left
        val oldTop = drawable.bounds.top
        val oldRight = drawable.bounds.right
        val oldBottom = drawable.bounds.bottom
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, width, height)
        drawable.draw(canvas)
        drawable.setBounds(oldLeft, oldTop, oldRight, oldBottom)
        return bitmap
    }

    private fun hookAffordanceView(
        affordanceClass: Class<*>,
        classLoader: ClassLoader,
        shortcutController: ShortcutBackdropController,
        runOnMain: (() -> Unit) -> Unit,
        onBottomWhiteWallpaperRefresh: () -> Unit,
    ) {
        val syncAfterHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                runOnMain { shortcutController.sync(requestWallpaperIfMissing = false) }
            }
        }

        // public final void onAttachedToWindow()
        runCatching {
            XposedHelpers.findAndHookMethod(
                affordanceClass,
                "onAttachedToWindow",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject ?: return
                        val fields = affordanceFields
                        val mgr = runCatching { fields?.shortcutManager?.get(view) }.getOrNull()
                        if (mgr != null) {
                            shortcutManagerRef = WeakReference(mgr)
                        }
                        runOnMain { shortcutController.sync(requestWallpaperIfMissing = false) }
                    }
                },
            )
        }.onFailure { logError("KeyguardSecAffordanceView.onAttachedToWindow", it) }

        // public final void setImageAlpha(float, boolean)
        runCatching {
            XposedHelpers.findAndHookMethod(
                affordanceClass,
                "setImageAlpha",
                Float::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                syncAfterHook,
            )
        }.onFailure { logError("KeyguardSecAffordanceView.setImageAlpha(float,boolean)", it) }

        // public final void setImageScale(float, boolean)
        runCatching {
            XposedHelpers.findAndHookMethod(
                affordanceClass,
                "setImageScale",
                Float::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                syncAfterHook,
            )
        }.onFailure { logError("KeyguardSecAffordanceView.setImageScale(float,boolean)", it) }

        // public final void updatePanelViews(float)
        runCatching {
            XposedHelpers.findAndHookMethod(
                affordanceClass,
                "updatePanelViews",
                Float::class.javaPrimitiveType,
                syncAfterHook,
            )
        }.onFailure { logError("KeyguardSecAffordanceView.updatePanelViews(float)", it) }

        // public final void setVisibility(int)
        runCatching {
            XposedHelpers.findAndHookMethod(
                affordanceClass,
                "setVisibility",
                Int::class.javaPrimitiveType,
                syncAfterHook,
            )
        }.onFailure { logError("KeyguardSecAffordanceView.setVisibility(int)", it) }

        // public final void onLayout(boolean, int, int, int, int)
        runCatching {
            XposedHelpers.findAndHookMethod(
                affordanceClass,
                "onLayout",
                Boolean::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                syncAfterHook,
            )
        }.onFailure { logError("KeyguardSecAffordanceView.onLayout", it) }

        val resetAfterHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val view = param.thisObject as? View ?: return
                val isRight = runCatching { affordanceFields?.isRight?.getBoolean(view) }.getOrNull() == true
                runOnMain {
                    shortcutController.clearExpandPanelEffect(view, isRight)
                    shortcutController.sync(requestWallpaperIfMissing = false)
                }
            }
        }

        // public final void reset()
        runCatching {
            XposedHelpers.findAndHookMethod(affordanceClass, "reset", resetAfterHook)
        }.onFailure { logError("KeyguardSecAffordanceView.reset()", it) }

        // public final void resetBlurRectangleView()
        runCatching {
            XposedHelpers.findAndHookMethod(affordanceClass, "resetBlurRectangleView", resetAfterHook)
        }.onFailure { logError("KeyguardSecAffordanceView.resetBlurRectangleView()", it) }

        // public final void updateStyle(long, SemWallpaperColors)
        val semColorsClass = XposedHelpers.findClassIfExists(CLASS_SEM_WALLPAPER_COLORS, classLoader)
        if (semColorsClass != null) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    affordanceClass,
                    "updateStyle",
                    Long::class.javaPrimitiveType,
                    semColorsClass,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            runOnMain {
                                onBottomWhiteWallpaperRefresh()
                                shortcutController.sync(requestWallpaperIfMissing = false)
                            }
                        }
                    },
                )
            }.onFailure { logError("KeyguardSecAffordanceView.updateStyle", it) }
        }

        // public final void onDraw(Canvas) -> swipe-expand preview rectangle blur when mBlurPanelView == null
        runCatching {
            XposedHelpers.findAndHookMethod(
                affordanceClass,
                "onDraw",
                Canvas::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!shortcutController.shouldDrawExpandPanel()) return
                        val view = param.thisObject as? View ?: return
                        val canvas = param.args.firstOrNull() as? Canvas ?: return
                        if (!canvas.isHardwareAccelerated) return
                        val fields = affordanceFields ?: return

                        runCatching {
                            val isTarget = fields.isTargetView?.getBoolean(view) == true
                            if (!isTarget) return
                            if (fields.blurPanelView?.get(view) != null) return
                            val rect = fields.rectangleBounds?.get(view) as? Rect ?: return
                            if (rect.isEmpty) return
                            val rectPaint = fields.rectanglePaint?.get(view) as? Paint ?: return
                            val origAlpha = rectPaint.alpha
                            if (origAlpha !in 1..254) return

                            val cornerRadius = fields.rectangleCornerRadius?.getInt(view)?.toFloat() ?: 0f
                            val cxScreen = fields.centerXOnScreen?.getInt(view) ?: 0
                            val cyScreen = fields.centerYOnScreen?.getInt(view) ?: 0
                            val isRight = fields.isRight?.getBoolean(view) == true

                            val drawn = shortcutController.drawExpandPanelBackdrop(
                                button = view,
                                canvas = canvas,
                                screenRect = rect,
                                cornerRadiusPx = cornerRadius,
                                centerXOnScreen = cxScreen,
                                centerYOnScreen = cyScreen,
                                paintAlpha = origAlpha,
                                isRight = isRight,
                            )
                            if (drawn) {
                                param.setObjectExtra(EXTRA_ORIG_RECT_ALPHA, origAlpha)
                                rectPaint.alpha = computeAttenuatedRectAlpha(origAlpha)
                            }
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val savedAlpha = param.getObjectExtra(EXTRA_ORIG_RECT_ALPHA) as? Int ?: return
                        param.setObjectExtra(EXTRA_ORIG_RECT_ALPHA, null)
                        val view = param.thisObject ?: return
                        runCatching {
                            val rectPaint = affordanceFields?.rectanglePaint?.get(view) as? Paint
                            rectPaint?.alpha = savedAlpha
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardSecAffordanceView.onDraw(Canvas)", it) }
    }

    private fun hookBottomAreaViewBinder(
        binderClass: Class<*>,
        classLoader: ClassLoader,
        shortcutController: ShortcutBackdropController,
        runOnMain: (() -> Unit) -> Unit,
        onViewBound: (ViewGroup) -> Unit,
    ) {
        val viewClass = XposedHelpers.findClassIfExists(ShortcutHooks.CLASS_BOTTOM_AREA_VIEW, classLoader)
            ?: return
        val vmClass = XposedHelpers.findClassIfExists(CLASS_BOTTOM_AREA_VIEW_MODEL, classLoader)
            ?: return

        // public static final KeyguardSecBottomAreaViewBinder$bind$1 bind(KeyguardSecBottomAreaView, KeyguardBottomAreaViewModel)
        runCatching {
            XposedHelpers.findAndHookMethod(
                binderClass,
                "bind",
                viewClass,
                vmClass,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.args.firstOrNull() as? ViewGroup ?: return
                        runOnMain {
                            onViewBound(view)
                            shortcutController.attach(view)
                            view.post {
                                onViewBound(view)
                                shortcutController.attach(view)
                            }
                        }
                    }
                },
            )
        }.onFailure { logError("KeyguardSecBottomAreaViewBinder.bind", it) }
    }

    private fun computeAttenuatedRectAlpha(origAlpha: Int): Int {
        val reduced = if (origAlpha <= EXPAND_FADE_THRESHOLD) {
            origAlpha * EXPAND_TINT_ALPHA_RATIO
        } else {
            val t = (origAlpha - EXPAND_FADE_THRESHOLD).toFloat() /
                (255 - EXPAND_FADE_THRESHOLD).toFloat()
            val base = origAlpha * EXPAND_TINT_ALPHA_RATIO
            base + (origAlpha - base) * t
        }
        return reduced.roundToInt().coerceIn(0, 255)
    }

    private fun resolveAffordanceFields(clazz: Class<*>): AffordanceFields {
        fun field(name: String): Field? {
            var current: Class<*>? = clazz
            while (current != null && current != Any::class.java) {
                val found = runCatching {
                    current.getDeclaredField(name).apply { isAccessible = true }
                }.getOrNull()
                if (found != null) return found
                current = current.superclass
            }
            return null
        }
        return AffordanceFields(
            isTargetView = field("mIsTargetView"),
            blurPanelView = field("mBlurPanelView"),
            rectangleBounds = field("mRectangleBounds"),
            rectangleCornerRadius = field("mRectangleCornerRadius"),
            rectanglePaint = field("mRectanglePaint"),
            centerXOnScreen = field("mCenterXOnScreen"),
            centerYOnScreen = field("mCenterYOnScreen"),
            isRight = field("mRight"),
            shortcutManager = field("mShortcutManager"),
        )
    }

    private fun logError(where: String, error: Throwable) {
        XposedBridge.log("$LOG_TAG: Failed at $where: ${error.javaClass.simpleName}: ${error.message}")
    }
}
