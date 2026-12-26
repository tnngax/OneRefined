package com.example.hook

import android.app.Application
import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import com.example.data.PrefsContract
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Installs verified One UI 6.1 Home (`com.sec.android.app.launcher` / HoneySpace) hooks:
 * - iOS 18 frosted-glass dock backdrop on `HotseatContainer`
 * - Frosted-glass widget backdrop on `HoneyAppWidgetHostView`
 *
 * Uses only classes, fields, and methods verified in the attached HoneySpace smali files.
 */
object HomeScreenBlurHook {

    private const val LOG_TAG = "LockBlurHome"
    const val CLASS_HOTSEAT_CONTAINER =
        "com.honeyspace.ui.honeypots.hotseat.presentation.HotseatContainer"
    const val CLASS_HOTSEAT_VIEW_MODEL =
        "com.honeyspace.ui.honeypots.hotseat.viewmodel.HotseatViewModel"
    const val CLASS_HONEY_WIDGET_HOST_VIEW =
        "com.honeyspace.ui.common.widget.HoneyAppWidgetHostView"
    const val CLASS_PAGE_INDICATOR_VIEW =
        "com.honeyspace.ui.common.pageindicator.PageIndicatorView"
    const val CLASS_RESIZE_RESULT =
        "com.honeyspace.ui.common.widget.ResizeResult"
    const val CLASS_WORKSPACE_CELL_LAYOUT =
        "com.honeyspace.ui.honeypots.workspace.presentation.WorkspaceCellLayout"
    const val CLASS_ICON_VIEW =
        "com.honeyspace.ui.common.iconview.IconView"
    const val CLASS_FOLDER_ICON_VIEW =
        "com.honeyspace.ui.common.iconview.FolderIconView"
    const val CLASS_FOLDER_ICON_SUPPLIER =
        "com.honeyspace.ui.common.iconview.FolderIconSupplier"
    const val CLASS_FOLDER_ICON_INFO =
        "com.honeyspace.ui.common.iconview.FolderIconInfo"
    const val CLASS_OPEN_FOLDER_FR_VIEW =
        "com.honeyspace.ui.honeypots.folder.presentation.OpenFolderFRView"
    const val CLASS_TASK_LIST_CONTAINER_VIEW =
        "com.honeyspace.ui.honeypots.tasklist.presentation.TaskListContainerView"
    const val CLASS_TASK_SCENE_VIEW =
        "com.honeyspace.ui.common.taskScene.TaskSceneView"
    const val CLASS_TASK_ICON_VIEW =
        "com.honeyspace.ui.honeypots.tasklist.presentation.TaskIconView"
    const val CLASS_GESTURE_CONTROL_VIEW =
        "com.honeyspace.search.ui.honeypot.presentation.control.GestureControlView"
    const val CLASS_ENTER_ANIMATE_RECYCLER_VIEW =
        "com.honeyspace.search.ui.honeypot.presentation.content.animatable.EnterAnimateRecyclerView"
    const val CLASS_WIDGET_LIST_CONTAINER =
        "com.honeyspace.ui.honeypots.widgetlist.presentation.WidgetListContainer"
    const val CLASS_LIST_HEADER_CONTAINER =
        "com.honeyspace.ui.honeypots.widgetlist.presentation.ListHeaderContainer"
    const val CLASS_LIST_EXPAND_CONTAINER =
        "com.honeyspace.ui.honeypots.widgetlist.presentation.ListExpandContainer"
    const val CLASS_ADD_WIDGET_VIEW =
        "com.honeyspace.ui.honeypots.widgetlist.presentation.AddWidgetView"

    @Volatile
    private var prefs: XSharedPreferences? = null

    @Volatile
    private var widgetEnabled: Boolean = PrefsContract.DEFAULT_HOME_WIDGET_ENABLED

    @Volatile
    private var widgetOpacity: Float = PrefsContract.DEFAULT_HOME_WIDGET_OPACITY

    @Volatile
    private var widgetUnblurPackages: Set<String> = emptySet()

    @Volatile
    private var dockEnabled: Boolean = PrefsContract.DEFAULT_HOME_DOCK_ENABLED

    @Volatile
    private var dockOpacity: Float = PrefsContract.DEFAULT_HOME_DOCK_OPACITY

    @Volatile
    private var searchPillEnabled: Boolean = PrefsContract.DEFAULT_HOME_SEARCH_PILL_ENABLED

    @Volatile
    private var searchPillOpacity: Float = PrefsContract.DEFAULT_HOME_SEARCH_PILL_OPACITY

    @Volatile
    private var widgetLabelsEnabled: Boolean = PrefsContract.DEFAULT_HOME_WIDGET_LABELS_ENABLED

    @Volatile
    private var iconEnabled: Boolean = PrefsContract.DEFAULT_HOME_ICON_ENABLED

    @Volatile
    private var darkIconsEnabled: Boolean = PrefsContract.DEFAULT_HOME_DARK_ICONS_ENABLED

    @Volatile
    private var folderBlurEnabled: Boolean = PrefsContract.DEFAULT_HOME_FOLDER_BLUR_ENABLED

    @Volatile
    private var folderBlurOpacity: Float = PrefsContract.DEFAULT_HOME_FOLDER_OPACITY

    @Volatile
    private var recentsStackEnabled: Boolean = PrefsContract.DEFAULT_HOME_RECENTS_STACK_ENABLED

    private val receiverHookInstalled = AtomicBoolean(false)
    private val receiverRegistered = AtomicBoolean(false)
    private val colorsListenerRegistered = AtomicBoolean(false)
    private val hotseatHooked = AtomicBoolean(false)
    private val widgetHooked = AtomicBoolean(false)
    private val widgetResizeHooked = AtomicBoolean(false)
    private val workspaceDrawHooked = AtomicBoolean(false)
    private val iconHooked = AtomicBoolean(false)
    private val iconOnDrawHooked = AtomicBoolean(false)
    private val folderSupplierHooked = AtomicBoolean(false)
    private val openFolderHooked = AtomicBoolean(false)
    private val taskIconHooked = AtomicBoolean(false)
    private val imageViewHooked = AtomicBoolean(false)
    private val pageIndicatorHooked = AtomicBoolean(false)
    private val detachHookInstalled = AtomicBoolean(false)
    private val touchHookInstalled = AtomicBoolean(false)
    private val packageReceiverRegistered = AtomicBoolean(false)
    private val initialProviderSynced = AtomicBoolean(false)
    private val providerSyncInFlight = AtomicBoolean(false)
    private val hookedCustomMethods = HashSet<Method>()
    @Volatile
    private var lastProviderAttemptMs: Long = 0L
    private const val PROVIDER_RETRY_COOLDOWN_MS = 2500L
    private val prefsExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LockBlurHome-Prefs").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var delayedWallpaperRefresh: Runnable? = null
    private const val WALLPAPER_REFRESH_RETRY_MS = 650L

