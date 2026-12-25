package com.example.hook

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.example.data.BlurConfig
import com.example.data.PrefsContract
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hooks ONLY the verified classes from the provided One UI 6.1 Smali files:
 *  ClockPack (com.samsung.android.app.clockpack):
 *   - com.samsung.android.app.facewidget.SecKeyguardStatusView
 *   - com.samsung.android.app.facewidget.FaceWidgetViewModel
 *   - com.samsung.android.app.facewidget.pages.FaceWidgetPagesController
 *   - com.samsung.android.app.facewidget.pages.FaceWidgetPage (filtered to "servicebox_clock")
 *   - com.samsung.android.app.facewidget.pages.clock.FaceWidgetClockPage
 *   - com.samsung.android.app.facewidget.pages.music.FaceWidgetMusicPage
 *   - com.samsung.android.app.facewidget.pages.music.p (FaceWidgetMusicPageShownObserver)
 *   - com.samsung.android.app.facewidget.complication.ComplicationContainer
 *   - com.samsung.android.app.facewidget.complication.d
 *  SystemUI (com.android.systemui) via [SystemUiBlurHooks], [KeyguardWallpaperHooks],
 *  [ShortcutHooks], [ShortcutAffordanceHooks], and [NotificationHooks]:
 *   - com.android.systemui.wallpaper.view.KeyguardImageWallpaper
 *   - com.android.systemui.wallpaper.KeyguardWallpaperController
 *   - com.android.systemui.wallpaper.WallpaperUtils
 *   - com.android.systemui.blur.SecQpBlurController
 *   - com.android.systemui.statusbar.BlurUtils (read-only diagnostic log)
 *   - com.android.systemui.statusbar.phone.CapturedBlurContainer (read-only diagnostic log)
 *   - com.android.systemui.statusbar.phone.CapturedBlurContainerController (read-only diagnostics + mIsBlurReduced)
 *   - com.android.systemui.statusbar.phone.KeyguardSecBottomAreaView
 *   - com.android.systemui.statusbar.phone.KeyguardSecBottomAreaViewController
 *   - com.android.systemui.keyguard.ui.binder.KeyguardSecBottomAreaViewBinder
 *   - com.android.systemui.statusbar.KeyguardSecAffordanceView
 *   - com.android.systemui.statusbar.KeyguardShortcutManager
 *   - com.android.systemui.statusbar.notification.row.NotificationBackgroundView
 *   - com.android.systemui.statusbar.notification.row.ActivatableNotificationView
 *   - com.android.systemui.statusbar.notification.row.ExpandableNotificationRow
 *
 * Strictly does NOT hook NotificationShelf, the music RecyclerView adapter/ViewHolder (pages/music/m),
 * individual widget tile classes (complication/c, complication/a, ComplicationWidgetPluginController), or
 * unverified inner classes / synthetic lambdas, and never spoofs BlurUtils/QpRune/LsRune blur flags.
 */
internal object ClockBlurHook {
    private const val LOG_TAG = "LockBlur"
    const val CLASS_STATUS_VIEW = "com.samsung.android.app.facewidget.SecKeyguardStatusView"
    private const val CLASS_PAGES_CONTROLLER = "com.samsung.android.app.facewidget.pages.FaceWidgetPagesController"
    private const val CLASS_FACE_WIDGET_PAGE = "com.samsung.android.app.facewidget.pages.FaceWidgetPage"
    private const val CLASS_PAGE_STATE_ENUM = "com.samsung.android.app.facewidget.pages.d"
    private const val CLASS_PAGE_LOCATION_ENUM = "com.samsung.android.app.facewidget.pages.c"
    private const val CLASS_REFRESH_REASON_ENUM = "com.samsung.android.app.facewidget.e"
    private const val CLASS_PREDICATE_ARG = "f5.g"
    private const val CLOCK_PACKAGE_KEY = "servicebox_clock"
    private const val CLOCK_PAGE_TAG = "FaceWidgetClockPage"
    private const val FALLBACK_ID_MUSIC_CONTAINER = 0x7f0a033a

