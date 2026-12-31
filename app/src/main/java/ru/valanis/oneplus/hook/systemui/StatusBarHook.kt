package ru.valanis.oneplus.hook.systemui

import android.annotation.SuppressLint
import android.app.Notification
import android.content.Context
import android.graphics.drawable.Icon
import android.service.notification.StatusBarNotification
import ru.valanis.oneplus.hook.xposed.XC_MethodHook
import ru.valanis.oneplus.hook.xposed.XposedBridge
import ru.valanis.oneplus.hook.xposed.XposedHelpers
import ru.valanis.oneplus.hook.xposed.LoadPackageParam
import ru.valanis.oneplus.hook.core.ChannelIconStore
import ru.valanis.oneplus.hook.core.IconUtils
import ru.valanis.oneplus.hook.core.IconUtils.toBitmap
import ru.valanis.oneplus.hook.core.PreferenceUtils

/**
 * Status bar icons, all versions: shows the app's own monochrome small icon instead of the
 * colored app icon the OS puts there.
 *
 * The saved original (see [savedSmallIcon]) wins over the notification's current small icon,
 * because the OS may have replaced the latter. A colored icon is converted to a white mask:
 * the status bar only uses the alpha channel, so it would otherwise turn into a solid blob.
 */
@SuppressLint("PrivateApi")
object StatusBarHook {

    private const val TAG = "OxygenOSMaterialIcons"

    @Volatile
    private var appContext: Context? = null

