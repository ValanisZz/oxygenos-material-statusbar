package ru.valanis.oneplus.statusbar.material.settings


/**
 * Setting keys and defaults, shared by the settings screen (writer) and the hooks (readers).
 * Every key is stored in Settings.Global with the "oxygen_material_" prefix. Never rename a key:
 * users would silently lose the saved value.
 */
object ModulePreferences {

    const val PREF_FILE = "module_settings"

    const val KEY_ENABLE_MODULE = "enable_module"
    const val KEY_ENABLE_STATUS_BAR = "enable_status_bar"
    /** Shade master switch ("Enable injection"): off = both shade options below do nothing. */
    const val KEY_ENABLE_SHADE = "enable_shade"
    /** Replace the shade icons with colored app icons. Works only with [KEY_ENABLE_SHADE] on. */
    const val KEY_SHADE_COLORED_ICONS = "shade_colored_icons"
    const val KEY_ENABLE_AOD = "enable_aod"
    const val KEY_ENABLE_NOTIFICATION_CATEGORY_ICONS = "enable_notification_category_icons"
    const val KEY_ENABLE_CUSTOM_ICONS = "enable_custom_icons"

    /** Int, percent: size of the icons in the notification shade, colored or stock. */
    const val KEY_SHADE_ICON_SIZE = "shade_icon_size"

    /** The slider's stops. 100 is the size the system itself gives the icon ("Standard"). */
    val SHADE_ICON_SIZES: List<Int> = (50..130 step 5).toList()
    const val DEFAULT_SHADE_ICON_SIZE = 100

    /** The stop nearest to a stored [value], which may come from adb or another version. */
    fun nearestShadeIconSize(value: Int): Int =
        SHADE_ICON_SIZES.minByOrNull { kotlin.math.abs(it - value) } ?: DEFAULT_SHADE_ICON_SIZE

    const val DEFAULT_ENABLE_MODULE = true
    const val DEFAULT_ENABLE_STATUS_BAR = true
    const val DEFAULT_ENABLE_SHADE = true
    // On: until this key existed, KEY_ENABLE_SHADE alone meant colored icons
    const val DEFAULT_SHADE_COLORED_ICONS = true
    const val DEFAULT_ENABLE_AOD = true
    const val DEFAULT_ENABLE_NOTIFICATION_CATEGORY_ICONS = false
    const val DEFAULT_ENABLE_CUSTOM_ICONS = true
    const val DEFAULT_ENABLE_CUSTOM_ICON = true

    /** Per-app and per-category switches on the custom icons screens (default on). */
    fun customIconAppKey(pkg: String): String = "custom_icon_app_${safeKey(pkg)}"
    fun customIconChannelKey(pkg: String, channelId: String): String =
        "custom_icon_ch_${safeKey(pkg)}/${safeKey(channelId)}"

    // Keys end up as XML attributes and Settings.Global names
    private fun safeKey(s: String): String = s.replace(Regex("[^A-Za-z0-9._-]"), "_")

}