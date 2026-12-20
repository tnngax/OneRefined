package com.example.hook

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import com.example.data.ModuleActivationBridge
import com.example.data.PrefsContract
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LibXposed API 101 module entry point referenced by META-INF/xposed/java_init.list.
 *
 * On One UI 6.1, SecKeyguardStatusView, FaceWidgetViewModel, FaceWidgetPage*, ComplicationContainer,
 * and complication/d reside in com.samsung.android.app.clockpack and are loaded dynamically into
 * com.android.systemui's process, while KeyguardImageWallpaper, SecQpBlurController, BlurUtils, and
 * CapturedBlurContainer live directly in com.android.systemui.
 */
class LockBlurEntry : XposedModule() {

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        runCatching {
            XposedRuntime.attach(this)
        }
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        runCatching {
            XposedRuntime.attach(this)
            val pkg = param.packageName
            val processName = runCatching { param.applicationInfo.processName }.getOrNull() ?: pkg
            handlePackage(
                pkg = pkg,
                processName = processName,
                classLoader = param.classLoader,
            )
        }.onFailure {
            XposedBridge.log("LockBlur: onPackageReady failed: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private fun handlePackage(
        pkg: String,
        processName: String,
        classLoader: ClassLoader,
    ) {
        if (pkg == PrefsContract.MODULE_PACKAGE_NAME) {
            hookSelfActivation(classLoader)
            return
        }
        if (pkg == PrefsContract.HOME_PACKAGE) {
            runCatching {
                val prefs = XSharedPreferences(
                    PrefsContract.MODULE_PACKAGE_NAME,
                    PrefsContract.PREFS_NAME,
                )
                HomeScreenBlurHook.initPrefs(prefs)
            }.onFailure {
                XposedBridge.log("LockBlurHome: Unable to initialize remote preferences: ${it.message}")
            }
            HomeScreenBlurHook.tryInstall(classLoader)
            return
        }
        if (pkg != PrefsContract.SYSTEMUI_PACKAGE && pkg != PrefsContract.CLOCKPACK_PACKAGE) {
            return
        }

        if (pkg == PrefsContract.SYSTEMUI_PACKAGE && processName == PrefsContract.SYSTEMUI_PACKAGE) {
            installStatusPingReceiver()
        }

        if (prefsInitialized.compareAndSet(false, true)) {
            runCatching {
                val prefs = XSharedPreferences(
                    PrefsContract.MODULE_PACKAGE_NAME,
                    PrefsContract.PREFS_NAME,
                )
                ClockBlurHook.initPrefs(prefs)
            }.onFailure {
                XposedBridge.log("LockBlur: Unable to initialize remote preferences: ${it.message}")
            }
        }

        // 1. In SystemUI, always install verified SystemUI hooks before checking ClockPack classes.
        if (pkg == PrefsContract.SYSTEMUI_PACKAGE) {
            ClockBlurHook.tryInstallSystemUi(classLoader)
        }

        // 2. Try the package's primary ClassLoader (covers direct clockpack load).
        if (ClockBlurHook.tryInstall(classLoader)) {
            return
        }

        // 3. Inside SystemUI, watch for dynamic loading of com.samsung.android.app.clockpack
        // without hooking ClassLoader.loadClass (which can deadlock/recurse under LibXposed 101).
        if (pkg == PrefsContract.SYSTEMUI_PACKAGE && loaderWatcherInstalled.compareAndSet(false, true)) {
            installPluginClassLoaderWatchers()
        }
    }

    private fun hookSelfActivation(classLoader: ClassLoader) {
        if (!selfHookInstalled.compareAndSet(false, true)) return
        runCatching {
            XposedHelpers.findAndHookMethod(
                ModuleActivationBridge::class.java.name,
                classLoader,
                "isSelfHooked",
                XC_MethodReplacement.returnConstant(true),
            )
        }.onFailure {
            selfHookInstalled.set(false)
            XposedBridge.log("LockBlur: Failed hooking self-activation bridge: ${it.message}")
        }
    }

    private fun installStatusPingReceiver() {
        if (!pingHookInstalled.compareAndSet(false, true)) return
        runCatching {
            AndroidAppHelper.currentApplication()?.let { app ->
                registerStatusPingReceiver(app)
            }
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                Application::class.java,
                "onCreate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val app = param.thisObject as? Application ?: return
                        registerStatusPingReceiver(app)
                    }
                },
            )
        }.onFailure {
            XposedBridge.log("LockBlur: Failed hooking Application.onCreate for status ping: ${it.message}")
        }
    }

    private fun registerStatusPingReceiver(context: Context) {
        if (!pingReceiverRegistered.compareAndSet(false, true)) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != PrefsContract.ACTION_STATUS_PING) return
                if (isOrderedBroadcast) {
                    resultCode = Activity.RESULT_OK
                }
            }
        }
        runCatching {
            val targetContext = context.applicationContext ?: context
            targetContext.registerReceiver(
                receiver,
                IntentFilter(PrefsContract.ACTION_STATUS_PING),
                Context.RECEIVER_EXPORTED,
            )
        }.onFailure {
            pingReceiverRegistered.set(false)
            XposedBridge.log("LockBlur: Failed registering status ping receiver: ${it.message}")
        }
    }

    private fun schedulePluginInstall(loader: ClassLoader?) {
        if (loader == null) return
        mainHandler.post {
            runCatching {
                ClockBlurHook.tryInstall(loader)
            }.onFailure {
                XposedBridge.log("LockBlur: Deferred plugin install failed: ${it.message}")
            }
        }
    }

    private fun installPluginClassLoaderWatchers() {
        val dexLoaderNames = listOf(
            "dalvik.system.PathClassLoader",
            "dalvik.system.DelegateLastClassLoader",
        )
        dexLoaderNames.forEach { loaderClassName ->
            runCatching {
                val loaderClass = Class.forName(loaderClassName)
                XposedBridge.hookAllConstructors(
                    loaderClass,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (inWatcher.get() == true) return
                            val dexPath = param.args.firstOrNull() as? String ?: return
                            if (!isClockPackPluginPath(dexPath)) return
                            val loader = param.thisObject as? ClassLoader ?: return
                            inWatcher.set(true)
                            try {
                                schedulePluginInstall(loader)
                            } finally {
                                inWatcher.set(false)
                            }
                        }
                    },
                )
            }.onFailure {
                XposedBridge.log("LockBlur: Failed hooking $loaderClassName: ${it.message}")
            }
        }

        // Also catch ClockPack when loaded via Context.createPackageContext / createPackageContextAsUser
        // without touching the hot global ClassLoader.loadClass path.
        runCatching {
            val contextImplClass = Class.forName("android.app.ContextImpl")
            XposedHelpers.findAndHookMethod(
                contextImplClass,
                "createPackageContextAsUser",
                String::class.java,
                Int::class.javaPrimitiveType,
                android.os.UserHandle::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (inWatcher.get() == true) return
                        val pkgName = param.args.firstOrNull() as? String ?: return
                        if (pkgName != PrefsContract.CLOCKPACK_PACKAGE) return
                        val ctx = param.result as? Context ?: return
                        inWatcher.set(true)
                        try {
                            schedulePluginInstall(ctx.classLoader)
                        } finally {
                            inWatcher.set(false)
                        }
                    }
                },
            )
        }.onFailure {
            XposedBridge.log("LockBlur: Failed hooking ContextImpl.createPackageContextAsUser: ${it.message}")
        }
    }

    private fun isClockPackPluginPath(dexPath: String): Boolean {
        return dexPath.contains("clockpack", ignoreCase = true) ||
            dexPath.contains("ClockPack", ignoreCase = false) ||
            dexPath.contains("aodservice", ignoreCase = true) ||
            dexPath.contains("facewidget", ignoreCase = true)
    }

    companion object {
        private val mainHandler = Handler(Looper.getMainLooper())
        private val inWatcher = ThreadLocal.withInitial { false }
        private val selfHookInstalled = AtomicBoolean(false)
        private val pingHookInstalled = AtomicBoolean(false)
        private val pingReceiverRegistered = AtomicBoolean(false)
        private val prefsInitialized = AtomicBoolean(false)
        private val loaderWatcherInstalled = AtomicBoolean(false)
    }
}
