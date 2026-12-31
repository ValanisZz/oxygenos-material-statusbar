package ru.valanis.oneplus.hook

import android.annotation.SuppressLint
import android.os.Build
import android.os.Process
import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import ru.valanis.oneplus.hook.xposed.XposedBridge
import ru.valanis.oneplus.hook.xposed.XposedHelpers
import ru.valanis.oneplus.hook.xposed.LoadPackageParam
import ru.valanis.oneplus.hook.core.ChannelIconStore
import ru.valanis.oneplus.hook.core.PreferenceUtils
import ru.valanis.oneplus.hook.framework.FrameworkHook
import ru.valanis.oneplus.hook.settings.SettingsHook
import ru.valanis.oneplus.hook.systemui.AodHook
import ru.valanis.oneplus.hook.systemui.ShadeHook
import ru.valanis.oneplus.hook.systemui.ShadeHookCos17
import ru.valanis.oneplus.hook.systemui.StatusBarHook
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Collects the outcome of every hook installation and writes one summary line per process
 * to the LSPosed log. Each hook is installed on its own: a class or method missing on one
 * OS version (OxygenOS / ColorOS 16 vs 17) costs that hook only, and the line names it.
 */
object HookStatus {

    private val lines = ConcurrentLinkedQueue<String>()

    fun run(name: String, block: () -> Unit) {
        try {
            block()
            lines.add("+$name")
        } catch (t: Throwable) {
            lines.add("-$name [${t.javaClass.simpleName}: ${t.message}]")
        }
    }

    fun flush(process: String) {
        val all = generateSequence { lines.poll() }.toList()
        if (all.isEmpty()) return
        XposedBridge.log(
            "OxygenOSMaterialIcons hooks[$process] sdk=${Build.VERSION.SDK_INT} " +
                "build=${Build.DISPLAY}: failed=${all.count { it.startsWith("-") }}/${all.size} " +
                all.sortedBy { it.startsWith("+") }.joinToString(", ")
        )
    }
}

