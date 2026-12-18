package ru.valanis.oneplus.hook.xposed

import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Executable
import java.lang.reflect.Modifier

/** What the hooks need to know about a loaded package (system_server reports "android"). */
class LoadPackageParam(val packageName: String, val classLoader: ClassLoader)

/**
 * Installs hooks and writes the log through the libxposed (modern) API. The hook code keeps
 * the before/after shape of [XC_MethodHook]; each hook is one interceptor on the chain.
 */
object XposedBridge {

    private const val TAG = "OxygenOSMaterialIcons"

    @Volatile
    private var module: XposedModule? = null

    fun attach(module: XposedModule) {
        this.module = module
    }

    fun log(msg: String) {
        val m = module
        if (m != null) m.log(Log.INFO, TAG, msg) else Log.i(TAG, msg)
    }

    fun log(t: Throwable) {
        val m = module
        if (m != null) m.log(Log.ERROR, TAG, t.message ?: t.javaClass.name, t) else Log.e(TAG, "", t)
    }

    fun hookMethod(method: Executable, callback: XC_MethodHook): XposedInterface.HookHandle {
        val m = module ?: throw IllegalStateException("module not attached")
        return m.hook(method).setPriority(callback.priority).intercept { chain -> callback.intercept(chain) }
    }

    fun hookAllMethods(clazz: Class<*>, methodName: String, callback: XC_MethodHook): List<XposedInterface.HookHandle> =
        clazz.declaredMethods
            .filter { it.name == methodName && !Modifier.isAbstract(it.modifiers) }
            .map { hookMethod(it, callback) }

    fun hookAllConstructors(clazz: Class<*>, callback: XC_MethodHook): List<XposedInterface.HookHandle> =
        clazz.declaredConstructors.map { hookMethod(it, callback) }
}