    private val wallpaperProvider = WallpaperBlurProvider(preferSystemWallpaper = true)
    private val dockController = HomeDockBackdropController(wallpaperProvider)
    private val widgetController = HomeWidgetBackdropController(wallpaperProvider)
    private val searchPillController = HomeSearchPillController(wallpaperProvider)
    private val labelController = HomeWidgetLabelController()
    private val darkIconController = HomeDarkIconController()
    private val folderBackdropController = HomeFolderBackdropController(wallpaperProvider)
    private val recentsStackController = HomeRecentsStackController(darkIconController)
    private val finderIconController = HomeFinderIconController(darkIconController)
    private val widgetPickerIconController = HomeWidgetPickerIconController(darkIconController)

    @Volatile
    private var hotseatClassRef: Class<*>? = null

    @Volatile
    private var widgetClassRef: Class<*>? = null

    @Volatile
    private var pageIndicatorClassRef: Class<*>? = null

    @Volatile
    private var workspaceCellLayoutClassRef: Class<*>? = null

    @Volatile
    private var iconViewClassRef: Class<*>? = null

    @Volatile
    private var folderIconViewClassRef: Class<*>? = null

    @Volatile
    private var openFolderFRViewClassRef: Class<*>? = null

    @Volatile
    private var taskListContainerClassRef: Class<*>? = null

    @Volatile
    private var taskSceneViewClassRef: Class<*>? = null

    @Volatile
    private var taskIconViewClassRef: Class<*>? = null

    fun initPrefs(xSharedPreferences: XSharedPreferences) {
        prefs = xSharedPreferences
        wallpaperProvider.setOnSnapshotReadyListener {
            dockController.invalidateAll()
            widgetController.invalidateAll()
            searchPillController.invalidateAll()
            folderBackdropController.invalidateAll()
        }
        reloadPrefs(context = null)
    }

    fun tryInstall(classLoader: ClassLoader): Boolean {
        installLifecycleReceiverHooks()
        val hotseatOk = installHotseatHooks(classLoader)
        val widgetOk = installWidgetHooks(classLoader)
        val indicatorOk = installPageIndicatorHooks(classLoader)
        val labelOk = installWidgetLabelHooks(classLoader)
        val iconOk = installDarkIconHooks(classLoader)
        val folderOk = installFolderHooks(classLoader)
        val recentsOk = installRecentsHooks(classLoader)
        val finderOk = installFinderHooks(classLoader)
        val widgetPickerOk = installWidgetPickerHooks(classLoader)
        if (hotseatOk || widgetOk || indicatorOk || labelOk || folderOk) {
            installDetachHook()
        }
        if (indicatorOk || recentsOk) {
            installSharedTouchHook()
        }
        return hotseatOk && widgetOk && indicatorOk && labelOk && iconOk && folderOk && recentsOk && finderOk && widgetPickerOk
    }

    private fun ensureInitialSync(context: Context?) {
        if (initialProviderSynced.get() || context == null) return
        val now = SystemClock.elapsedRealtime()
        if (lastProviderAttemptMs > 0L && now - lastProviderAttemptMs < PROVIDER_RETRY_COOLDOWN_MS) {
            return
        }
        reloadPrefsAsync(context, force = false)
    }

