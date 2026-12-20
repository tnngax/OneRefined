package com.example.hook

import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout

/**
 * Hooks ONLY the two verified music-player classes from the supplied One UI 6.1 ClockPack Smali:
 *  - com.samsung.android.app.facewidget.pages.music.FaceWidgetMusicPage
 *  - com.samsung.android.app.facewidget.pages.music.p (FaceWidgetMusicPageShownObserver)
 *
 * Strictly does NOT hook pages/music/m (RecyclerView adapter) or its ViewHolder, whose Smali
 * files are not supplied.
 */
internal object MusicPageHooks {
    private const val LOG_TAG = "LockBlur"
    const val CLASS_MUSIC_PAGE = "com.samsung.android.app.facewidget.pages.music.FaceWidgetMusicPage"
    private const val CLASS_MUSIC_SHOWN_OBSERVER = "com.samsung.android.app.facewidget.pages.music.p"
    private const val CLASS_TRANSPARENCY_DATA = "com.samsung.android.app.facewidget.pages.music.q"
    const val MUSIC_PACKAGE_KEY = "servicebox_music"

    fun install(
        classLoader: ClassLoader,
        pageStateClass: Class<*>,
        musicController: MusicBackdropController,
        runOnMain: (() -> Unit) -> Unit,
        reloadPrefs: () -> Unit,
        isFullscreenPage: (FrameLayout) -> Boolean,
        isAodState: (Enum<*>?) -> Boolean,
        onRebindMusicFromContainer: (ViewGroup) -> Unit,
    ) {
        val musicPageClass = XposedHelpers.findClassIfExists(CLASS_MUSIC_PAGE, classLoader)
        if (musicPageClass != null) {
            hookMusicPage(
                musicPageClass = musicPageClass,
                pageStateClass = pageStateClass,
                classLoader = classLoader,
                musicController = musicController,
                runOnMain = runOnMain,
                reloadPrefs = reloadPrefs,
                isFullscreenPage = isFullscreenPage,
                isAodState = isAodState,
            )
        }

        val observerClass = XposedHelpers.findClassIfExists(CLASS_MUSIC_SHOWN_OBSERVER, classLoader)
        if (observerClass != null) {
            hookShownObserver(
                observerClass = observerClass,
                musicController = musicController,
                runOnMain = runOnMain,
                onRebindMusicFromContainer = onRebindMusicFromContainer,
            )
        }
    }

    fun bindMusicPage(
        page: FrameLayout,
        musicController: MusicBackdropController,
        isFullscreenPage: (FrameLayout) -> Boolean,
        isAodState: (Enum<*>?) -> Boolean,
    ) {
        if (isFullscreenPage(page)) return
        val holder = runCatching { XposedHelpers.getObjectField(page, "D") as? ViewGroup }.getOrNull()
        val viewPager = runCatching { XposedHelpers.getObjectField(page, "L") as? ViewGroup }.getOrNull()
        val stateEnum = runCatching { XposedHelpers.getObjectField(page, "u") as? Enum<*> }.getOrNull()
        val isDozing = runCatching { XposedHelpers.getBooleanField(page, "i0") }.getOrNull()
        val isExpanded = runCatching { XposedHelpers.getBooleanField(page, "g0") }.getOrNull()
        val isTransparencyDark = runCatching { XposedHelpers.getBooleanField(page, "T") }.getOrNull()

        musicController.updatePageState(aodOrHidden = isAodState(stateEnum))
        if (isDozing != null) musicController.updateDozing(isDozing)
        musicController.updateMusicAppearanceFlags(
            expanded = isExpanded,
            transparencyDark = isTransparencyDark,
        )
        musicController.attachMusicPage(page, holder, viewPager)
    }

