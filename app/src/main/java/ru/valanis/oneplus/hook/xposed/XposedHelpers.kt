package ru.valanis.oneplus.hook.xposed

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * Reflection helpers for the hook code. Lookups are cached: they run on hot SystemUI paths.
 * Methods are matched against the runtime argument types, picking the most specific overload
 * declared on the class or (non-private) on its superclasses.
 */
object XposedHelpers {

    private data class Key(val clazz: Class<*>, val name: String, val types: List<Class<*>?>)

    private val fieldCache = ConcurrentHashMap<Pair<Class<*>, String>, Field>()
    private val methodCache = ConcurrentHashMap<Key, Method>()
    private val ctorCache = ConcurrentHashMap<Key, Constructor<*>>()

    private val boxed: Map<Class<*>, Class<*>> = mapOf(
        java.lang.Boolean.TYPE to java.lang.Boolean::class.java,
        java.lang.Byte.TYPE to java.lang.Byte::class.java,
        java.lang.Character.TYPE to java.lang.Character::class.java,
        java.lang.Short.TYPE to java.lang.Short::class.java,
        java.lang.Integer.TYPE to java.lang.Integer::class.java,
        java.lang.Long.TYPE to java.lang.Long::class.java,
        java.lang.Float.TYPE to java.lang.Float::class.java,
        java.lang.Double.TYPE to java.lang.Double::class.java,
    )
    private val unboxed: Map<Class<*>, Class<*>> = boxed.entries.associate { (k, v) -> v to k }

    // JLS 5.1.2 widening primitive conversions
    private val widening: Map<Class<*>, Set<Class<*>>> = mapOf(
        java.lang.Byte.TYPE to setOf(java.lang.Short.TYPE, java.lang.Integer.TYPE, java.lang.Long.TYPE, java.lang.Float.TYPE, java.lang.Double.TYPE),
        java.lang.Short.TYPE to setOf(java.lang.Integer.TYPE, java.lang.Long.TYPE, java.lang.Float.TYPE, java.lang.Double.TYPE),
        java.lang.Character.TYPE to setOf(java.lang.Integer.TYPE, java.lang.Long.TYPE, java.lang.Float.TYPE, java.lang.Double.TYPE),
        java.lang.Integer.TYPE to setOf(java.lang.Long.TYPE, java.lang.Float.TYPE, java.lang.Double.TYPE),
        java.lang.Long.TYPE to setOf(java.lang.Float.TYPE, java.lang.Double.TYPE),
        java.lang.Float.TYPE to setOf(java.lang.Double.TYPE),
    )

    // ── Classes ───────────────────────────────────────────────────────────────

    fun findClass(className: String, classLoader: ClassLoader?): Class<*> =
        Class.forName(className, false, classLoader ?: XposedHelpers::class.java.classLoader)

    fun findClassIfExists(className: String, classLoader: ClassLoader?): Class<*>? =
        try { findClass(className, classLoader) } catch (_: Throwable) { null }

    // ── Fields ────────────────────────────────────────────────────────────────

    fun findField(clazz: Class<*>, fieldName: String): Field =
        fieldCache.getOrPut(clazz to fieldName) {
            var c: Class<*>? = clazz
            while (c != null) {
                try {
                    return@getOrPut c.getDeclaredField(fieldName).apply { isAccessible = true }
                } catch (_: NoSuchFieldException) {}
                c = c.superclass
            }
            throw NoSuchFieldError("${clazz.name}#$fieldName")
        }

    fun getObjectField(obj: Any?, fieldName: String): Any? = findField(obj!!.javaClass, fieldName).get(obj)

    fun setObjectField(obj: Any?, fieldName: String, value: Any?) = findField(obj!!.javaClass, fieldName).set(obj, value)

    fun getIntField(obj: Any?, fieldName: String): Int = findField(obj!!.javaClass, fieldName).getInt(obj)

    fun getStaticIntField(clazz: Class<*>, fieldName: String): Int = findField(clazz, fieldName).getInt(null)

    // ── Methods and constructors ─────────────────────────────────────────────

    fun callMethod(obj: Any?, methodName: String, vararg args: Any?): Any? =
        invoke(findMethodBestMatch(obj!!.javaClass, methodName, args), obj, args)