    private fun installHotseatHooks(classLoader: ClassLoader): Boolean {
        if (hotseatHooked.get()) return true
        val hotseatClass = XposedHelpers.findClassIfExists(CLASS_HOTSEAT_CONTAINER, classLoader)
            ?: return false
        val viewModelClass = XposedHelpers.findClassIfExists(CLASS_HOTSEAT_VIEW_MODEL, classLoader)
            ?: return false
        if (!hotseatHooked.compareAndSet(false, true)) return true
        hotseatClassRef = hotseatClass

        var installedAny = false
        runCatching {
            XposedHelpers.findAndHookMethod(
                hotseatClass,
                "setup",
                viewModelClass,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val container = param.thisObject as? ViewGroup ?: return
                        ensureInitialSync(container.context)
                        dockController.attach(container)
                    }
                },
            )
            installedAny = true
        }.onFailure {
            XposedBridge.log("$LOG_TAG: Failed hooking HotseatContainer.setup: ${it.message}")
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                hotseatClass,
                "dispatchTouchEvent",
                MotionEvent::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val container = param.thisObject as? ViewGroup ?: return
                        dockController.refresh(container)
                    }
                },
            )
            installedAny = true
        }.onFailure {
            XposedBridge.log("$LOG_TAG: Failed hooking HotseatContainer.dispatchTouchEvent: ${it.message}")
        }

        if (!installedAny) {
            hotseatHooked.set(false)
        } else {
            installSharedDispatchDrawHook()
        }
        return installedAny
    }

    private fun installWidgetHooks(classLoader: ClassLoader): Boolean {
        if (widgetHooked.get()) return true
        val widgetClass = XposedHelpers.findClassIfExists(CLASS_HONEY_WIDGET_HOST_VIEW, classLoader)
            ?: return false
        if (!widgetHooked.compareAndSet(false, true)) return true
        widgetClassRef = widgetClass

        var installedAny = false
        runCatching {
            XposedHelpers.findAndHookMethod(
                widgetClass,
                "onLayout",
                Boolean::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val widget = param.thisObject as? View ?: return
                        ensureInitialSync(widget.context)
                        widgetController.attachOrRefresh(widget)
                        labelController.applyScale(widget)
                    }
                },
            )
            installedAny = true
        }.onFailure {
            XposedBridge.log("$LOG_TAG: Failed hooking HoneyAppWidgetHostView.onLayout: ${it.message}")
        }

        if (!installedAny) {
            widgetHooked.set(false)
        }
        return installedAny
    }

    private fun installWidgetLabelHooks(classLoader: ClassLoader): Boolean {
        val widgetCls = widgetClassRef
            ?: XposedHelpers.findClassIfExists(CLASS_HONEY_WIDGET_HOST_VIEW, classLoader)
                ?.also { widgetClassRef = it }
        val wsCls = workspaceCellLayoutClassRef
            ?: XposedHelpers.findClassIfExists(CLASS_WORKSPACE_CELL_LAYOUT, classLoader)
                ?.also { workspaceCellLayoutClassRef = it }
        val iconCls = iconViewClassRef
            ?: XposedHelpers.findClassIfExists(CLASS_ICON_VIEW, classLoader)
                ?.also { iconViewClassRef = it }
        val folderCls = folderIconViewClassRef
            ?: XposedHelpers.findClassIfExists(CLASS_FOLDER_ICON_VIEW, classLoader)
                ?.also { folderIconViewClassRef = it }

        labelController.setTargetClasses(
            widgetClass = widgetCls,
            iconViewClass = iconCls,
            folderIconViewClass = folderCls,
        )

        var resizeOk = widgetResizeHooked.get()
        if (!resizeOk && widgetCls != null) {
            val resizeResultCls = XposedHelpers.findClassIfExists(CLASS_RESIZE_RESULT, classLoader)
            if (resizeResultCls != null && widgetResizeHooked.compareAndSet(false, true)) {
                runCatching {
                    XposedHelpers.findAndHookMethod(
                        widgetCls,
                        "setResizeScaleResult",
                        resizeResultCls,
                        object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                val widget = param.thisObject as? View ?: return
                                ensureInitialSync(widget.context)
                                labelController.onResizeScaleResult(widget, param.args.firstOrNull())
                            }
                        },
                    )
                    resizeOk = true
                }.onFailure {
                    widgetResizeHooked.set(false)
                    XposedBridge.log("$LOG_TAG: Failed hooking setResizeScaleResult: ${it.message}")
                }
            }
        }

        val drawOk = if (wsCls != null) installSharedDispatchDrawHook() else workspaceDrawHooked.get()
        return resizeOk && drawOk
    }

    private fun installSharedDispatchDrawHook(): Boolean {
        if (workspaceDrawHooked.get()) return true
        if (!workspaceDrawHooked.compareAndSet(false, true)) return true
        return runCatching {
            XposedHelpers.findAndHookMethod(
                ViewGroup::class.java,
                "dispatchDraw",
                Canvas::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val viewGroup = param.thisObject as? ViewGroup ?: return
                        val hotseatCls = hotseatClassRef
                        if (hotseatCls != null && hotseatCls.isInstance(viewGroup)) {
                            dockController.invalidateIfNeeded(viewGroup)
                        }
                        val handledRecents = recentsStackController.onDispatchDraw(viewGroup)
                        val handledFinder = finderIconController.onDispatchDraw(viewGroup)
                        val handledPicker = widgetPickerIconController.onDispatchDraw(viewGroup)
                        if (handledRecents || handledFinder || handledPicker) {
                            ensureInitialSync(viewGroup.context)
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val viewGroup = param.thisObject as? ViewGroup ?: return
                        val canvas = param.args.firstOrNull() as? Canvas ?: return
                        recentsStackController.onDispatchDrawAfter(viewGroup, canvas)
                        val targetCls = workspaceCellLayoutClassRef ?: return
                        if (!targetCls.isInstance(viewGroup)) return
                        ensureInitialSync(viewGroup.context)
                        labelController.drawLabelsForCellLayout(viewGroup, canvas)
                    }
                },
            )
            true
        }.onFailure {
            workspaceDrawHooked.set(false)
            XposedBridge.log("$LOG_TAG: Failed hooking ViewGroup.dispatchDraw: ${it.message}")
        }.getOrDefault(false)
    }

    private fun installDarkIconHooks(classLoader: ClassLoader): Boolean {
        if (iconHooked.get()) return true
        val iconCls = iconViewClassRef
            ?: XposedHelpers.findClassIfExists(CLASS_ICON_VIEW, classLoader)
                ?.also { iconViewClassRef = it }
            ?: return false
        val folderCls = folderIconViewClassRef
            ?: XposedHelpers.findClassIfExists(CLASS_FOLDER_ICON_VIEW, classLoader)
                ?.also { folderIconViewClassRef = it }
        darkIconController.setFolderIconViewClass(folderCls)
        if (!iconHooked.compareAndSet(false, true)) return true

        return runCatching {
            XposedHelpers.findAndHookMethod(
                iconCls,
                "setIcon",
                Drawable::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val iconView = param.thisObject as? View ?: return
                        ensureInitialSync(iconView.context)
                        val incoming = param.args.firstOrNull() as? Drawable ?: return
                        val replaced = darkIconController.onSetIcon(iconView, incoming)
                        if (replaced != null && replaced !== incoming) {
                            param.args[0] = replaced
                        }
                    }
                },
            )
            true
        }.onFailure {
            iconHooked.set(false)
            XposedBridge.log("$LOG_TAG: Failed hooking IconView.setIcon: ${it.message}")
        }.getOrDefault(false)
    }

    private fun installFolderHooks(classLoader: ClassLoader): Boolean {
        val iconCls = iconViewClassRef
            ?: XposedHelpers.findClassIfExists(CLASS_ICON_VIEW, classLoader)
                ?.also { iconViewClassRef = it }
        val folderCls = folderIconViewClassRef
            ?: XposedHelpers.findClassIfExists(CLASS_FOLDER_ICON_VIEW, classLoader)
                ?.also { folderIconViewClassRef = it }
        val openFolderCls = openFolderFRViewClassRef
            ?: XposedHelpers.findClassIfExists(CLASS_OPEN_FOLDER_FR_VIEW, classLoader)
                ?.also { openFolderFRViewClassRef = it }

        var onDrawOk = iconOnDrawHooked.get()
        if (!onDrawOk && iconCls != null && folderCls != null && iconOnDrawHooked.compareAndSet(false, true)) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    iconCls,
                    "onDraw",
                    Canvas::class.java,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val view = param.thisObject as? View ?: return
                            val targetFolderCls = folderIconViewClassRef ?: return
                            if (!targetFolderCls.isInstance(view)) return
                            val canvas = param.args.firstOrNull() as? Canvas ?: return
                            ensureInitialSync(view.context)
                            folderBackdropController.drawClosedFolderBlur(view, canvas)
                        }
                    },
                )
                onDrawOk = true
            }.onFailure {
                iconOnDrawHooked.set(false)
                XposedBridge.log("$LOG_TAG: Failed hooking IconView.onDraw: ${it.message}")
            }
        }

        var supplierOk = folderSupplierHooked.get()
        if (!supplierOk) {
            val supplierCls = XposedHelpers.findClassIfExists(CLASS_FOLDER_ICON_SUPPLIER, classLoader)
            if (supplierCls != null && folderSupplierHooked.compareAndSet(false, true)) {
                var hookedCount = 0
                runCatching {
                    val hook = object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val bmp = param.result as? Bitmap ?: return
                            val appContext = runCatching {
                                AndroidAppHelper.currentApplication()
                            }.getOrNull()
                            if (appContext != null && !initialProviderSynced.get()) {
                                ensureInitialSync(appContext)
                            }
                            if (!darkIconController.isEnabled) return
                            val transformed = darkIconController.transformBitmapIfNeeded(
                                source = bmp,
                                context = appContext,
                                infoHint = param.args,
                            )
                            if (transformed != null && transformed !== bmp) {
                                param.result = transformed
                            }
                        }
                    }
                    val matchingMethods = supplierCls.declaredMethods.filter {
                        it.name == "createChildIconBitmap"
                    }
                    for (method in matchingMethods) {
                        runCatching {
                            XposedBridge.hookMethod(method, hook)
                            hookedCount += 1
                        }.onFailure {
                            XposedBridge.log("$LOG_TAG: Failed hooking $method: ${it.message}")
                        }
                    }
                    XposedBridge.log("$LOG_TAG: Hooked $hookedCount FolderIconSupplier.createChildIconBitmap overload(s)")
                }.onFailure {
                    XposedBridge.log("$LOG_TAG: Failed hooking FolderIconSupplier.createChildIconBitmap: ${it.message}")
                }
                supplierOk = hookedCount > 0
                if (!supplierOk) {
                    folderSupplierHooked.set(false)
                }
            }
        }

        var openFolderOk = openFolderHooked.get()
        if (!openFolderOk && openFolderCls != null && openFolderHooked.compareAndSet(false, true)) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    openFolderCls,
                    "onLayout",
                    Boolean::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val view = param.thisObject as? View ?: return
                            ensureInitialSync(view.context)
                            if (darkIconController.isEnabled && view is ViewGroup) {
                                darkIconController.applyDarkIconsInContainer(view)
                            }
                        }
                    },
                )
                openFolderOk = true
            }.onFailure {
                openFolderHooked.set(false)
                XposedBridge.log("$LOG_TAG: Failed hooking OpenFolderFRView.onLayout: ${it.message}")
            }
        }

        return onDrawOk && supplierOk && openFolderOk
    }

    private fun installRecentsHooks(classLoader: ClassLoader): Boolean {
        val listCls = taskListContainerClassRef
            ?: XposedHelpers.findClassIfExists(CLASS_TASK_LIST_CONTAINER_VIEW, classLoader)
                ?.also { taskListContainerClassRef = it }
        val sceneCls = taskSceneViewClassRef
            ?: XposedHelpers.findClassIfExists(CLASS_TASK_SCENE_VIEW, classLoader)
                ?.also { taskSceneViewClassRef = it }
        val iconCls = taskIconViewClassRef
            ?: XposedHelpers.findClassIfExists(CLASS_TASK_ICON_VIEW, classLoader)
                ?.also { taskIconViewClassRef = it }

        recentsStackController.setTargetClasses(
            taskListContainerClass = listCls,
            taskSceneViewClass = sceneCls,
            taskIconViewClass = iconCls,
        )

        installSharedImageViewHooks()

        var iconOk = taskIconHooked.get()
        if (!iconOk && iconCls != null && taskIconHooked.compareAndSet(false, true)) {
            hookCustomTaskIconSetters(iconCls)
            iconOk = true
        }

        if (listCls != null) {
            installSharedDispatchDrawHook()
            installSharedTouchHook()
        }

        return listCls != null && sceneCls != null && iconOk
    }

    private fun installFinderHooks(classLoader: ClassLoader): Boolean {
        val gestureCls = XposedHelpers.findClassIfExists(CLASS_GESTURE_CONTROL_VIEW, classLoader)
        val recyclerCls = XposedHelpers.findClassIfExists(CLASS_ENTER_ANIMATE_RECYCLER_VIEW, classLoader)
        finderIconController.setTargetClasses(
            gestureControlClass = gestureCls,
            searchRecyclerClass = recyclerCls,
        )
        installSharedImageViewHooks()

        if (gestureCls != null || recyclerCls != null) {
            installSharedDispatchDrawHook()
        }
        return gestureCls != null || recyclerCls != null
    }

    private fun installWidgetPickerHooks(classLoader: ClassLoader): Boolean {
        val listCls = XposedHelpers.findClassIfExists(CLASS_WIDGET_LIST_CONTAINER, classLoader)
        val headerCls = XposedHelpers.findClassIfExists(CLASS_LIST_HEADER_CONTAINER, classLoader)
        val expandCls = XposedHelpers.findClassIfExists(CLASS_LIST_EXPAND_CONTAINER, classLoader)
        val addWidgetCls = XposedHelpers.findClassIfExists(CLASS_ADD_WIDGET_VIEW, classLoader)
        widgetPickerIconController.setTargetClasses(
            widgetListContainerClass = listCls,
            listHeaderContainerClass = headerCls,
            listExpandContainerClass = expandCls,
            addWidgetViewClass = addWidgetCls,
        )
        installSharedImageViewHooks()
        installSharedDispatchDrawHook()
        return listCls != null || headerCls != null || expandCls != null || addWidgetCls != null
    }

    private fun isTaskIconOrDescendant(view: View, taskIconCls: Class<*>): Boolean {
        var current: Any? = view
        var depth = 0
        while (current is View && depth < 3) {
            if (taskIconCls.isInstance(current)) return true
            current = current.parent
            depth += 1
        }
        return false
    }

    private fun installSharedImageViewHooks() {
        if (!imageViewHooked.compareAndSet(false, true)) return
        var hookedAny = false
        runCatching {
            XposedHelpers.findAndHookMethod(
                ImageView::class.java,
                "setImageDrawable",
                Drawable::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val iv = param.thisObject as? ImageView ?: return
                        val incoming = param.args.firstOrNull() as? Drawable ?: return
                        if (!initialProviderSynced.get()) {
                            ensureInitialSync(iv.context)
                        }
                        val taskIconCls = taskIconViewClassRef
                        if (taskIconCls != null && isTaskIconOrDescendant(iv, taskIconCls)) {
                            ensureInitialSync(iv.context)
                            val replaced = recentsStackController.onTaskIconSetDrawable(iv, incoming)
                            if (replaced != null && replaced !== incoming) {
                                param.args[0] = replaced
                            }
                            return
                        }
                        if (darkIconController.isEnabled) {
                            ensureInitialSync(iv.context)
                            val finderReplaced = finderIconController.onImageViewSetDrawable(iv, incoming)
                            if (finderReplaced != null && finderReplaced !== incoming) {
                                param.args[0] = finderReplaced
                            } else {
                                val pickerReplaced = widgetPickerIconController.onImageViewSetDrawable(iv, incoming)
                                if (pickerReplaced != null && pickerReplaced !== incoming) {
                                    param.args[0] = pickerReplaced
                                }
                            }
                        }
                    }
                },
            )
            hookedAny = true
        }.onFailure {
            XposedBridge.log("$LOG_TAG: Failed hooking ImageView.setImageDrawable: ${it.message}")
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                ImageView::class.java,
                "setImageBitmap",
                Bitmap::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val iv = param.thisObject as? ImageView ?: return
                        val incoming = param.args.firstOrNull() as? Bitmap ?: return
                        if (!initialProviderSynced.get()) {
                            ensureInitialSync(iv.context)
                        }
                        if (!darkIconController.isEnabled) return
                        val taskIconCls = taskIconViewClassRef
                        if (taskIconCls != null && isTaskIconOrDescendant(iv, taskIconCls)) {
                            ensureInitialSync(iv.context)
                            val replaced = recentsStackController.onTaskIconSetBitmap(iv, incoming)
                            if (replaced != null && replaced !== incoming) {
                                param.args[0] = replaced
                            }
                            return
                        }
                        ensureInitialSync(iv.context)
                        val finderReplaced = finderIconController.onImageViewSetBitmap(iv, incoming)
                        if (finderReplaced != null && finderReplaced !== incoming) {
                            param.args[0] = finderReplaced
                        } else {
                            val pickerReplaced = widgetPickerIconController.onImageViewSetBitmap(iv, incoming)
                            if (pickerReplaced != null && pickerReplaced !== incoming) {
                                param.args[0] = pickerReplaced
                            }
                        }
                    }
                },
            )
            hookedAny = true
        }.onFailure {
            XposedBridge.log("$LOG_TAG: Failed hooking ImageView.setImageBitmap: ${it.message}")
        }

        if (!hookedAny) {
            imageViewHooked.set(false)
        }
    }

    private fun hookCustomTaskIconSetters(iconCls: Class<*>) {
        var current: Class<*>? = iconCls
        while (current != null) {
            val name = current.name
            if (name.startsWith("android.") || name.startsWith("androidx.") || name == "java.lang.Object") {
                break
            }
            for (method in current.declaredMethods) {
                val mods = method.modifiers
                if (Modifier.isAbstract(mods) || Modifier.isNative(mods) || method.isSynthetic || method.isBridge) {
                    continue
                }
                val params = method.parameterTypes
                if (params.size != 1) continue
                val mName = method.name
                if (mName == "setBackground" ||
                    mName == "setBackgroundDrawable" ||
                    mName == "setForeground" ||
                    mName == "setImageDrawable" ||
                    mName == "setImageBitmap"
                ) {
                    continue
                }
                val lower = mName.lowercase()
                if (!lower.contains("icon") && !lower.contains("drawable") && !lower.contains("bitmap")) {
                    continue
                }
                synchronized(hookedCustomMethods) {
                    if (!hookedCustomMethods.add(method)) continue
                }
                when (params[0]) {
                    Drawable::class.java -> {
                        runCatching {
                            XposedBridge.hookMethod(
                                method,
                                object : XC_MethodHook() {
                                    override fun beforeHookedMethod(param: MethodHookParam) {
                                        val view = param.thisObject as? View ?: return
                                        ensureInitialSync(view.context)
                                        val incoming = param.args.firstOrNull() as? Drawable ?: return
                                        if (view is ImageView) {
                                            val replaced = recentsStackController.onTaskIconSetDrawable(view, incoming)
                                            if (replaced != null && replaced !== incoming) {
                                                param.args[0] = replaced
                                            }
                                        } else {
                                            val replaced = darkIconController.transformDrawable(view, incoming)
                                            if (replaced != null && replaced !== incoming) {
                                                param.args[0] = replaced
                                            }
                                        }
                                    }
                                },
                            )
                        }
                    }
                    Bitmap::class.java -> {
                        runCatching {
                            XposedBridge.hookMethod(
                                method,
                                object : XC_MethodHook() {
                                    override fun beforeHookedMethod(param: MethodHookParam) {
                                        val view = param.thisObject as? View ?: return
                                        ensureInitialSync(view.context)
                                        val incoming = param.args.firstOrNull() as? Bitmap ?: return
                                        val replaced = recentsStackController.onTaskIconSetBitmap(view, incoming)
                                        if (replaced != null && replaced !== incoming) {
                                            param.args[0] = replaced
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
            current = current.superclass
        }
    }

    private fun installPageIndicatorHooks(classLoader: ClassLoader): Boolean {
        if (pageIndicatorHooked.get()) return true
        val indicatorClass = XposedHelpers.findClassIfExists(CLASS_PAGE_INDICATOR_VIEW, classLoader)
            ?: return false
        if (!pageIndicatorHooked.compareAndSet(false, true)) return true
        pageIndicatorClassRef = indicatorClass

        var installedAny = false
        runCatching {
            XposedHelpers.findAndHookMethod(
                indicatorClass,
                "onAttachedToWindow",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? ViewGroup ?: return
                        ensureInitialSync(view.context)
                        searchPillController.attachOrRefresh(view)
                    }
                },
            )
            installedAny = true
        }.onFailure {
            XposedBridge.log("$LOG_TAG: Failed hooking PageIndicatorView.onAttachedToWindow: ${it.message}")
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                indicatorClass,
                "updateState",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? ViewGroup ?: return
                        ensureInitialSync(view.context)
                        searchPillController.onStateChanged(view)
                    }
                },
            )
            installedAny = true
        }.onFailure {
            XposedBridge.log("$LOG_TAG: Failed hooking PageIndicatorView.updateState: ${it.message}")
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                indicatorClass,
                "setActiveMarker",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? ViewGroup ?: return
                        val activeIndex = param.args.firstOrNull() as? Int ?: Int.MIN_VALUE
                        searchPillController.onActiveMarkerChanged(view, activeIndex)
                    }
                },
            )
            installedAny = true
        }.onFailure {
            XposedBridge.log("$LOG_TAG: Failed hooking PageIndicatorView.setActiveMarker: ${it.message}")
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                indicatorClass,
                "setMarkersCount",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? ViewGroup ?: return
                        searchPillController.attachOrRefresh(view)
                    }
                },
            )
            installedAny = true
        }.onFailure {
            XposedBridge.log("$LOG_TAG: Failed hooking PageIndicatorView.setMarkersCount: ${it.message}")
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                indicatorClass,
                "changeMarkerColor",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? ViewGroup ?: return
                        searchPillController.onMarkerColorChanged(view)
                    }
                },
            )
        }.onFailure {
            XposedBridge.log("$LOG_TAG: Failed hooking PageIndicatorView.changeMarkerColor: ${it.message}")
        }

        if (!installedAny) {
            pageIndicatorHooked.set(false)
        }
        return installedAny
    }

    private fun installSharedTouchHook() {
        if (!touchHookInstalled.compareAndSet(false, true)) return
        var hookedAny = false
        runCatching {
            XposedHelpers.findAndHookMethod(
                ViewGroup::class.java,
                "dispatchTouchEvent",
                MotionEvent::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? ViewGroup ?: return
                        val event = param.args.firstOrNull() as? MotionEvent ?: return
                        val indicatorCls = pageIndicatorClassRef
                        if (indicatorCls != null && indicatorCls.isInstance(view)) {
                            if (searchPillController.onTouchEvent(view, event)) {
                                param.result = true
                            }
                            return
                        }
                        recentsStackController.trackContainerTouchEvent(view, event)
                        if (recentsStackController.shouldBlockCardTouchEvent(view, event)) {
                            param.result = false
                        }
                    }
                },
            )
            hookedAny = true
        }.onFailure {
            XposedBridge.log("$LOG_TAG: Failed hooking ViewGroup.dispatchTouchEvent: ${it.message}")
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                ViewGroup::class.java,
                "isTransformedTouchPointInView",
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                View::class.java,
                android.graphics.PointF::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val viewGroup = param.thisObject as? ViewGroup ?: return
                        val x = param.args[0] as? Float ?: return
                        val y = param.args[1] as? Float ?: return
                        val child = param.args[2] as? View ?: return
                        if (!recentsStackController.shouldAllowTransformedChildTouch(viewGroup, x, y, child)) {
                            param.result = false
                        }
                    }
                },
            )
            hookedAny = true
        }.onFailure {
            XposedBridge.log("$LOG_TAG: Failed hooking ViewGroup.isTransformedTouchPointInView: ${it.message}")
        }

        if (!hookedAny) {
            touchHookInstalled.set(false)
        }
    }

    private fun installDetachHook() {
        if (!detachHookInstalled.compareAndSet(false, true)) return
        runCatching {
            XposedHelpers.findAndHookMethod(
                View::class.java,
                "onDetachedFromWindow",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        val hotseatCls = hotseatClassRef
                        if (hotseatCls != null && hotseatCls.isInstance(view) && view is ViewGroup) {
                            dockController.detach(view)
                            return
                        }
                        val indicatorCls = pageIndicatorClassRef
                        if (indicatorCls != null && indicatorCls.isInstance(view) && view is ViewGroup) {
                            searchPillController.detach(view)
                            return
                        }
                        val widgetCls = widgetClassRef
                        if (widgetCls != null && widgetCls.isInstance(view)) {
                            widgetController.detach(view)
                            labelController.detachWidget(view)
                            return
                        }
                        val wsCls = workspaceCellLayoutClassRef
                        if (wsCls != null && wsCls.isInstance(view) && view is ViewGroup) {
                            labelController.detachCellLayout(view)
                            return
                        }
                        val openFolderCls = openFolderFRViewClassRef
                        if (openFolderCls != null && openFolderCls.isInstance(view)) {
                            dockController.onExternalTransition()
                            return
                        }
                        val folderCls = folderIconViewClassRef
                        if (folderCls != null && folderCls.isInstance(view)) {
                            folderBackdropController.detachClosedFolder(view)
                        }
                    }
                },
            )
            XposedHelpers.findAndHookMethod(
                View::class.java,
                "onAttachedToWindow",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        val folderCls = folderIconViewClassRef ?: return
                        if (folderCls.isInstance(view)) {
                            ensureInitialSync(view.context)
                            folderBackdropController.attachOrRefreshClosedFolder(view)
                        }
                    }
                },
            )
            XposedHelpers.findAndHookMethod(
                View::class.java,
                "onVisibilityAggregated",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        val isVisible = param.args.firstOrNull() as? Boolean ?: return
                        val hotseatCls = hotseatClassRef
                        if (hotseatCls != null && hotseatCls.isInstance(view) && view is ViewGroup) {
                            if (isVisible) {
                                dockController.onExternalTransition()
                            }
                            return
                        }
                        val openFolderCls = openFolderFRViewClassRef
                        if (openFolderCls != null && openFolderCls.isInstance(view)) {
                            if (!isVisible) {
                                dockController.onExternalTransition()
                            }
                        }
                    }
                },
            )
        }.onFailure {
            detachHookInstalled.set(false)
            XposedBridge.log("$LOG_TAG: Failed hooking View lifecycle hooks: ${it.message}")
        }
    }

    private fun installLifecycleReceiverHooks() {
        if (!receiverHookInstalled.compareAndSet(false, true)) return
        runCatching {
            AndroidAppHelper.currentApplication()?.let { app ->
                registerReceivers(app)
                reloadPrefsAsync(app, force = true)
            }
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                Application::class.java,
                "onCreate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val app = param.thisObject as? Application ?: return
                        registerReceivers(app)
                        reloadPrefsAsync(app, force = true)
                    }
                },
            )
        }.onFailure {
            XposedBridge.log("$LOG_TAG: Failed hooking Application.onCreate: ${it.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun registerReceivers(context: Context) {
        val appContext = context.applicationContext ?: context
        if (receiverRegistered.compareAndSet(false, true)) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    when (intent?.action) {
                        PrefsContract.ACTION_PREFS_UPDATED -> {
                            reloadPrefsAsync(ctx ?: appContext, force = true)
                        }
                        Intent.ACTION_WALLPAPER_CHANGED -> {
                            forceRefreshWallpaper(appContext)
                        }
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(PrefsContract.ACTION_PREFS_UPDATED)
                addAction(Intent.ACTION_WALLPAPER_CHANGED)
            }
            runCatching {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            }.onFailure {
                receiverRegistered.set(false)
                XposedBridge.log("$LOG_TAG: Failed registering Home receivers: ${it.message}")
            }
        }
        if (packageReceiverRegistered.compareAndSet(false, true)) {
            val pkgReceiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    val pkg = intent?.data?.schemeSpecificPart ?: return
                    when (intent.action) {
                        Intent.ACTION_PACKAGE_ADDED,
                        Intent.ACTION_PACKAGE_REPLACED,
                        Intent.ACTION_PACKAGE_REMOVED,
                        -> darkIconController.onPackageChanged(ctx ?: appContext, pkg)
                    }
                }
            }
            val pkgFilter = IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addDataScheme("package")
            }
            runCatching {
                appContext.registerReceiver(pkgReceiver, pkgFilter, Context.RECEIVER_EXPORTED)
            }.onFailure {
                packageReceiverRegistered.set(false)
                XposedBridge.log("$LOG_TAG: Failed registering package receiver: ${it.message}")
            }
        }
        if (colorsListenerRegistered.compareAndSet(false, true)) {
            runCatching {
                val manager = WallpaperManager.getInstance(appContext)
                manager?.addOnColorsChangedListener(
                    { _, which ->
                        if ((which and WallpaperManager.FLAG_SYSTEM) != 0 ||
                            (which and WallpaperManager.FLAG_LOCK) != 0
                        ) {
                            forceRefreshWallpaper(appContext)
                        }
                    },
                    mainHandler,
                )
            }.onFailure {
                colorsListenerRegistered.set(false)
                XposedBridge.log("$LOG_TAG: Failed registering OnColorsChangedListener: ${it.message}")
            }
        }
    }

    private fun forceRefreshWallpaper(appContext: Context) {
        invalidateAndReloadWallpaper(appContext)
        delayedWallpaperRefresh?.let { mainHandler.removeCallbacks(it) }
        val retry = Runnable {
            delayedWallpaperRefresh = null
            invalidateAndReloadWallpaper(appContext)
        }
        delayedWallpaperRefresh = retry
        mainHandler.postDelayed(retry, WALLPAPER_REFRESH_RETRY_MS)
    }

    private fun invalidateAndReloadWallpaper(appContext: Context) {
        wallpaperProvider.invalidate()
        val (displayW, displayH) = BackdropGeometry.readDisplaySize(appContext)
        wallpaperProvider.loadAsync(appContext, displayW, displayH) { snapshot ->
            if (snapshot != null) {
                dockController.invalidateAll()
                widgetController.invalidateAll()
                searchPillController.invalidateAll()
                folderBackdropController.invalidateAll()
            }
        }
        dockController.invalidateAll()
        widgetController.invalidateAll()
        searchPillController.invalidateAll()
        folderBackdropController.invalidateAll()
    }

    private fun reloadPrefsAsync(context: Context, force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && lastProviderAttemptMs > 0L && now - lastProviderAttemptMs < PROVIDER_RETRY_COOLDOWN_MS) {
            return
        }
        if (!providerSyncInFlight.compareAndSet(false, true)) return
        lastProviderAttemptMs = now
        val appContext = context.applicationContext ?: context
        prefsExecutor.execute {
            try {
                val loadedFromProvider = readFromProvider(appContext)
                if (loadedFromProvider) {
                    initialProviderSynced.set(true)
                } else {
                    readFromXSharedPrefs()
                }
                if (darkIconsEnabled) {
                    darkIconController.prewarmDiskCache(appContext)
                }
                mainHandler.post { applySettingsToControllers() }
            } finally {
                providerSyncInFlight.set(false)
            }
        }
    }

    private fun reloadPrefs(context: Context?) {
        if (context != null) {
            readFromXSharedPrefs()
            applySettingsToControllers()
            reloadPrefsAsync(context, force = true)
            return
        }
        readFromXSharedPrefs()
        applySettingsToControllers()
    }

    private fun applySettingsToControllers() {
        dockController.updateSettings(enabled = dockEnabled, opacity = dockOpacity)
        widgetController.updateSettings(
            enabled = widgetEnabled,
            opacity = widgetOpacity,
            excludedPackages = widgetUnblurPackages,
        )
        searchPillController.updateSettings(
            enabled = searchPillEnabled,
            opacity = searchPillOpacity,
        )
        labelController.updateSettings(enabled = widgetLabelsEnabled)
        darkIconController.updateSettings(enabled = darkIconsEnabled)
        folderBackdropController.updateSettings(
            enabled = folderBlurEnabled,
            opacity = folderBlurOpacity,
        )
        recentsStackController.updateSettings(stackEnabled = recentsStackEnabled)
        recentsStackController.onDarkIconsChanged()
        finderIconController.onDarkIconsChanged()
        widgetPickerIconController.onDarkIconsChanged()
    }

    private fun readFromXSharedPrefs() {
        val xsp = prefs ?: return
        runCatching {
            xsp.reload()
            if (xsp.canReadPrefs()) {
                widgetEnabled = xsp.getBoolean(
                    PrefsContract.KEY_HOME_WIDGET_ENABLED,
                    PrefsContract.DEFAULT_HOME_WIDGET_ENABLED,
                )
                widgetOpacity = xsp.getFloat(
                    PrefsContract.KEY_HOME_WIDGET_OPACITY,
                    PrefsContract.DEFAULT_HOME_WIDGET_OPACITY,
                ).coerceIn(0f, 1f)
                widgetUnblurPackages = PrefsContract.parsePackageSet(
                    xsp.getString(
                        PrefsContract.KEY_HOME_WIDGET_UNBLUR_PACKAGES,
                        PrefsContract.DEFAULT_HOME_WIDGET_UNBLUR_PACKAGES,
                    ),
                )
                dockEnabled = xsp.getBoolean(
                    PrefsContract.KEY_HOME_DOCK_ENABLED,
                    PrefsContract.DEFAULT_HOME_DOCK_ENABLED,
                )
                dockOpacity = xsp.getFloat(
                    PrefsContract.KEY_HOME_DOCK_OPACITY,
                    PrefsContract.DEFAULT_HOME_DOCK_OPACITY,
                ).coerceIn(0f, 1f)
                searchPillEnabled = xsp.getBoolean(
                    PrefsContract.KEY_HOME_SEARCH_PILL_ENABLED,
                    PrefsContract.DEFAULT_HOME_SEARCH_PILL_ENABLED,
                )
                searchPillOpacity = xsp.getFloat(
                    PrefsContract.KEY_HOME_SEARCH_PILL_OPACITY,
                    PrefsContract.DEFAULT_HOME_SEARCH_PILL_OPACITY,
                ).coerceIn(0f, 1f)
                widgetLabelsEnabled = xsp.getBoolean(
                    PrefsContract.KEY_HOME_WIDGET_LABELS_ENABLED,
                    PrefsContract.DEFAULT_HOME_WIDGET_LABELS_ENABLED,
                )
                darkIconsEnabled = xsp.getBoolean(
                    PrefsContract.KEY_HOME_DARK_ICONS_ENABLED,
                    PrefsContract.DEFAULT_HOME_DARK_ICONS_ENABLED,
                )
                iconEnabled = if (xsp.contains(PrefsContract.KEY_HOME_ICON_ENABLED)) {
                    xsp.getBoolean(
                        PrefsContract.KEY_HOME_ICON_ENABLED,
                        PrefsContract.DEFAULT_HOME_ICON_ENABLED,
                    )
                } else {
                    darkIconsEnabled
                }
                folderBlurEnabled = xsp.getBoolean(
                    PrefsContract.KEY_HOME_FOLDER_BLUR_ENABLED,
                    PrefsContract.DEFAULT_HOME_FOLDER_BLUR_ENABLED,
                )
                folderBlurOpacity = xsp.getFloat(
                    PrefsContract.KEY_HOME_FOLDER_OPACITY,
                    PrefsContract.DEFAULT_HOME_FOLDER_OPACITY,
                ).coerceIn(0f, 1f)
                recentsStackEnabled = xsp.getBoolean(
                    PrefsContract.KEY_HOME_RECENTS_STACK_ENABLED,
                    PrefsContract.DEFAULT_HOME_RECENTS_STACK_ENABLED,
                )
            }
        }
    }

    private fun readFromProvider(context: Context): Boolean {
        return runCatching {
            val uri = Uri.parse(PrefsContract.PREFS_PROVIDER_URI)
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use false
                val wEnabledIdx = cursor.getColumnIndex(PrefsContract.KEY_HOME_WIDGET_ENABLED)
                val wOpacityIdx = cursor.getColumnIndex(PrefsContract.KEY_HOME_WIDGET_OPACITY)
                val wUnblurIdx = cursor.getColumnIndex(PrefsContract.KEY_HOME_WIDGET_UNBLUR_PACKAGES)
                val dEnabledIdx = cursor.getColumnIndex(PrefsContract.KEY_HOME_DOCK_ENABLED)
                val dOpacityIdx = cursor.getColumnIndex(PrefsContract.KEY_HOME_DOCK_OPACITY)
                val sEnabledIdx = cursor.getColumnIndex(PrefsContract.KEY_HOME_SEARCH_PILL_ENABLED)
                val sOpacityIdx = cursor.getColumnIndex(PrefsContract.KEY_HOME_SEARCH_PILL_OPACITY)
                val wlEnabledIdx = cursor.getColumnIndex(PrefsContract.KEY_HOME_WIDGET_LABELS_ENABLED)
                val iEnabledIdx = cursor.getColumnIndex(PrefsContract.KEY_HOME_ICON_ENABLED)
                val diEnabledIdx = cursor.getColumnIndex(PrefsContract.KEY_HOME_DARK_ICONS_ENABLED)
                val fbEnabledIdx = cursor.getColumnIndex(PrefsContract.KEY_HOME_FOLDER_BLUR_ENABLED)
                val fbOpacityIdx = cursor.getColumnIndex(PrefsContract.KEY_HOME_FOLDER_OPACITY)
                val rsEnabledIdx = cursor.getColumnIndex(PrefsContract.KEY_HOME_RECENTS_STACK_ENABLED)
                if (wEnabledIdx >= 0) widgetEnabled = cursor.getInt(wEnabledIdx) != 0
                if (wOpacityIdx >= 0) widgetOpacity = cursor.getFloat(wOpacityIdx).coerceIn(0f, 1f)
                if (wUnblurIdx >= 0) {
                    widgetUnblurPackages = PrefsContract.parsePackageSet(cursor.getString(wUnblurIdx))
                }
                if (dEnabledIdx >= 0) dockEnabled = cursor.getInt(dEnabledIdx) != 0
                if (dOpacityIdx >= 0) dockOpacity = cursor.getFloat(dOpacityIdx).coerceIn(0f, 1f)
                if (sEnabledIdx >= 0) searchPillEnabled = cursor.getInt(sEnabledIdx) != 0
                if (sOpacityIdx >= 0) searchPillOpacity = cursor.getFloat(sOpacityIdx).coerceIn(0f, 1f)
                if (wlEnabledIdx >= 0) widgetLabelsEnabled = cursor.getInt(wlEnabledIdx) != 0
                if (diEnabledIdx >= 0) darkIconsEnabled = cursor.getInt(diEnabledIdx) != 0
                iconEnabled = if (iEnabledIdx >= 0) {
                    cursor.getInt(iEnabledIdx) != 0
                } else {
                    darkIconsEnabled
                }
                if (fbEnabledIdx >= 0) folderBlurEnabled = cursor.getInt(fbEnabledIdx) != 0
                if (fbOpacityIdx >= 0) folderBlurOpacity = cursor.getFloat(fbOpacityIdx).coerceIn(0f, 1f)
                if (rsEnabledIdx >= 0) recentsStackEnabled = cursor.getInt(rsEnabledIdx) != 0
                wEnabledIdx >= 0 && dEnabledIdx >= 0 && sEnabledIdx >= 0
            } ?: false
        }.getOrDefault(false)
    }
}