    private fun hookMusicPage(
        musicPageClass: Class<*>,
        pageStateClass: Class<*>,
        classLoader: ClassLoader,
        musicController: MusicBackdropController,
        runOnMain: (() -> Unit) -> Unit,
        reloadPrefs: () -> Unit,
        isFullscreenPage: (FrameLayout) -> Boolean,
        isAodState: (Enum<*>?) -> Boolean,
    ) {
        // public final void onAttachedToWindow()
        runCatching {
            XposedHelpers.findAndHookMethod(
                musicPageClass,
                "onAttachedToWindow",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            if (isFullscreenPage(page)) return@runOnMain
                            reloadPrefs()
                            bindMusicPage(page, musicController, isFullscreenPage, isAodState)
                            page.post { bindMusicPage(page, musicController, isFullscreenPage, isAodState) }
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetMusicPage.onAttachedToWindow", it) }

        // public final void onDetachedFromWindow()
        runCatching {
            XposedHelpers.findAndHookMethod(
                musicPageClass,
                "onDetachedFromWindow",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            if (musicController.isAttachedTo(page)) {
                                musicController.detach()
                            }
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetMusicPage.onDetachedFromWindow", it) }

        // public final void l() -> removeAllViews() & re-inflate layout 0x7f0d0111
        runCatching {
            XposedHelpers.findAndHookMethod(
                musicPageClass,
                "l",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            if (musicController.isAttachedTo(page)) {
                                musicController.hideAndRestoreAll()
                            }
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            if (isFullscreenPage(page)) return@runOnMain
                            bindMusicPage(page, musicController, isFullscreenPage, isAodState)
                            page.post { bindMusicPage(page, musicController, isFullscreenPage, isAodState) }
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetMusicPage.l()", it) }

        // public final synchronized void A(pages.d, boolean) -> setPageState
        runCatching {
            XposedHelpers.findAndHookMethod(
                musicPageClass,
                "A",
                pageStateClass,
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            bindMusicPage(page, musicController, isFullscreenPage, isAodState)
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetMusicPage.A(d,boolean)", it) }

        // public final void g(View) -> initViews; updates adapter, scales D, calls Q()
        runCatching {
            XposedHelpers.findAndHookMethod(
                musicPageClass,
                "g",
                View::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            bindMusicPage(page, musicController, isFullscreenPage, isAodState)
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetMusicPage.g(View)", it) }

        // public final void Q() -> updates D height (small/expand/single)
        runCatching {
            XposedHelpers.findAndHookMethod(
                musicPageClass,
                "Q",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            if (isFullscreenPage(page)) return@runOnMain
                            bindMusicPage(page, musicController, isFullscreenPage, isAodState)
                            page.post { musicController.sync(requestWallpaperIfMissing = false) }
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetMusicPage.Q()", it) }

        // public final void K(boolean) -> toggle expand/collapse (sets g0)
        runCatching {
            XposedHelpers.findAndHookMethod(
                musicPageClass,
                "K",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        val expanded = param.args.firstOrNull() as? Boolean ?: return
                        runOnMain {
                            if (isFullscreenPage(page)) return@runOnMain
                            musicController.updateMusicAppearanceFlags(expanded = expanded, transparencyDark = null)
                            page.post { musicController.sync(requestWallpaperIfMissing = false) }
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetMusicPage.K(boolean)", it) }

        // public void setDozing(boolean) -> restore native alphas BEFORE adapter rebinds for AOD
        runCatching {
            XposedHelpers.findAndHookMethod(
                musicPageClass,
                "setDozing",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        val dozing = param.args.firstOrNull() as? Boolean ?: return
                        if (dozing && !isFullscreenPage(page)) {
                            runOnMain { musicController.updateDozing(true) }
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        val dozing = param.args.firstOrNull() as? Boolean ?: return
                        if (!dozing && !isFullscreenPage(page)) {
                            runOnMain {
                                musicController.updateDozing(false)
                                bindMusicPage(page, musicController, isFullscreenPage, isAodState)
                            }
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetMusicPage.setDozing(boolean)", it) }

        // public void setOrientation(int)
        runCatching {
            XposedHelpers.findAndHookMethod(
                musicPageClass,
                "setOrientation",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            if (isFullscreenPage(page)) return@runOnMain
                            bindMusicPage(page, musicController, isFullscreenPage, isAodState)
                            page.post { musicController.sync(requestWallpaperIfMissing = false) }
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetMusicPage.setOrientation(int)", it) }

        // public final void t(Object) -> media data list updated (shows/hides holder D)
        runCatching {
            XposedHelpers.findAndHookMethod(
                musicPageClass,
                "t",
                Any::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            if (isFullscreenPage(page)) return@runOnMain
                            bindMusicPage(page, musicController, isFullscreenPage, isAodState)
                            page.post { musicController.sync(requestWallpaperIfMissing = false) }
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetMusicPage.t(Object)", it) }

        // public static void H(FaceWidgetMusicPage, pages.music.q) -> transparency data observer
        val transparencyClass = XposedHelpers.findClassIfExists(CLASS_TRANSPARENCY_DATA, classLoader)
        if (transparencyClass != null) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    musicPageClass,
                    "H",
                    musicPageClass,
                    transparencyClass,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val page = param.args.getOrNull(0) as? FrameLayout ?: return
                            runOnMain {
                                if (isFullscreenPage(page)) return@runOnMain
                                val isDark = runCatching {
                                    XposedHelpers.getBooleanField(page, "T")
                                }.getOrNull()
                                musicController.updateMusicAppearanceFlags(expanded = null, transparencyDark = isDark)
                                page.post { musicController.sync(requestWallpaperIfMissing = false) }
                            }
                        }
                    },
                )
            }.onFailure { logError("FaceWidgetMusicPage.H(page,q)", it) }
        }

        // public final void onConfigurationChanged(Configuration)
        runCatching {
            XposedHelpers.findAndHookMethod(
                musicPageClass,
                "onConfigurationChanged",
                Configuration::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val page = param.thisObject as? FrameLayout ?: return
                        runOnMain {
                            if (isFullscreenPage(page)) return@runOnMain
                            musicController.sync(requestWallpaperIfMissing = false)
                        }
                    }
                },
            )
        }.onFailure { logError("FaceWidgetMusicPage.onConfigurationChanged", it) }
    }

    private fun hookShownObserver(
        observerClass: Class<*>,
        musicController: MusicBackdropController,
        runOnMain: (() -> Unit) -> Unit,
        onRebindMusicFromContainer: (ViewGroup) -> Unit,
    ) {
        // Constructor attaches initial FaceWidgetMusicPage into keyguard_music_container (c)
        runCatching {
            XposedBridge.hookAllConstructors(
                observerClass,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val observer = param.thisObject ?: return
                        val container = runCatching {
                            XposedHelpers.getObjectField(observer, "c") as? ViewGroup
                        }.getOrNull() ?: return
                        runOnMain {
                            musicController.updateMusicContainerVisible(container.visibility == View.VISIBLE)
                            onRebindMusicFromContainer(container)
                        }
                    }
                },
            )
        }.onFailure { logError("pages.music.p.<init>", it) }

        // public final void t(Object) -> receives pages.music.y (a=shown, b=reattach, c=hideNow)
        runCatching {
            XposedHelpers.findAndHookMethod(
                observerClass,
                "t",
                Any::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val data = param.args.firstOrNull() ?: return
                        val shown = runCatching { XposedHelpers.getBooleanField(data, "a") }.getOrNull() ?: true
                        val reattach = runCatching { XposedHelpers.getBooleanField(data, "b") }.getOrNull() == true
                        val hideNow = runCatching { XposedHelpers.getBooleanField(data, "c") }.getOrNull() == true
                        if (reattach || (!shown && hideNow)) {
                            runOnMain { musicController.hideAndRestoreAll() }
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val observer = param.thisObject ?: return
                        val container = runCatching {
                            XposedHelpers.getObjectField(observer, "c") as? ViewGroup
                        }.getOrNull() ?: return
                        val data = param.args.firstOrNull()
                        val shown = data?.let {
                            runCatching { XposedHelpers.getBooleanField(it, "a") }.getOrNull()
                        } ?: (container.visibility == View.VISIBLE)
                        val hideNow = data?.let {
                            runCatching { XposedHelpers.getBooleanField(it, "c") }.getOrNull()
                        } == true
                        runOnMain {
                            if (shown) {
                                musicController.updateMusicContainerVisible(true)
                                onRebindMusicFromContainer(container)
                                // Also sync after p.t()'s 100ms startDelay showing animation begins.
                                container.postDelayed({
                                    onRebindMusicFromContainer(container)
                                    musicController.sync(requestWallpaperIfMissing = false)
                                }, 140L)
                            } else if (hideNow || container.visibility != View.VISIBLE) {
                                musicController.updateMusicContainerVisible(false)
                            } else {
                                // Let animated hide (100ms delay + 300ms fade/scale) finish before restoring.
                                container.postDelayed({
                                    if (container.visibility != View.VISIBLE) {
                                        musicController.updateMusicContainerVisible(false)
                                    }
                                }, 440L)
                            }
                        }
                    }
                },
            )
        }.onFailure { logError("pages.music.p.t(Object)", it) }
    }

    private fun logError(where: String, error: Throwable) {
        XposedBridge.log("$LOG_TAG: Failed at $where: ${error.javaClass.simpleName}: ${error.message}")
    }
}