    fun callStaticMethod(clazz: Class<*>, methodName: String, vararg args: Any?): Any? =
        invoke(findMethodBestMatch(clazz, methodName, args), null, args)

    fun newInstance(clazz: Class<*>, vararg args: Any?): Any {
        val key = Key(clazz, "<init>", args.map { it?.javaClass })
        val ctor = ctorCache.getOrPut(key) {
            bestMatch(clazz.declaredConstructors.asList(), key.types)
                ?.apply { isAccessible = true }
                ?: throw NoSuchMethodError("${clazz.name}#<init>${key.types}")
        }
        try {
            return ctor.newInstance(*args)
        } catch (e: InvocationTargetException) {
            throw e.cause ?: e
        }
    }

    /**
     * Hooks the method declared on [clazz] itself. [parameterTypesAndCallback] lists the
     * parameter types (Class or class name) and ends with the [XC_MethodHook].
     */
    fun findAndHookMethod(
        clazz: Class<*>,
        methodName: String,
        vararg parameterTypesAndCallback: Any?,
    ): XposedInterface.HookHandle {
        val callback = parameterTypesAndCallback.lastOrNull() as? XC_MethodHook
            ?: throw IllegalArgumentException("no callback defined")
        val types = parameterTypesAndCallback.dropLast(1).map { type ->
            when (type) {
                is Class<*> -> type
                is String -> findClass(type, clazz.classLoader)
                else -> throw IllegalArgumentException("parameter type must be Class or String: $type")
            }
        }
        val method = clazz.getDeclaredMethod(methodName, *types.toTypedArray())
        return XposedBridge.hookMethod(method, callback)
    }

    fun findAndHookMethod(
        className: String,
        classLoader: ClassLoader?,
        methodName: String,
        vararg parameterTypesAndCallback: Any?,
    ): XposedInterface.HookHandle =
        findAndHookMethod(findClass(className, classLoader), methodName, *parameterTypesAndCallback)

    private fun invoke(method: Method, receiver: Any?, args: Array<out Any?>): Any? {
        try {
            return method.invoke(receiver, *args)
        } catch (e: InvocationTargetException) {
            throw e.cause ?: e
        }
    }

    private fun findMethodBestMatch(clazz: Class<*>, methodName: String, args: Array<out Any?>): Method {
        val key = Key(clazz, methodName, args.map { it?.javaClass })
        return methodCache.getOrPut(key) {
            val candidates = ArrayList<Method>()
            var c: Class<*>? = clazz
            var first = true
            while (c != null) {
                for (m in c.declaredMethods) {
                    // private methods of superclasses are not callable on the subclass
                    if (m.name == methodName && (first || !Modifier.isPrivate(m.modifiers))) candidates.add(m)
                }
                first = false
                c = c.superclass
            }
            bestMatch(candidates, key.types)?.apply { isAccessible = true }
                ?: throw NoSuchMethodError("${clazz.name}#$methodName${key.types}")
        }
    }

    /** The applicable candidate with the most specific parameters; the first found wins a tie. */
    private fun <T : Executable> bestMatch(candidates: List<T>, argTypes: List<Class<*>?>): T? {
        var best: T? = null
        var bestCost = Int.MAX_VALUE
        for (candidate in candidates) {
            val params = candidate.parameterTypes
            if (params.size != argTypes.size) continue
            var cost = 0
            for (i in params.indices) {
                val c = cost(argTypes[i], params[i])
                if (c < 0) { cost = -1; break }
                cost += c
            }
            if (cost >= 0 && cost < bestCost) {
                best = candidate
                bestCost = cost
            }
        }
        return best
    }

    /** How far [arg] is from [param]: 0 for the same type, -1 when not assignable. */
    private fun cost(arg: Class<*>?, param: Class<*>): Int {
        if (arg == null) return if (param.isPrimitive) -1 else 0
        if (param.isPrimitive) {
            val prim = unboxed[arg] ?: return -1
            return when {
                prim == param -> 0
                widening[prim]?.contains(param) == true -> 1
                else -> -1
            }
        }
        if (!param.isAssignableFrom(arg)) return -1
        if (param == arg) return 0
        if (param.isInterface) return 50
        var depth = 0
        var c: Class<*>? = arg
        while (c != null && c != param) { depth++; c = c.superclass }
        return depth
    }
}