    // Descriptors returned for the status bar (second argument false). ColorOS 17.0.2+ caches one
    // descriptor per notification and returns that same object for both arguments: the shade
    // branch must not overwrite it, or the status bar shows the colored app icon.
    private val statusBarDescriptors =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<Any, Boolean>())

    // Status bar icon -> its loaded drawable, by identity: our replacement icons are cached
    // objects, so the same Icon comes back for every update of the notification
    private val sbDrawables =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<Icon, android.graphics.drawable.Drawable.ConstantState>())

    // Set by OplusNotificationFixHelper.fixSmallIcon when it swaps in the app icon. Our framework
    // hook normally prevents that; this covers a build where the hook does not take effect.
    private const val EXTRA_OPLUS_SMALL_ICON = "oplus_small_icon"

    /** The app's own small icon, as saved before the OS replaced it, or null if nothing was saved. */
    @Suppress("DEPRECATION")
    fun savedSmallIcon(notification: Notification): Icon? = try {
        val extras = notification.extras
        extras?.getParcelable(IconUtils.EXTRAS_ORIGINAL_ICON) as? Icon
            ?: extras?.getParcelable(EXTRA_OPLUS_SMALL_ICON) as? Icon
    } catch (_: Throwable) { null }

    /**
     * IconManager.getIconDescriptor(entry, allowConversationGroup) builds the StatusBarIcon.
     * Argument false = the icon for the status bar, true = the one for the shade / shelf: they
     * need different icons, so the argument must always be checked. On 17.0.2+ both calls can
     * return one shared object, see [statusBarDescriptors].
     */
    fun hook(lpparam: LoadPackageParam) {
        val iconManagerClass = XposedHelpers.findClass(
            "com.android.systemui.statusbar.notification.icon.IconManager",
            lpparam.classLoader
        )
        val notificationEntryClass = XposedHelpers.findClass(
            "com.android.systemui.statusbar.notification.collection.NotificationEntry",
            lpparam.classLoader
        )
        val statusBarIconClass = XposedHelpers.findClass(
            "com.android.internal.statusbar.StatusBarIcon",
            lpparam.classLoader
        )
        // Resolved once: this hook runs for every icon update of every notification
        val getSbn = notificationEntryClass.getDeclaredMethod("getSbn").apply { isAccessible = true }
        val iconField = XposedHelpers.findField(statusBarIconClass, "icon")
        XposedHelpers.findAndHookMethod(
            iconManagerClass,
            "getIconDescriptor",
            notificationEntryClass,
            Boolean::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val result = param.result ?: return
                    val allowConversationGroup = param.args.getOrNull(1) as? Boolean ?: false
                    if (!allowConversationGroup) statusBarDescriptors[result] = true
                    else if (statusBarDescriptors.containsKey(result)) return
                    if (!allowConversationGroup && !PreferenceUtils.isStatusBarEnabled()) return
                    if (allowConversationGroup && !PreferenceUtils.isShadeColoredIconsEnabled() &&
                        !PreferenceUtils.isNotificationCategoryIconsEnabled()
                    ) return
                    try {
                        val context = appContext ?: run {
                            val iconBuilder = XposedHelpers.getObjectField(param.thisObject, "iconBuilder") ?: return
                            (XposedHelpers.getObjectField(iconBuilder, "context") as? Context ?: return)
                                .also { appContext = it }
                        }
                        // App updates change what a resource id points at: watch for them
                        ShadeHook.ensureIconThemeReceiver(context)
                        val sbn = getSbn.invoke(param.args[0]) as? StatusBarNotification ?: return
                        val pkgName = sbn.packageName ?: return
                        val notification = AodHook.noteNotification(sbn) ?: return

                        if (!allowConversationGroup) {
                            handleStatusBarIcon(result, iconField, pkgName, notification, context)
                            if (PreferenceUtils.isDebugLog()) {
                                @Suppress("DEPRECATION")
                                val saved = notification.extras?.getParcelable(IconUtils.EXTRAS_ORIGINAL_ICON) as? Icon
                                XposedBridge.log(
                                    "$TAG statusbar key=${sbn.key} group=${sbn.groupKey} " +
                                        "summary=${(notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0} " +
                                        "post=${sbn.postTime} channel=${notification.channelId} " +
                                        "small=${notification.smallIcon} saved=$saved legacyRes=${notification.icon} " +
                                        "shown=${iconField.get(result)}"
                                )
                            }
                        } else {
                            handleShadeIcon(result, iconField, pkgName, notification, context)
                        }
                    } catch (t: Throwable) {
                        XposedBridge.log("$TAG SystemUI: ${t.message}")
                    }
                }
            }
        )
    }

    /**
     * Puts the status bar icon into the descriptor. Order: the user's category icon, the
     * module's own icon for a system app, the app's saved small icon, the current small icon.
     *
     * The result is cached by the icon's content (resource id, uri or pixels), not by package:
     * one app may use several small icons (Teams chat / missed call). The same Icon object must
     * come back for repeated updates - [sbDrawables] is keyed by its identity.
     */
    private fun handleStatusBarIcon(
        result: Any,
        iconField: java.lang.reflect.Field,
        pkgName: String,
        notification: Notification,
        context: Context
    ) {
        val channelId = try { notification.channelId } catch (_: Throwable) { null } ?: ""
        val channelOverride = if (channelId.isNotEmpty())
            IconUtils.channelOverrideIcon(pkgName, channelId, context) else null
        // The app's own icon as the framework hook saved it at post time
        val saved = savedSmallIcon(notification)
        val smallIcon = channelOverride
            ?: IconUtils.customSmallIcon(pkgName, notification, context)
            ?: saved ?: notification.smallIcon ?: return
        val iconKey = IconUtils.getIconCacheKey(smallIcon, pkgName) ?: "bmp_${pkgName}_$channelId"
        val cacheKey = "sb_$iconKey"

        IconUtils.descriptorCache[cacheKey]?.let { cached ->
            iconField.set(result, cached)
            return
        }

        // Channel override icons are user-provided bitmaps — use as-is, no processing
        if (channelOverride != null) {
            IconUtils.evictIfNeeded(IconUtils.descriptorCache, IconUtils.MAX_DESCRIPTOR_CACHE)
            IconUtils.descriptorCache[cacheKey] = channelOverride
            iconField.set(result, channelOverride)
            return
        }

        var finalIcon: Icon = smallIcon
        val iconType = try { smallIcon.type } catch (_: Throwable) { -1 }

        if (iconType == Icon.TYPE_RESOURCE) {
            val pkgContext = try { context.createPackageContext(pkgName, 0) } catch (_: Throwable) { context }
            val themedD = try { smallIcon.loadDrawable(pkgContext) } catch (_: Throwable) { null }

            if (themedD != null && IconUtils.isColoredIcon(themedD.toBitmap())) {
                val rawD = IconUtils.loadIconWithoutTheme(smallIcon, pkgName, context)
                if (rawD == null || IconUtils.isColoredIcon(rawD.toBitmap())) {
                    val d = rawD ?: themedD
                    val mono = IconUtils.getCachedMonochrome(smallIcon, pkgName, d)
                    finalIcon = Icon.createWithBitmap(mono.toBitmap())
                }
            }
        } else {
            // The legacy resource id is only a way to recover the app's icon when the OS has
            // replaced the small icon and nothing was saved. With a saved icon it must not be
            // used: Notification.Builder never clears it, so it can name a previous icon
            // (missed call) while the current one (chat) is a bitmap.
            @Suppress("DEPRECATION")
            val resId = if (saved == null) notification.icon else 0
            if (resId != 0) {
                try {
                    finalIcon = Icon.createWithResource(pkgName, resId)
                } catch (_: Throwable) {
                    val pkgContext = try { context.createPackageContext(pkgName, 0) } catch (_: Throwable) { context }
                    val d = smallIcon.loadDrawable(pkgContext)
                    if (d != null) {
                        val mono = IconUtils.getCachedMonochrome(smallIcon, pkgName, d)
                        finalIcon = Icon.createWithBitmap(mono.toBitmap())
                    }
                }
            } else {
                val pkgContext = try { context.createPackageContext(pkgName, 0) } catch (_: Throwable) { context }
                val d = smallIcon.loadDrawable(pkgContext)
                if (d != null) {
                    finalIcon = Icon.createWithBitmap(IconUtils.getCachedMonochrome(smallIcon, pkgName, d).toBitmap())
                }
            }
        }

        IconUtils.evictIfNeeded(IconUtils.descriptorCache, IconUtils.MAX_DESCRIPTOR_CACHE)
        IconUtils.descriptorCache[cacheKey] = finalIcon
        iconField.set(result, finalIcon)
    }

    /**
     * ColorOS 17.0.2+: the status bar icon view gets its drawable from SharedIconManager, which
     * caches it under the notification's own small icon (resource or uri), not under the icon in
     * the descriptor. That shows the stock icon, or the icon of another notification sharing that
     * small icon. With the status bar option on, answer with the descriptor's icon itself.
     */
    fun hookSharedStatusBarIcon(managerClass: Class<*>) {
        val statusBarIconClass = XposedHelpers.findClass(
            "com.android.internal.statusbar.StatusBarIcon", managerClass.classLoader
        )
        val iconField = XposedHelpers.findField(statusBarIconClass, "icon")
        val hooked = XposedBridge.hookAllMethods(managerClass, "getSharedStatusBarIcon", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                try {
                    if (!PreferenceUtils.isStatusBarEnabled()) return
                    val descriptor = param.args.getOrNull(1) ?: return
                    val icon = iconField.get(descriptor) as? Icon ?: return
                    val context = XposedHelpers.getObjectField(param.thisObject, "context") as? Context ?: return
                    sbDrawables[icon]?.let { param.result = it.newDrawable().mutate(); return }
                    val d = icon.loadDrawable(context) ?: return
                    d.constantState?.let { sbDrawables[icon] = it }
                    // A suspend function may return its value right away instead of suspending
                    param.result = d.mutate()
                } catch (_: Throwable) {}
            }
        })
        if (hooked.isEmpty()) throw NoSuchMethodError("getSharedStatusBarIcon")
    }

    /** The shade / shelf descriptor: category icon or app icon. Header icons are [ShadeHook]'s. */
    private fun handleShadeIcon(
        result: Any,
        iconField: java.lang.reflect.Field,
        pkgName: String,
        notification: Notification,
        context: Context
    ) {
        val channelId = try { notification.channelId } catch (_: Throwable) { null } ?: ""
        // Colored icons off: only per-category icons are applied
        if (!PreferenceUtils.isShadeColoredIconsEnabled() &&
            (channelId.isEmpty() || ChannelIconStore.getPath(pkgName, channelId) == null)
        ) return
        val shadeCacheKey = if (channelId.isNotEmpty()) "shade_${pkgName}_$channelId" else "shade_$pkgName"
        IconUtils.descriptorCache[shadeCacheKey]?.let { cached ->
            iconField.set(result, cached)
            return
        }
        val override = IconUtils.channelOverrideIcon(pkgName, channelId, context)
        val finalIcon = if (override != null) {
            override
        } else {
            val appIcon = ShadeHook.getCachedAppIcon(pkgName, context)
            Icon.createWithBitmap(appIcon.toBitmap())
        }
        IconUtils.evictIfNeeded(IconUtils.descriptorCache, IconUtils.MAX_DESCRIPTOR_CACHE)
        IconUtils.descriptorCache[shadeCacheKey] = finalIcon
        iconField.set(result, finalIcon)
    }
}