/**
 * OxygenOS Material Icons — LSPosed module entry point.
 *
 * Replaces OxygenOS notification icons with standard Material-style icons:
 *   - Status bar: original monochrome small icons (auto-tinted white/dark).
 *   - Notification shade: colored app icons.
 *   - AOD (Always-on Display): monochrome small icons (white silhouettes).
 *
 * Delegates to:
 *   - [FrameworkHook]: blocks OplusNotificationFixHelper.fixSmallIcon.
 *   - [StatusBarHook]: hooks IconManager.getIconDescriptor for status bar and shade.
 *   - [ShadeHook]: forces colored app icons on notification headers.
 *   - [AodHook]: hooks for SystemUI-side AOD + VariUIEngine + com.oplus.aod process.
 *   - [SettingsHook]: injects module entry and settings screen into system Settings.
 *
 * Rules that keep it working (each was a bug once):
 *   - Install every hook exactly once per class loader ([installOnce]).
 *   - A hook callback must never throw and must leave the stock result alone when in doubt.
 *   - Nothing slow (files, su, IPC to a not yet running process) on the SystemUI main thread:
 *     settings and the category-icon map are read by background executors.
 *   - Status bar, shade and AOD caches are separate: refreshing one must not disturb another.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
class MainHook : XposedModule() {

    companion object {
        private const val TAG = "OxygenOSMaterialIcons"
        private val warmedUp = AtomicBoolean(false)
        private val repeatLogged = AtomicBoolean(false)
    }

    // Class loader -> packages whose hooks are already installed on it, see [installOnce]
    private val installed = WeakHashMap<ClassLoader, MutableSet<String>>()

    /**
     * True the first time [packageName] is seen with [classLoader], false on every repeat.
     *
     * Why: the modern API calls [onPackageReady] each time a LoadedApk (re)creates its class
     * loader - split APKs, and theme / wallpaper / overlay changes - not once per process as the
     * legacy handleLoadPackage did. Without this guard every such event stacks one more copy of
     * all hooks on the same methods (17.1 had no guard, see [FrameworkHook] for what that breaks).
     *
     * The class loader is part of the key on purpose: another loader means other classes, and
     * those do need their own hooks.
     */
    private fun installOnce(packageName: String, classLoader: ClassLoader): Boolean =
        synchronized(installed) { installed.getOrPut(classLoader) { HashSet() }.add(packageName) }

    /** Runs first in every scoped process, before any package is known (replaces initZygote). */
    override fun onModuleLoaded(param: ModuleLoadedParam) {
        // Must stay first: every hook and log call goes through the attached module
        XposedBridge.attach(this)
        // The only hook every scoped process needs. Everything else is installed per
        // package in handlePackage, so e.g. system_server doesn't pay for SystemUI hooks.
        try { AodHook.hookDisableRamlessFeature() } catch (t: Throwable) {
            XposedBridge.log("$TAG onModuleLoaded/ramless: ${t.message}")
        }
    }

    /** The only entry point for system_server. [param] carries the services.jar class loader. */
    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        if (!installOnce("android", param.classLoader)) return
        handlePackage(LoadPackageParam("android", param.classLoader))
    }

    /**
     * Entry point for app processes. May be called many times for one package: [installOnce].
     *
     * "android" is ignored here: system_server can report it through this callback IN ADDITION
     * to [onSystemServerStarting], and hooking there twice loses notification updates.
     * It happens whenever the overlays of "android" differ from the ones cached in the process
     * (theme, accent color), possibly during boot, so it depends on the phone's setup. The log
     * line tells whether a given phone is affected.
     *
     * Packages opened only for their resources are ignored too. The legacy API never reported
     * them; this one does, and e.g. system_server would get the hooks meant for SystemUI.
     */
    override fun onPackageReady(param: PackageReadyParam) {
        if (param.packageName == "android") {
            if (repeatLogged.compareAndSet(false, true)) {
                XposedBridge.log("$TAG: repeated load of \"android\" ignored")
            }
            return
        }
        if (!param.isFirstPackage && isResourceOnly(param.classLoader)) return
        if (!installOnce(param.packageName, param.classLoader)) return
        handlePackage(LoadPackageParam(param.packageName, param.classLoader))
    }

    /** True for the class loader of a package opened without its code: it has an empty dex path. */
    private fun isResourceOnly(classLoader: ClassLoader): Boolean =
        classLoader.toString().contains("DexPathList[[],")

    /**
     * Loads the settings and the channel-icon map before the first notification needs them:
     * both are read asynchronously, and an icon resolved before they arrive would be drawn
     * with defaults first and swapped later.
     */
    private fun warmUp() {
        if (!warmedUp.compareAndSet(false, true)) return
        Thread {
            try {
                // No application Context exists yet when the hooks are installed
                var i = 0
                while (PreferenceUtils.systemResolver() == null && i++ < 100) Thread.sleep(100)
                PreferenceUtils.warmUp()
                i = 0
                while (!PreferenceUtils.isLoaded() && i++ < 50) Thread.sleep(100)
                if (PreferenceUtils.isNotificationCategoryIconsEnabled()) ChannelIconStore.reload()
            } catch (_: Throwable) {}
        }.apply {
            name = "OxygenMaterialWarmUp"
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }.start()
    }

    /**
     * Installs the hooks of one package. Each hook runs in its own [HookStatus.run], so a class
     * or method missing on one firmware never prevents the others from being installed.
     *
     * Version split: hooks shared by 16 and 17 come first; 17-only ones are gated by SDK level
     * or by the presence of the class they need. Keep it that way - do not "unify" a 17 fix into
     * a shared hook, Android 16 firmwares are not affected by the 17 problems.
     */
    private fun handlePackage(lpparam: LoadPackageParam) {
        when (lpparam.packageName) {
            "android" -> {
                FrameworkHook.hook(lpparam)
                warmUp()
                HookStatus.flush("system_server")
            }
            "com.android.systemui" -> {
                HookStatus.run("StatusBarNotification.getNotification") { AodHook.hookSbnTracking() }
                HookStatus.run("IconManager.getIconDescriptor") { StatusBarHook.hook(lpparam) }
                HookStatus.run("ShadeHook") { ShadeHook.hook(lpparam) }
                // COS 17 only: on 16 the class of that name has other methods and stays untouched
                if (Build.VERSION.SDK_INT >= 37) {
                    HookStatus.run("cos17 row icon provider") { ShadeHookCos17.hook(lpparam) }
                }
                // ColorOS 17.0.2+ only: earlier builds have no such class and are left as they are
                XposedHelpers.findClassIfExists(
                    "com.oplus.systemui.notification.icon.SharedIconManagerImpl", lpparam.classLoader
                )?.let { manager ->
                    HookStatus.run("SharedIconManager.getSharedStatusBarIcon") { StatusBarHook.hookSharedStatusBarIcon(manager) }
                    HookStatus.run("SharedIconManager.getSharedNotificationIcon") { ShadeHookCos17.hookSharedNotificationIcon(manager) }
                }
                AodHook.hookSystemUIAod(lpparam)
                HookStatus.run("engine class loader") { AodHook.hookEngineLoader() }
                warmUp()
                HookStatus.flush("systemui")
            }
            "com.android.settings",
            "com.oplus.notificationmanager",
                -> {
                    if (lpparam.packageName == "com.oplus.notificationmanager") {
                        Log.i(
                            TAG,
                            "handlePackage notificationmanager pid=${Process.myPid()}"
                        )
                    }
                    SettingsHook.hook(lpparam)
                }
            "com.oplus.aod" -> {
                AodHook.hookAodProcess(lpparam)
                HookStatus.run("StatusBarNotification.getNotification") { AodHook.hookSbnTracking() }
                HookStatus.run("engine class loader") { AodHook.hookEngineLoader() }
                // The package can also be loaded into another process (e.g. SystemUI)
                if (AodHook.isAodProcess) AodHook.hookAodProcessFramework()
                warmUp()
                HookStatus.flush("aod")
            }
        }
    }
}