    private val hookedClassLoaders: MutableSet<ClassLoader> =
        Collections.newSetFromMap(WeakHashMap())
    private val mainHandler = Handler(Looper.getMainLooper())
    private val wallpaperProvider = WallpaperBlurProvider()
    private val clockController = ClockBackdropController(wallpaperProvider)
    private val complicationController = ComplicationBackdropController(wallpaperProvider)
    private val musicController = MusicBackdropController(wallpaperProvider)
    private val notificationController = NotificationBackdropController(wallpaperProvider)
    private val prefsExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LockBlur-Prefs").apply { isDaemon = true }
    }
    private val notifStackController = LockNotifStackController()
    private val depthController = LockDepthWallpaperController(runOnMain = ::runOnMain)
    private val clockPosController = LockClockPositionController(
        readClockView = { clockController.getClockViewForPositioning() },
        readStackedNotifsTopOnScreen = { notifStackController.readStackedTopOnScreen() },
        isStackExpanded = { notifStackController.isStackUserExpanded() },
        runOnMain = ::runOnMain,
        bgExecutor = prefsExecutor,
        onHostContextBound = { ctx -> registerReceivers(resolveSystemUiContext(ctx)) },
        depthController = depthController,
        blurredBgProvider = {
            val ctx = receiverContextRef?.get()
                ?: runCatching { AndroidAppHelper.currentApplication() }.getOrNull()
            if (ctx != null) {
                val (w, h) = BackdropGeometry.readDisplaySize(ctx)
                wallpaperProvider.getCached(w, h)
                    ?.takeIf { it.isPreBlurred && !it.bitmap.isRecycled }
                    ?.bitmap
            } else {
                null
            }
        },
    )

    init {
        musicController.readStackedNotifsTopOnScreen = { notifStackController.readStackedTopOnScreen() }
        notifStackController.bindClockBlockGeometryReader { clockPosController.readClockBlockGeometry() }
        clockPosController.isCollapsedStackActive = { notifStackController.isCollapsedStackActive() }
        clockPosController.isPointInCollapsedStack = { panel, x, y ->
            notifStackController.isPointInCollapsedStack(panel, x, y)
        }
        clockPosController.isExpandedStackActive = { notifStackController.isExpandedStackActive() }
        clockPosController.isPointInExpandedStack = { panel, x, y ->
            notifStackController.isPointInExpandedStack(panel, x, y)
        }
        clockPosController.isPointInVisibleMusic = { panel, x, y ->
            musicController.isPointInVisibleMusicContainer(panel, x, y)
        }
        clockPosController.onClockGeometryChanged = {
            notifStackController.onClockGeometryChanged()
        }
        notifStackController.onStackLayoutChanged = {
            musicController.onNotifStackLayoutChanged()
            clockPosController.onStackLayoutChanged()
        }
        notifStackController.onStackStateChanged = { stackExpanded, shadeOrQs ->
            musicController.updateStackInteractionState(stackExpanded, shadeOrQs)
        }
        notifStackController.onGroupTransitionStart = { expand, finalStackedTop ->
            musicController.onGroupTransitionStart(expand, finalStackedTop)
            clockPosController.onGroupTransitionStart(expand, finalStackedTop)
        }
        notifStackController.onGroupTransitionTick = { progress ->
            musicController.onGroupTransitionTick(progress)
            clockPosController.onGroupTransitionTick(progress)
        }
        notifStackController.onGroupTransitionEnd = { expanded ->
            musicController.onGroupTransitionEnd(expanded)
            clockPosController.onGroupTransitionEnd(expanded)
        }
    }
    private val shortcutController = ShortcutBackdropController(
        wallpaperProvider = wallpaperProvider,
        onIconBackgroundStripChanged = { ShortcutAffordanceHooks.requestShortcutIconsRefresh() },
    )

    private var xPrefs: XSharedPreferences? = null
    private var lastLoggedConfig: BlurConfig? = null
    private var lastProviderConfig: BlurConfig? = null
    private var lastXPrefsConfig: BlurConfig? = null
    private var preferProvider: Boolean = false
    private val startupProviderChecked = AtomicBoolean(false)
    private var lastPrefsPathLogged: String? = null
    private var lastProviderQueryAtMs: Long = 0L
    private val providerQueryInFlight = AtomicBoolean(false)
    private val pendingProviderForce = AtomicBoolean(false)
    private val prefsProviderUri: Uri = Uri.parse(PrefsContract.PREFS_PROVIDER_URI)
    private var statusViewRef: WeakReference<ViewGroup>? = null
    private var viewModelRef: WeakReference<Any>? = null
    private var pagesControllerRef: WeakReference<Any>? = null
    private var receiverContextRef: WeakReference<Context>? = null
    private var isReceiverRegistered: Boolean = false
    private var notificationHostBound: Boolean = false

    private val aodOrHiddenStateNames = setOf("AOD", "DASHBOARD_AOD", "LOCK_AMBIENT", "NONE")

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            runOnMain {
                when (action) {
                    PrefsContract.ACTION_PREFS_UPDATED -> {
                        // Never read data from broadcast extras; force-reload XSharedPreferences and verify via provider.
                        reloadPrefs(forceFresh = true)
                        syncPrefsFromProviderAsync(force = true)
                        rebindFromController()
                    }
                    PrefsContract.ACTION_OPEN_CLOCK_POS_EDITOR -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            val sender = sentFromPackage
                            if (sender != null && sender != PrefsContract.MODULE_PACKAGE_NAME) {
                                return@runOnMain
                            }
                        }
                        clockPosController.requestEnterEditMode(lockScreenNow = true)
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        clockPosController.onScreenOff()
                        notifStackController.resetToCollapsedStack()
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        reloadPrefs()
                        notifStackController.resetToCollapsedStack()
                        clockController.updateBoundsAndVisibility(requestWallpaperIfMissing = true)
                        complicationController.sync(requestWallpaperIfMissing = true)
                        musicController.sync(requestWallpaperIfMissing = true)
                        notificationController.invalidateAll(requestWallpaperIfMissing = true)
                        shortcutController.sync(requestWallpaperIfMissing = true)
                    }
                    @Suppress("DEPRECATION")
                    Intent.ACTION_WALLPAPER_CHANGED -> {
                        SystemUiBlurHooks.resetSignature()
                        wallpaperProvider.invalidate()
                        depthController.clearCachedMask()
                        refreshBottomWhiteWallpaper(fallback = null)
                        clockController.updateBoundsAndVisibility(requestWallpaperIfMissing = true)
                        complicationController.sync(requestWallpaperIfMissing = true)
                        musicController.sync(requestWallpaperIfMissing = true)
                        notificationController.invalidateAll(requestWallpaperIfMissing = true)
                        shortcutController.sync(requestWallpaperIfMissing = true)
                    }
                }
            }
        }
    }

    fun initPrefs(prefs: XSharedPreferences) {
        xPrefs = prefs
        reloadPrefs()
    }

    private fun notifyWallpaperUpdated() {
        clockController.updateBoundsAndVisibility(requestWallpaperIfMissing = false)
        complicationController.sync(requestWallpaperIfMissing = false)
        musicController.sync(requestWallpaperIfMissing = false)
        notificationController.invalidateAll(requestWallpaperIfMissing = false)
        shortcutController.sync(requestWallpaperIfMissing = false)
    }

    fun tryInstallSystemUi(classLoader: ClassLoader?): Boolean {
        val onWallpaperUpdated = ::notifyWallpaperUpdated
        wallpaperProvider.setOnSnapshotReadyListener { runOnMain(::notifyWallpaperUpdated) }
        val onBlurReducedChanged: (Boolean) -> Unit = { reduced ->
            clockController.updateBlurReduced(reduced)
            complicationController.updateBlurReduced(reduced)
            musicController.updateBlurReduced(reduced)
            notificationController.updateBlurReduced(reduced)
            shortcutController.updateBlurReduced(reduced)
        }
        val onKeyguardStateEntered = {
            reloadPrefs()
            rebindFromController()
        }

        val systemUiInstalled = SystemUiBlurHooks.tryInstall(
            classLoader = classLoader,
            wallpaperProvider = wallpaperProvider,
            runOnMain = ::runOnMain,
            onWallpaperUpdated = onWallpaperUpdated,
            onBlurReducedChanged = onBlurReducedChanged,
            onKeyguardStateEntered = onKeyguardStateEntered,
            onKeyguardStateChanged = { onKeyguard ->
                notificationController.updateKeyguardState(onKeyguard)
                musicController.updateKeyguardState(onKeyguard)
                clockPosController.onKeyguardStateChanged(onKeyguard)
                if (!onKeyguard) {
                    notifStackController.resetToCollapsedStack()
                }
            },
        )
        val wallpaperInstalled = KeyguardWallpaperHooks.tryInstall(
            classLoader = classLoader,
            wallpaperProvider = wallpaperProvider,
            runOnMain = ::runOnMain,
            onWallpaperUpdated = onWallpaperUpdated,
            onBlurReducedChanged = onBlurReducedChanged,
            onKeyguardStateEntered = onKeyguardStateEntered,
            onDlsViewModeChanged = { isOverlay ->
                shortcutController.updatePluginLockOverlay(isOverlay)
            },
            onBottomWhiteWallpaperChanged = {
                refreshBottomWhiteWallpaper(fallback = null)
            },
        )
        val shortcutsInstalled = ShortcutHooks.install(
            classLoader = classLoader,
            shortcutController = shortcutController,
            runOnMain = ::runOnMain,
            reloadPrefs = ::reloadPrefs,
            onViewBound = ::handleShortcutViewBound,
            onViewDetached = ::maybeUnregisterReceivers,
        )
        val affordanceInstalled = ShortcutAffordanceHooks.install(
            classLoader = classLoader,
            shortcutController = shortcutController,
            runOnMain = ::runOnMain,
            onViewBound = ::handleShortcutViewBound,
            onBottomWhiteWallpaperRefresh = {
                refreshBottomWhiteWallpaper(fallback = null)
            },
        )
        val notificationsInstalled = NotificationHooks.install(
            classLoader = classLoader,
            controller = notificationController,
            onViewBound = ::handleNotificationViewBound,
        )
        val notifStackInstalled = notifStackController.install(classLoader)
        val clockPosInstalled = clockPosController.install(classLoader)
        return systemUiInstalled || wallpaperInstalled || shortcutsInstalled ||
            affordanceInstalled || notificationsInstalled || notifStackInstalled || clockPosInstalled
    }

    @Synchronized
    fun tryInstall(classLoader: ClassLoader?): Boolean {
        if (classLoader == null) return false
        if (hookedClassLoaders.contains(classLoader)) return true

        val statusViewClass = XposedHelpers.findClassIfExists(CLASS_STATUS_VIEW, classLoader)
            ?: return false
        val actualLoader = statusViewClass.classLoader ?: classLoader
        if (hookedClassLoaders.contains(actualLoader)) {
            hookedClassLoaders.add(classLoader)
            return true
        }

        val controllerClass = XposedHelpers.findClassIfExists(CLASS_PAGES_CONTROLLER, actualLoader)
        val pageClass = XposedHelpers.findClassIfExists(CLASS_FACE_WIDGET_PAGE, actualLoader)
        val pageStateClass = XposedHelpers.findClassIfExists(CLASS_PAGE_STATE_ENUM, actualLoader)
        val pageLocationClass = XposedHelpers.findClassIfExists(CLASS_PAGE_LOCATION_ENUM, actualLoader)

        if (controllerClass == null || pageClass == null || pageStateClass == null || pageLocationClass == null) {
            XposedBridge.log("$LOG_TAG: Missing expected verified FaceWidget classes in $actualLoader; skipping hook.")
            return false
        }

        hookedClassLoaders.add(actualLoader)
        hookedClassLoaders.add(classLoader)

        wallpaperProvider.setOnSnapshotReadyListener { runOnMain(::notifyWallpaperUpdated) }
        hookStatusView(statusViewClass)
        hookPagesController(controllerClass, pageStateClass, pageLocationClass, actualLoader)
        hookFaceWidgetPage(pageClass, pageStateClass)
        ClockPageAndComplicationHooks.install(
            classLoader = actualLoader,
            clockController = clockController,
            complicationController = complicationController,
            runOnMain = ::runOnMain,
            reloadPrefs = ::reloadPrefs,
            isFullscreenClock = ::isFullscreenPage,
            isAodState = ::isAodStateEnum,
            onClockGravityChanged = { clockPosController.onNativeClockGravityChanged() },
        )
        FaceWidgetViewModelHooks.install(
            classLoader = actualLoader,
            statusViewClass = statusViewClass,
            pageStateClass = pageStateClass,
            runOnMain = ::runOnMain,
            onViewModelBound = ::handleViewModelBound,
            onDarkAmountChanged = { amount ->
                clockController.updateDarkAmount(amount)
                complicationController.updateDarkAmount(amount)
                musicController.updateDarkAmount(amount)
                notificationController.updateDarkAmount(amount)
                shortcutController.updateDarkAmount(amount)
                clockPosController.updateDarkAmount(amount)
                if (amount >= 0.5f) {
                    notifStackController.resetToCollapsedStack()
                }
            },
            onDozingChanged = { dozing ->
                clockController.updateDozing(dozing)
                complicationController.updateDozing(dozing)
                musicController.updateDozing(dozing)
                notificationController.updateDozing(dozing)
                shortcutController.updateGlobalDozing(dozing)
                clockPosController.updateDozing(dozing)
                if (dozing) {
                    notifStackController.resetToCollapsedStack()
                }
            },
            onStatusViewVisibleChanged = { visible ->
                if (visible) reloadPrefs()
                clockController.updateStatusViewVisible(visible)
                complicationController.updateStatusViewVisible(visible)
                musicController.updateStatusViewVisible(visible)
            },
            onClipLayoutVisibleChanged = { visible ->
                clockController.updateClipLayoutVisible(visible)
            },
            onWakingUp = {
                reloadPrefs()
                clockController.updateDozing(false)
                complicationController.updateDozing(false)
                musicController.updateDozing(false)
                notificationController.updateDozing(false)
                shortcutController.updateGlobalDozing(false)
                clockPosController.updateDozing(false)
                rebindFromController()
            },
            onGoingToSleep = {
                clockController.updateDozing(true)
                complicationController.updateDozing(true)
                musicController.updateDozing(true)
                notificationController.updateDozing(true)
                shortcutController.updateGlobalDozing(true)
                clockPosController.updateDozing(true)
                notifStackController.resetToCollapsedStack()
            },
            onGeometryOrLayoutChanged = ::handleViewModelGeometryChanged,
            onViewModelDestroyed = ::handleViewModelDestroyed,
        )
        ClockPositionHooks.install(
            classLoader = actualLoader,
            isCustomPositionActive = { clockPosController.isCustomPositionEnabled() },
        )
        MusicPageHooks.install(
            classLoader = actualLoader,
            pageStateClass = pageStateClass,
            musicController = musicController,
            runOnMain = ::runOnMain,
            reloadPrefs = ::reloadPrefs,
            isFullscreenPage = ::isFullscreenPage,
            isAodState = ::isAodStateEnum,
            onRebindMusicFromContainer = ::bindMusicFromContainer,
        )

        XposedBridge.log("$LOG_TAG: Installed verified clock, complication, music & ViewModel hooks in $actualLoader")
        return true
    }

    private fun hookStatusView(statusViewClass: Class<*>) {
        // public final void onAttachedToWindow()
        runCatching {
            XposedHelpers.findAndHookMethod(
                statusViewClass,
                "onAttachedToWindow",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? ViewGroup ?: return
                        runOnMain {
                            statusViewRef = WeakReference(view)
                            reloadPrefs()
                            val isVisible = view.visibility == View.VISIBLE
                            clockController.updateStatusViewVisible(isVisible)
                            complicationController.updateStatusViewVisible(isVisible)
                            musicController.updateStatusViewVisible(isVisible)

                            val hostContext = resolveSystemUiContext(view.context)
                            clockController.setHostContext(hostContext)
                            complicationController.setHostContext(hostContext)
                            musicController.setHostContext(hostContext)
                            notificationController.setHostContext(hostContext)
                            notificationHostBound = true
                            shortcutController.setHostContext(hostContext)
                            registerReceivers(hostContext)

                            val viewModel = runCatching { XposedHelpers.getObjectField(view, "c") }.getOrNull()
                            if (viewModel != null) {
                                viewModelRef = WeakReference(viewModel)
                                syncViewModelFlags(viewModel)
                            }
                            val controller = viewModel?.let {
                                runCatching { XposedHelpers.getObjectField(it, "m") }.getOrNull()
                            }
                            if (controller != null) {
                                pagesControllerRef = WeakReference(controller)
                                syncControllerFlags(controller)
                            }
                            bindComplicationFromViewModel(viewModel, view)
                            bindMusicFromViewModel(viewModel, view)
                            rebindFromController()
                            view.post {
                                bindComplicationFromViewModel(viewModel, view)
                                bindMusicFromViewModel(viewModel, view)
                                rebindFromController()
                            }
                        }
                    }
                },
            )
        }.onFailure { logHookError("SecKeyguardStatusView.onAttachedToWindow", it) }

        // public final void onDetachedFromWindow()
        runCatching {
            XposedHelpers.findAndHookMethod(
                statusViewClass,
                "onDetachedFromWindow",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? ViewGroup ?: return
                        runOnMain {
                            if (statusViewRef?.get() === view) {
                                clockController.detach()
                                complicationController.detach()
                                musicController.detach()
                                statusViewRef = null
                                maybeUnregisterReceivers()
                            }
                        }
                    }
                },
            )
        }.onFailure { logHookError("SecKeyguardStatusView.onDetachedFromWindow", it) }

        // public final void onConfigurationChanged(Configuration)
        runCatching {
            XposedHelpers.findAndHookMethod(
                statusViewClass,
                "onConfigurationChanged",
                Configuration::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        runOnMain {
                            SystemUiBlurHooks.resetSignature()
                            wallpaperProvider.invalidate()
                            SystemUiBlurHooks.refreshFromActiveWallpaper()
                            refreshBottomWhiteWallpaper(fallback = null)
                            reloadPrefs()
                            rebindFromController()
                        }
                    }
                },
            )
        }.onFailure { logHookError("SecKeyguardStatusView.onConfigurationChanged", it) }

        // public final void onWindowFocusChanged(boolean)
        runCatching {
            XposedHelpers.findAndHookMethod(
                statusViewClass,
                "onWindowFocusChanged",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val hasFocus = param.args.firstOrNull() as? Boolean ?: return
                        if (hasFocus) {
                            runOnMain {
                                reloadPrefs()
                                rebindFromController()
                            }
                        }
                    }
                },
            )
        }.onFailure { logHookError("SecKeyguardStatusView.onWindowFocusChanged", it) }

        // public void setVisibility(int)
        runCatching {
            XposedHelpers.findAndHookMethod(
                statusViewClass,
                "setVisibility",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val visibility = param.args.firstOrNull() as? Int ?: return
                        runOnMain {
                            val isVisible = visibility == View.VISIBLE
                            if (isVisible) reloadPrefs()
                            clockController.updateStatusViewVisible(isVisible)
                            complicationController.updateStatusViewVisible(isVisible)
                            musicController.updateStatusViewVisible(isVisible)
                        }
                    }
                },
            )
        }.onFailure { logHookError("SecKeyguardStatusView.setVisibility", it) }
    }

    private fun hookPagesController(
        controllerClass: Class<*>,
        pageStateClass: Class<*>,
        pageLocationClass: Class<*>,
        classLoader: ClassLoader,
    ) {
        // public final void i(float) -> setDarkAmount
        runCatching {
            XposedHelpers.findAndHookMethod(
                controllerClass,
                "i",
                Float::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val amount = param.args.firstOrNull() as? Float ?: return
                        val controller = param.thisObject
                        runOnMain {
                            controller?.let {
                                pagesControllerRef = WeakReference(it)
                                syncWhiteWallpaper(it)
                            }
                            clockController.updateDarkAmount(amount)
                            complicationController.updateDarkAmount(amount)
                            musicController.updateDarkAmount(amount)
                            notificationController.updateDarkAmount(amount)
                            shortcutController.updateDarkAmount(amount)
                        }
                    }
                },
            )
        }.onFailure { logHookError("FaceWidgetPagesController.i(float)", it) }

        // public final boolean j(pages.d, pages.c, boolean, f5.g) -> setPageState
        val predicateClass = XposedHelpers.findClassIfExists(CLASS_PREDICATE_ARG, classLoader)
        if (predicateClass != null) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    controllerClass,
                    "j",
                    pageStateClass,
                    pageLocationClass,
                    Boolean::class.javaPrimitiveType,
                    predicateClass,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val controller = param.thisObject
                            val stateEnum = param.args[0] as? Enum<*>
                            val locationEnum = param.args[1] as? Enum<*>
                            runOnMain {
                                pagesControllerRef = WeakReference(controller)
                                if (locationEnum == null || locationEnum.name == "LOCKSCREEN") {
                                    val isAod = isAodStateEnum(stateEnum)
                                    if (!isAod) reloadPrefs()
                                    clockController.updatePageState(
                                        aodOrHidden = isAod,
                                        fullscreen = false,
                                    )
                                    complicationController.updatePageState(aodOrHidden = isAod)
                                    musicController.updatePageState(aodOrHidden = isAod)
                                    notificationController.updatePageState(aodOrHidden = isAod)
                                    shortcutController.updatePageState(aodOrHidden = isAod)
                                    rebindFromController()
                                }
                            }
                        }
                    },
                )
            }.onFailure { logHookError("FaceWidgetPagesController.j(d,c,boolean,g)", it) }
        }

        // public final varargs void h(facewidget.e, boolean, Object[]) -> refreshViews
        val reasonClass = XposedHelpers.findClassIfExists(CLASS_REFRESH_REASON_ENUM, classLoader)
        if (reasonClass != null) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    controllerClass,
                    "h",
                    reasonClass,
                    Boolean::class.javaPrimitiveType,
                    Array<Any>::class.java,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val controller = param.thisObject
                            val reason = param.args.firstOrNull() as? Enum<*>
                            runOnMain {
                                controller?.let {
                                    pagesControllerRef = WeakReference(it)
                                    syncWhiteWallpaper(it)
                                }
                                if (reason?.name == "WHITE_BG_CHANGED") {
                                    SystemUiBlurHooks.resetSignature()
                                    wallpaperProvider.invalidate()
                                    SystemUiBlurHooks.refreshFromActiveWallpaper()
                                }
                                reloadPrefs()
                                rebindFromController()
                            }
                        }
                    },
                )
            }.onFailure { logHookError("FaceWidgetPagesController.h(e,boolean,Object[])", it) }
        }
    }

    private fun hookFaceWidgetPage(pageClass: Class<*>, pageStateClass: Class<*>) {
        // public synchronized void A(pages.d, boolean) -> setPageState(pageType, force)
        runCatching {
            XposedHelpers.findAndHookMethod(
                pageClass,
                "A",
                pageStateClass,
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            if (!isLockscreenClockPage(page)) return@runOnMain
                            syncClockPage(page)
                        }
                    }
                },
            )
        }.onFailure { logHookError("FaceWidgetPage.A(d,boolean)", it) }
    }

    private fun isFullscreenPage(page: FrameLayout): Boolean {
        return runCatching {
            XposedHelpers.callMethod(page, "i") as? Boolean
        }.getOrNull() ?: false
    }

    private fun isAodStateEnum(stateEnum: Enum<*>?): Boolean {
        return stateEnum == null || stateEnum.name in aodOrHiddenStateNames
    }

    private fun isLockscreenClockPage(page: FrameLayout): Boolean {
        val pkgName = runCatching {
            XposedHelpers.callMethod(page, "getPackageName") as? String
        }.getOrNull()
        val tagName = runCatching {
            XposedHelpers.callMethod(page, "getTag") as? String
        }.getOrNull()
        if (pkgName != CLOCK_PACKAGE_KEY && tagName != CLOCK_PAGE_TAG) {
            return false
        }
        return !isFullscreenPage(page)
    }

    private fun syncClockPage(page: FrameLayout) {
        val stateEnum = runCatching { XposedHelpers.getObjectField(page, "u") as? Enum<*> }.getOrNull()
        val holder = runCatching { XposedHelpers.callMethod(page, "getHolder") as? ViewGroup }.getOrNull()
        val clockView = runCatching { XposedHelpers.getObjectField(page, "H") as? View }.getOrNull()
        val isDozing = runCatching { XposedHelpers.getBooleanField(page, "k0") }.getOrNull()
        val darkAmount = runCatching { XposedHelpers.getFloatField(page, "f0") }.getOrNull()

        clockController.updatePageState(aodOrHidden = isAodStateEnum(stateEnum), fullscreen = false)
        if (isDozing != null) clockController.updateDozing(isDozing)
        if (darkAmount != null) clockController.updateDarkAmount(darkAmount)
        clockController.attachClockPage(page, holder, clockView)
    }

    private fun syncControllerFlags(controller: Any) {
        syncWhiteWallpaper(controller)
        val stateEnum = runCatching { XposedHelpers.getObjectField(controller, "j") as? Enum<*> }.getOrNull()
        if (stateEnum != null) {
            val isAod = isAodStateEnum(stateEnum)
            clockController.updatePageState(aodOrHidden = isAod, fullscreen = false)
            complicationController.updatePageState(aodOrHidden = isAod)
            musicController.updatePageState(aodOrHidden = isAod)
            notificationController.updatePageState(aodOrHidden = isAod)
            shortcutController.updatePageState(aodOrHidden = isAod)
        }
    }

    private fun syncWhiteWallpaper(controller: Any) {
        val isWhite = runCatching { XposedHelpers.getBooleanField(controller, "m") }.getOrNull() ?: return
        clockController.updateWhiteWallpaper(isWhite)
        complicationController.updateWhiteWallpaper(isWhite)
        musicController.updateWhiteWallpaper(isWhite)
        notificationController.updateWhiteWallpaper(isWhite)
        refreshBottomWhiteWallpaper(fallback = isWhite)
    }

    private fun refreshBottomWhiteWallpaper(fallback: Boolean?) {
        val bottomWhite = KeyguardWallpaperHooks.isWhiteKeyguardWallpaper("bottom") ?: fallback ?: return
        shortcutController.updateWhiteWallpaper(bottomWhite)
    }

    private fun handleViewModelBound(viewModel: Any, statusView: ViewGroup) {
        viewModelRef = WeakReference(viewModel)
        statusViewRef = WeakReference(statusView)
        reloadPrefs()
        val hostContext = resolveSystemUiContext(statusView.context)
        clockController.setHostContext(hostContext)
        complicationController.setHostContext(hostContext)
        musicController.setHostContext(hostContext)
        notificationController.setHostContext(hostContext)
        notificationHostBound = true
        shortcutController.setHostContext(hostContext)
        registerReceivers(hostContext)

        val isVisible = statusView.visibility == View.VISIBLE
        clockController.updateStatusViewVisible(isVisible)
        complicationController.updateStatusViewVisible(isVisible)
        musicController.updateStatusViewVisible(isVisible)
        syncViewModelFlags(viewModel)

        val controller = runCatching { XposedHelpers.getObjectField(viewModel, "m") }.getOrNull()
        if (controller != null) {
            pagesControllerRef = WeakReference(controller)
            syncControllerFlags(controller)
        }
        bindComplicationFromViewModel(viewModel, statusView)
        bindMusicFromViewModel(viewModel, statusView)
        rebindFromController()
    }

    private fun handleViewModelGeometryChanged(viewModel: Any) {
        if (viewModelRef?.get() === null || viewModelRef?.get() === viewModel) {
            FaceWidgetViewModelHooks.readClipLayoutVisible(viewModel)?.let {
                clockController.updateClipLayoutVisible(it)
            }
            clockController.requestGeometryRefresh()
            complicationController.sync(requestWallpaperIfMissing = false)
            musicController.sync(requestWallpaperIfMissing = false)
            val statusView = statusViewRef?.get()
            if (statusView != null && statusView.isAttachedToWindow) {
                statusView.post {
                    clockController.requestGeometryRefresh()
                    complicationController.sync(requestWallpaperIfMissing = false)
                    musicController.sync(requestWallpaperIfMissing = false)
                }
            }
        }
    }

    private fun handleViewModelDestroyed(viewModel: Any) {
        val vmStatus = runCatching {
            XposedHelpers.getObjectField(viewModel, "R") as? ViewGroup
        }.getOrNull()
        val matches = viewModelRef?.get() === viewModel ||
            (vmStatus != null && statusViewRef?.get() === vmStatus)
        if (!matches) return
        clockController.detach()
        complicationController.detach()
        musicController.detach()
        viewModelRef = null
        statusViewRef = null
        pagesControllerRef = null
        maybeUnregisterReceivers()
    }

    private fun syncViewModelFlags(viewModel: Any) {
        FaceWidgetViewModelHooks.readDozing(viewModel)?.let { dozing ->
            clockController.updateDozing(dozing)
            complicationController.updateDozing(dozing)
            musicController.updateDozing(dozing)
            notificationController.updateDozing(dozing)
            shortcutController.updateGlobalDozing(dozing)
        }
        FaceWidgetViewModelHooks.readDarkAmount(viewModel)?.let { amount ->
            clockController.updateDarkAmount(amount)
            complicationController.updateDarkAmount(amount)
            musicController.updateDarkAmount(amount)
            notificationController.updateDarkAmount(amount)
            shortcutController.updateDarkAmount(amount)
        }
        FaceWidgetViewModelHooks.readClipLayoutVisible(viewModel)?.let { visible ->
            clockController.updateClipLayoutVisible(visible)
        }
    }

    private fun bindComplicationFromViewModel(viewModel: Any?, statusView: ViewGroup) {
        val fromVm = viewModel?.let { vm ->
            runCatching {
                val compCtrl = XposedHelpers.getObjectField(vm, "H")
                compCtrl?.let { XposedHelpers.getObjectField(it, "e") as? ViewGroup }
            }.getOrNull() ?: runCatching {
                XposedHelpers.getObjectField(vm, "W") as? ViewGroup
            }.getOrNull()
        }
        if (fromVm != null) {
            complicationController.attach(fromVm)
            return
        }
        val pkg = statusView.context.packageName
        @SuppressLint("DiscouragedApi")
        val id = statusView.resources.getIdentifier("keyguard_complication_container", "id", pkg)
        if (id != 0) {
            val found = statusView.findViewById<View>(id) as? ViewGroup
            if (found != null) {
                complicationController.attach(found)
            }
        }
    }

    private fun rebindFromController() {
        val page = findClockPage()
        if (page != null && isLockscreenClockPage(page)) {
            syncClockPage(page)
        }
        complicationController.sync(requestWallpaperIfMissing = false)

        val statusView = statusViewRef?.get()
        if (statusView != null) {
            findMusicContainer(viewModelRef?.get(), statusView)?.let { container ->
                musicController.attachMusicContainer(container)
                musicController.updateMusicContainerVisible(container.visibility == View.VISIBLE)
            }
        }
        val musicPage = findMusicPage()
        if (musicPage != null) {
            MusicPageHooks.bindMusicPage(
                page = musicPage,
                musicController = musicController,
                isFullscreenPage = ::isFullscreenPage,
                isAodState = ::isAodStateEnum,
            )
        } else {
            musicController.sync(requestWallpaperIfMissing = false)
        }
        notificationController.invalidateAll(requestWallpaperIfMissing = false)
        shortcutController.sync(requestWallpaperIfMissing = false)
    }

    private fun findPageFromController(packageKey: String): FrameLayout? {
        val controller = pagesControllerRef?.get() ?: return null
        val loader = controller.javaClass.classLoader
        val locClass = XposedHelpers.findClassIfExists(CLASS_PAGE_LOCATION_ENUM, loader)
        val lockscreenConst = locClass?.let {
            runCatching { XposedHelpers.getStaticObjectField(it, "LOCKSCREEN") }.getOrNull()
        } ?: return null
        return runCatching {
            XposedHelpers.callMethod(controller, "d", lockscreenConst, packageKey)
        }.getOrNull() as? FrameLayout
    }

    private fun findClockPage(): FrameLayout? {
        findPageFromController(CLOCK_PACKAGE_KEY)?.let { return it }

        val statusView = statusViewRef?.get() ?: return null
        val pkg = statusView.context.packageName
        @SuppressLint("DiscouragedApi")
        val id = statusView.resources.getIdentifier("keyguard_clock_page", "id", pkg)
        if (id != 0) {
            return statusView.findViewById<View>(id) as? FrameLayout
        }
        return null
    }

    private fun findMusicContainer(viewModel: Any?, statusView: ViewGroup): ViewGroup? {
        val fromVm = viewModel?.let { vm ->
            runCatching { XposedHelpers.getObjectField(vm, "U") as? ViewGroup }.getOrNull()
        }
        if (fromVm != null) return fromVm

        val res = statusView.resources
        @SuppressLint("DiscouragedApi")
        val idByCtx = res.getIdentifier("keyguard_music_container", "id", statusView.context.packageName)
        @SuppressLint("DiscouragedApi")
        val id = when {
            idByCtx != 0 -> idByCtx
            else -> res.getIdentifier("keyguard_music_container", "id", PrefsContract.CLOCKPACK_PACKAGE)
                .takeIf { it != 0 } ?: FALLBACK_ID_MUSIC_CONTAINER
        }
        return statusView.findViewById<View>(id) as? ViewGroup
    }

    private fun bindMusicFromViewModel(viewModel: Any?, statusView: ViewGroup) {
        val container = findMusicContainer(viewModel, statusView) ?: return
        musicController.attachMusicContainer(container)
        musicController.updateMusicContainerVisible(container.visibility == View.VISIBLE)
        bindMusicFromContainer(container)
    }

    private fun bindMusicFromContainer(container: ViewGroup) {
        musicController.attachMusicContainer(container)
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i) as? FrameLayout ?: continue
            if (child.javaClass.name == MusicPageHooks.CLASS_MUSIC_PAGE) {
                MusicPageHooks.bindMusicPage(
                    page = child,
                    musicController = musicController,
                    isFullscreenPage = ::isFullscreenPage,
                    isAodState = ::isAodStateEnum,
                )
                return
            }
        }
        findMusicPage()?.let { page ->
            MusicPageHooks.bindMusicPage(
                page = page,
                musicController = musicController,
                isFullscreenPage = ::isFullscreenPage,
                isAodState = ::isAodStateEnum,
            )
        }
    }

    private fun findMusicPage(): FrameLayout? {
        return findPageFromController(MusicPageHooks.MUSIC_PACKAGE_KEY)
    }

    private fun reloadPrefs(forceFresh: Boolean = false) {
        val prevPrefs = xPrefs
        val prefs = if (forceFresh || prevPrefs == null) {
            runCatching {
                XSharedPreferences(PrefsContract.MODULE_PACKAGE_NAME, PrefsContract.PREFS_NAME)
            }.onFailure {
                logHookError("XSharedPreferences(init)", it)
            }.getOrNull()?.also { xPrefs = it } ?: prevPrefs
        } else {
            prevPrefs
        }

        val xConfig = prefs?.let { readFromXSharedPreferences(it, forceFresh = forceFresh) }
        lastXPrefsConfig = xConfig

        if (xConfig != null && !preferProvider) {
            applyConfig(xConfig, source = "xprefs")
            if (startupProviderChecked.compareAndSet(false, true)) {
                syncPrefsFromProviderAsync(force = false)
            }
            return
        }

        // Keep the authoritative provider config instead of clobbering it with stale/default xPrefs.
        val fallback = lastProviderConfig
        if (fallback != null) {
            applyConfig(fallback, source = "provider-cache")
        } else if (xConfig != null) {
            applyConfig(xConfig, source = "xprefs")
        }
        syncPrefsFromProviderAsync(force = forceFresh)
    }

    private fun readFromXSharedPreferences(
        prefs: XSharedPreferences,
        forceFresh: Boolean,
    ): BlurConfig? {
        return runCatching {
            if (!forceFresh) {
                prefs.reload()
            }
            val file = runCatching { prefs.file }.getOrNull()
            val allEntries = runCatching { prefs.all }.getOrNull()
            val pathSummary = if (file != null) {
                "${file.absolutePath} exists=${file.exists()} canRead=${file.canRead()} " +
                    "len=${file.length()} mtime=${file.lastModified()} keys=${allEntries?.size ?: -1}"
            } else {
                "file=null keys=${allEntries?.size ?: -1}"
            }
            if (pathSummary != lastPrefsPathLogged && (allEntries == null || allEntries.isEmpty())) {
                lastPrefsPathLogged = pathSummary
                XposedBridge.log("$LOG_TAG: XSharedPreferences empty/unreadable ($pathSummary)")
            }
            if (allEntries.isNullOrEmpty()) {
                return@runCatching null
            }
            BlurConfig(
                clockBlurEnabled = prefs.getBoolean(
                    PrefsContract.KEY_CLOCK_ENABLED,
                    PrefsContract.DEFAULT_CLOCK_ENABLED,
                ),
                clockBlurOpacity = prefs.getFloat(
                    PrefsContract.KEY_CLOCK_OPACITY,
                    PrefsContract.DEFAULT_CLOCK_OPACITY,
                ).coerceIn(0f, 1f),
                widgetBlurEnabled = prefs.getBoolean(
                    PrefsContract.KEY_WIDGET_ENABLED,
                    PrefsContract.DEFAULT_WIDGET_ENABLED,
                ),
                widgetBlurOpacity = prefs.getFloat(
                    PrefsContract.KEY_WIDGET_OPACITY,
                    PrefsContract.DEFAULT_WIDGET_OPACITY,
                ).coerceIn(0f, 1f),
                musicBlurEnabled = prefs.getBoolean(
                    PrefsContract.KEY_MUSIC_ENABLED,
                    PrefsContract.DEFAULT_MUSIC_ENABLED,
                ),
                musicBlurOpacity = prefs.getFloat(
                    PrefsContract.KEY_MUSIC_OPACITY,
                    PrefsContract.DEFAULT_MUSIC_OPACITY,
                ).coerceIn(0f, 1f),
                notificationBlurEnabled = prefs.getBoolean(
                    PrefsContract.KEY_NOTIFICATION_ENABLED,
                    PrefsContract.DEFAULT_NOTIFICATION_ENABLED,
                ),
                notificationBlurOpacity = prefs.getFloat(
                    PrefsContract.KEY_NOTIFICATION_OPACITY,
                    PrefsContract.DEFAULT_NOTIFICATION_OPACITY,
                ).coerceIn(0f, 1f),
                shortcutBlurEnabled = prefs.getBoolean(
                    PrefsContract.KEY_SHORTCUT_ENABLED,
                    PrefsContract.DEFAULT_SHORTCUT_ENABLED,
                ),
                shortcutBlurOpacity = prefs.getFloat(
                    PrefsContract.KEY_SHORTCUT_OPACITY,
                    PrefsContract.DEFAULT_SHORTCUT_OPACITY,
                ).coerceIn(0f, 1f),
                clockDateOnTop = prefs.getBoolean(
                    PrefsContract.KEY_CLOCK_DATE_ON_TOP,
                    PrefsContract.DEFAULT_CLOCK_DATE_ON_TOP,
                ),
                lockNotifStackEnabled = prefs.getBoolean(
                    PrefsContract.KEY_LOCK_NOTIF_STACK_ENABLED,
                    PrefsContract.DEFAULT_LOCK_NOTIF_STACK_ENABLED,
                ),
                clockPosEnabled = prefs.getBoolean(
                    PrefsContract.KEY_CLOCK_POS_ENABLED,
                    PrefsContract.DEFAULT_CLOCK_POS_ENABLED,
                ),
                clockPosXRatio = prefs.getFloat(
                    PrefsContract.KEY_CLOCK_POS_X_RATIO,
                    PrefsContract.DEFAULT_CLOCK_POS_X_RATIO,
                ).let { if (it.isFinite()) it.coerceIn(0f, 1f) else PrefsContract.DEFAULT_CLOCK_POS_X_RATIO },
                clockPosYRatio = prefs.getFloat(
                    PrefsContract.KEY_CLOCK_POS_Y_RATIO,
                    PrefsContract.DEFAULT_CLOCK_POS_Y_RATIO,
                ).let { if (!it.isFinite()) PrefsContract.DEFAULT_CLOCK_POS_Y_RATIO else if (it < 0f) -1f else it.coerceIn(0f, 1f) },
                clockPosScale = prefs.getFloat(
                    PrefsContract.KEY_CLOCK_POS_SCALE,
                    PrefsContract.DEFAULT_CLOCK_POS_SCALE,
                ).let {
                    if (it.isFinite()) {
                        it.coerceIn(PrefsContract.MIN_CLOCK_POS_SCALE, PrefsContract.MAX_CLOCK_POS_SCALE)
                    } else {
                        PrefsContract.DEFAULT_CLOCK_POS_SCALE
                    }
                },
                depthWallpaperEnabled = prefs.getBoolean(
                    PrefsContract.KEY_DEPTH_WALLPAPER_ENABLED,
                    PrefsContract.DEFAULT_DEPTH_WALLPAPER_ENABLED,
                ),
            )
        }.onFailure {
            logHookError("reloadPrefs", it)
        }.getOrNull()
    }

    private fun syncPrefsFromProviderAsync(force: Boolean) {
        val ctx = receiverContextRef?.get()
            ?: runCatching { AndroidAppHelper.currentApplication() }.getOrNull()
            ?: return
        val now = SystemClock.elapsedRealtime()
        if (!force && lastProviderQueryAtMs > 0L && now - lastProviderQueryAtMs < PROVIDER_POLL_COOLDOWN_MS) {
            return
        }
        if (!providerQueryInFlight.compareAndSet(false, true)) {
            if (force) pendingProviderForce.set(true)
            return
        }
        lastProviderQueryAtMs = now
        val appContext = ctx.applicationContext ?: ctx

        prefsExecutor.execute {
            try {
                val loaded = runCatching { queryProviderConfig(appContext) }
                    .onFailure { logHookError("queryProviderConfig", it) }
                    .getOrNull()
                if (loaded != null) {
                    runOnMain {
                        val xCurrent = lastXPrefsConfig
                        preferProvider = xCurrent == null || xCurrent != loaded
                        lastProviderConfig = loaded
                        applyConfig(loaded, source = "provider")
                        rebindFromController()
                    }
                }
            } finally {
                providerQueryInFlight.set(false)
                if (pendingProviderForce.compareAndSet(true, false)) {
                    runOnMain { syncPrefsFromProviderAsync(force = true) }
                }
            }
        }
    }

    private fun queryProviderConfig(context: Context): BlurConfig? {
        val cursor = context.contentResolver.query(prefsProviderUri, null, null, null, null)
            ?: return null
        cursor.use { c ->
            if (!c.moveToFirst()) return null
            fun readBool(key: String, default: Boolean): Boolean {
                val idx = c.getColumnIndex(key)
                return if (idx >= 0 && !c.isNull(idx)) c.getInt(idx) != 0 else default
            }
            fun readFloat(key: String, default: Float): Float {
                val idx = c.getColumnIndex(key)
                return if (idx >= 0 && !c.isNull(idx)) c.getFloat(idx).coerceIn(0f, 1f) else default
            }
            return BlurConfig(
                clockBlurEnabled = readBool(
                    PrefsContract.KEY_CLOCK_ENABLED,
                    PrefsContract.DEFAULT_CLOCK_ENABLED,
                ),
                clockBlurOpacity = readFloat(
                    PrefsContract.KEY_CLOCK_OPACITY,
                    PrefsContract.DEFAULT_CLOCK_OPACITY,
                ),
                widgetBlurEnabled = readBool(
                    PrefsContract.KEY_WIDGET_ENABLED,
                    PrefsContract.DEFAULT_WIDGET_ENABLED,
                ),
                widgetBlurOpacity = readFloat(
                    PrefsContract.KEY_WIDGET_OPACITY,
                    PrefsContract.DEFAULT_WIDGET_OPACITY,
                ),
                musicBlurEnabled = readBool(
                    PrefsContract.KEY_MUSIC_ENABLED,
                    PrefsContract.DEFAULT_MUSIC_ENABLED,
                ),
                musicBlurOpacity = readFloat(
                    PrefsContract.KEY_MUSIC_OPACITY,
                    PrefsContract.DEFAULT_MUSIC_OPACITY,
                ),
                notificationBlurEnabled = readBool(
                    PrefsContract.KEY_NOTIFICATION_ENABLED,
                    PrefsContract.DEFAULT_NOTIFICATION_ENABLED,
                ),
                notificationBlurOpacity = readFloat(
                    PrefsContract.KEY_NOTIFICATION_OPACITY,
                    PrefsContract.DEFAULT_NOTIFICATION_OPACITY,
                ),
                shortcutBlurEnabled = readBool(
                    PrefsContract.KEY_SHORTCUT_ENABLED,
                    PrefsContract.DEFAULT_SHORTCUT_ENABLED,
                ),
                shortcutBlurOpacity = readFloat(
                    PrefsContract.KEY_SHORTCUT_OPACITY,
                    PrefsContract.DEFAULT_SHORTCUT_OPACITY,
                ),
                clockDateOnTop = readBool(
                    PrefsContract.KEY_CLOCK_DATE_ON_TOP,
                    PrefsContract.DEFAULT_CLOCK_DATE_ON_TOP,
                ),
                lockNotifStackEnabled = readBool(
                    PrefsContract.KEY_LOCK_NOTIF_STACK_ENABLED,
                    PrefsContract.DEFAULT_LOCK_NOTIF_STACK_ENABLED,
                ),
                clockPosEnabled = readBool(
                    PrefsContract.KEY_CLOCK_POS_ENABLED,
                    PrefsContract.DEFAULT_CLOCK_POS_ENABLED,
                ),
                clockPosXRatio = c.getColumnIndex(PrefsContract.KEY_CLOCK_POS_X_RATIO).let { idx ->
                    if (idx >= 0 && !c.isNull(idx)) {
                        val v = c.getFloat(idx)
                        if (v.isFinite()) v.coerceIn(0f, 1f) else PrefsContract.DEFAULT_CLOCK_POS_X_RATIO
                    } else {
                        PrefsContract.DEFAULT_CLOCK_POS_X_RATIO
                    }
                },
                clockPosYRatio = c.getColumnIndex(PrefsContract.KEY_CLOCK_POS_Y_RATIO).let { idx ->
                    if (idx >= 0 && !c.isNull(idx)) {
                        val v = c.getFloat(idx)
                        when {
                            !v.isFinite() -> PrefsContract.DEFAULT_CLOCK_POS_Y_RATIO
                            v < 0f -> -1f
                            else -> v.coerceIn(0f, 1f)
                        }
                    } else {
                        PrefsContract.DEFAULT_CLOCK_POS_Y_RATIO
                    }
                },
                clockPosScale = c.getColumnIndex(PrefsContract.KEY_CLOCK_POS_SCALE).let { idx ->
                    if (idx >= 0 && !c.isNull(idx)) {
                        val v = c.getFloat(idx)
                        if (v.isFinite()) {
                            v.coerceIn(PrefsContract.MIN_CLOCK_POS_SCALE, PrefsContract.MAX_CLOCK_POS_SCALE)
                        } else {
                            PrefsContract.DEFAULT_CLOCK_POS_SCALE
                        }
                    } else {
                        PrefsContract.DEFAULT_CLOCK_POS_SCALE
                    }
                },
                depthWallpaperEnabled = readBool(
                    PrefsContract.KEY_DEPTH_WALLPAPER_ENABLED,
                    PrefsContract.DEFAULT_DEPTH_WALLPAPER_ENABLED,
                ),
            )
        }
    }

    private fun applyConfig(config: BlurConfig, source: String) {
        if (config != lastLoggedConfig) {
            lastLoggedConfig = config
            XposedBridge.log(
                "$LOG_TAG: Loaded config ($source) " +
                    "(clock=${config.clockBlurEnabled}/${config.clockOpacityPercent}%, " +
                    "layout=${if (config.clockDateOnTop) "date-top" else "time-top"}, " +
                    "widget=${config.widgetBlurEnabled}/${config.widgetOpacityPercent}%, " +
                    "music=${config.musicBlurEnabled}/${config.musicOpacityPercent}%, " +
                    "notif=${config.notificationBlurEnabled}/${config.notificationOpacityPercent}%, " +
                    "notifStack=${config.lockNotifStackEnabled}, " +
                    "clockPos=${config.clockPosEnabled}(${config.clockPosXRatio},${config.clockPosYRatio},x${config.clockPosScale}), " +
                    "depth=${config.depthWallpaperEnabled}, " +
                    "shortcut=${config.shortcutBlurEnabled}/${config.shortcutOpacityPercent}%)",
            )
        }
        clockController.updateConfig(config)
        complicationController.updateConfig(config)
        musicController.updateConfig(config)
        notificationController.updateConfig(config)
        notifStackController.updateConfig(config)
        clockPosController.updateConfig(config)
        shortcutController.updateConfig(config)
    }

    private const val PROVIDER_POLL_COOLDOWN_MS = 3_000L

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerReceivers(context: Context) {
        if (isReceiverRegistered) return
        val appContext = context.applicationContext ?: context
        val filter = IntentFilter().apply {
            addAction(PrefsContract.ACTION_PREFS_UPDATED)
            addAction(PrefsContract.ACTION_OPEN_CLOCK_POS_EDITOR)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            @Suppress("DEPRECATION")
            addAction(Intent.ACTION_WALLPAPER_CHANGED)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(systemReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appContext.registerReceiver(systemReceiver, filter)
            }
            receiverContextRef = WeakReference(appContext)
            isReceiverRegistered = true
        }.onFailure { logHookError("registerReceivers", it) }
    }

    private fun handleShortcutViewBound(view: ViewGroup) {
        val hostContext = resolveSystemUiContext(view.context)
        shortcutController.setHostContext(hostContext)
        registerReceivers(hostContext)
        refreshBottomWhiteWallpaper(fallback = null)
    }

    private fun handleNotificationViewBound(view: View) {
        if (notificationHostBound && isReceiverRegistered) return
        val hostContext = resolveSystemUiContext(view.context)
        if (!notificationHostBound) {
            notificationController.setHostContext(hostContext)
            notificationHostBound = true
        }
        registerReceivers(hostContext)
    }

    private fun maybeUnregisterReceivers() {
        if (statusViewRef?.get() == null &&
            !shortcutController.isAttached() &&
            !notificationController.hasAttachedViews()
        ) {
            unregisterReceivers()
        }
    }

    private fun unregisterReceivers() {
        if (!isReceiverRegistered) return
        isReceiverRegistered = false
        val ctx = receiverContextRef?.get()
        receiverContextRef = null
        if (ctx != null) {
            runCatching { ctx.unregisterReceiver(systemReceiver) }
        }
    }

    private fun resolveSystemUiContext(fallback: Context): Context {
        return runCatching { AndroidAppHelper.currentApplication() }.getOrNull()
            ?: fallback.applicationContext
            ?: fallback
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun logHookError(where: String, error: Throwable) {
        XposedBridge.log("$LOG_TAG: Failed at $where: ${error.javaClass.simpleName}: ${error.message}")
    }
}
