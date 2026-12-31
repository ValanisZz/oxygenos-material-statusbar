package ru.valanis.oneplus.hook.settings

import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import ru.valanis.oneplus.hook.xposed.XposedBridge
import ru.valanis.oneplus.hook.xposed.XposedHelpers
import java.lang.reflect.Proxy

/**
 * The "Shade icon size" row: title on the left, chosen size on the right, a slider with dots
 * below - the look of the system's own font size setting.
 *
 * How it works: the row is an ordinary preference created by [SettingsScreenBuilder]; when it is
 * bound ([bind], called from [SettingsHook]) the content of its view is replaced. The module's
 * layouts can't be inflated inside Settings, so the content is built in code.
 *
 * The slider is COUISectionSeekBar from the Settings app itself, reached by reflection: it brings
 * the system's colors, animation and haptics on both 16 and 17. If a firmware has no such class,
 * the plain Android slider with tick marks is used.
 */
object IconSizeSlider {

    const val PREF_KEY = "oxygen_material_shade_icon_size_row"

    private const val TAG = "OxygenOSMaterialIcons"
    private const val CONTENT_TAG = "oxygen_material_icon_size_content"
    private const val COUI_SECTION_SEEK_BAR = "com.coui.appcompat.seekbar.COUISectionSeekBar"
    private const val DISABLED_ALPHA = 0.3f
    // View-tag key. setTag throws for framework ids (android.R.id.*): (key ushr 24) must be >= 2
    private const val VIEWS_TAG_KEY = 0x7A9C0DE3

    /** [labels] has one entry per dot. [index] is the current dot, [onChange] gets the new one. */
    class Config(val title: String, val labels: List<String>, var index: Int, val onChange: (Int) -> Unit)

    // The screen is rebuilt on every resume: always the latest one, never captured by a view
    @Volatile
    private var config: Config? = null

    fun configure(value: Config) {
        config = value
    }

    private class Views(val title: TextView, val value: TextView, val bar: View)

    /**
     * Called for every bound preference row; does nothing for rows other than [PREF_KEY].
     * A failure leaves a bare title in the row, so it is always logged.
     */
    fun bind(key: String?, holder: Any, itemView: View, enabled: Boolean) {
        if (key != PREF_KEY) return
        try {
            bindRow(holder, itemView, enabled)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG icon size row failed: $t")
            XposedBridge.log(t)
        }
    }

    private fun bindRow(holder: Any, itemView: View, enabled: Boolean) {
        val cfg = config ?: return
        val root = itemView as? ViewGroup ?: return
        // The row's content is replaced: it must never be reused for another preference
        try { XposedHelpers.callMethod(holder, "setIsRecyclable", false) } catch (_: Throwable) {}

        val content = root.findViewWithTag<View>(CONTENT_TAG) ?: createContent(root, cfg) ?: return
        // The preference shows its own title again on every bind
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            child.visibility = if (child === content) View.VISIBLE else View.GONE
        }
        val views = content.getTag(VIEWS_TAG_KEY) as? Views ?: return
        views.title.text = cfg.title
        views.value.text = cfg.labels[cfg.index]
        views.title.alpha = if (enabled) 1f else DISABLED_ALPHA
        views.value.alpha = if (enabled) 1f else DISABLED_ALPHA
        views.bar.isEnabled = enabled
        XposedHelpers.callMethod(views.bar, "setProgress", cfg.index)
    }

    private fun createContent(root: ViewGroup, cfg: Config): View? {
        val context = root.context
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val bar = createSeekBar(root) ?: return null
        // Range and position first, listener last: setMax reports a progress of its own
        XposedHelpers.callMethod(bar, "setMax", cfg.labels.lastIndex)
        XposedHelpers.callMethod(bar, "setProgress", cfg.index)
        bar.contentDescription = cfg.title

        // Same text style as the neighbouring rows, whatever the theme and font are
        val native = root.findViewById<TextView>(android.R.id.title)
        fun text(scale: Float) = TextView(context).apply {
            if (native != null) {
                setTextSize(TypedValue.COMPLEX_UNIT_PX, native.textSize * scale)
                setTextColor(native.textColors)
                typeface = native.typeface
            }
        }
        val title = text(1f)
        val value = text(0.8f)

        listenForChanges(bar) { index ->
            val current = config ?: return@listenForChanges
            if (index == current.index || index !in current.labels.indices) return@listenForChanges
            current.index = index
            value.text = current.labels[index]
            current.onChange(index)
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(value, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(12) })
        }
        val content = LinearLayout(context).apply {
            tag = CONTENT_TAG
            setTag(VIEWS_TAG_KEY, Views(title, value, bar))
            orientation = LinearLayout.VERTICAL
            // The thumb grows past the slider's bounds while it is dragged
            clipChildren = false
            clipToPadding = false
            setPadding(0, dp(12), 0, dp(8))
            addView(header, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            addView(bar, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) })
        }
        root.addView(content, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        return content
    }

    private fun createSeekBar(root: ViewGroup): View? {
        val context = root.context
        try {
            // The row view comes from the Settings app: its context knows the app's classes
            val cls = XposedHelpers.findClass(COUI_SECTION_SEEK_BAR, context.classLoader)
            return XposedHelpers.newInstance(cls, context) as View
        } catch (t: Throwable) {
            XposedBridge.log("$TAG icon size: no COUISectionSeekBar (${t.message}), using the Android one")
        }
        return try {
            SeekBar(context, null, 0, android.R.style.Widget_Material_SeekBar_Discrete)
        } catch (_: Throwable) { null }
    }

    /**
     * Both sliders have setOnSeekBarChangeListener with one interface parameter, but different
     * interfaces: implement whichever is declared. The progress callback is recognised by its
     * three parameters (slider, progress, fromUser), the other two take only the slider.
     */
    private fun listenForChanges(bar: View, onProgress: (Int) -> Unit) {
        val setter = bar.javaClass.methods.firstOrNull {
            it.name == "setOnSeekBarChangeListener" && it.parameterTypes.singleOrNull()?.isInterface == true
        }
        if (setter == null) {
            XposedBridge.log("$TAG icon size: ${bar.javaClass.name} has no change listener")
            return
        }
        val type = setter.parameterTypes[0]
        val listener = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
            when {
                method.declaringClass == Any::class.java -> when (method.name) {
                    "equals" -> proxy === args?.getOrNull(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    else -> "IconSizeSliderListener"
                }
                args?.size == 3 -> {
                    try { (args[1] as? Int)?.let(onProgress) } catch (t: Throwable) { XposedBridge.log(t) }
                    null
                }
                else -> null
            }
        }
        setter.invoke(bar, listener)
    }
}
