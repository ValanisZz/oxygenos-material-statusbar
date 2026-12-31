@file:Suppress("ClassName")

package ru.valanis.oneplus.hook.xposed

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable

/**
 * Before/after hook run as a libxposed interceptor. [MethodHookParam.result] set in
 * [beforeHookedMethod] skips the original; an exception thrown by a callback is logged and
 * the call goes on as if the callback had not run.
 */
abstract class XC_MethodHook(val priority: Int = XposedInterface.PRIORITY_DEFAULT) {

    open fun beforeHookedMethod(param: MethodHookParam) {}

    open fun afterHookedMethod(param: MethodHookParam) {}

    /**
     * The order below is the contract every hook relies on:
     *   1. before; if it threw, its result is discarded and the original still runs;
     *   2. the original, with the (possibly changed) args, unless before set a result;
     *   3. after; if it threw, the outcome of step 2 is restored.
     * The original's own exception is passed on: hiding it would change the system's behaviour.
     */
    internal fun intercept(chain: XposedInterface.Chain): Any? {
        val param = MethodHookParam(chain.executable, chain.thisObject, chain.args.toTypedArray())
        try {
            beforeHookedMethod(param)
        } catch (t: Throwable) {
            XposedBridge.log(t)
            param.reset()
        }
        if (!param.returnEarly) {
            try {
                param.setResultInternal(chain.proceed(param.args))
            } catch (t: Throwable) {
                param.setThrowableInternal(t)
            }
        }
        val lastResult = param.result
        val lastThrowable = param.throwable
        try {
            afterHookedMethod(param)
        } catch (t: Throwable) {
            XposedBridge.log(t)
            if (lastThrowable != null) param.throwable = lastThrowable else param.result = lastResult
        }
        param.throwable?.let { throw it }
        return param.result
    }

    class MethodHookParam internal constructor(
        val method: Executable,
        private val thisRef: Any?,
        val args: Array<Any?>,
    ) {
        /** The receiver; there is none for a static method (the legacy field was null there). */
        val thisObject: Any
            get() = thisRef ?: throw NullPointerException("static method ${method.name} has no thisObject")

        private var extras: HashMap<String, Any?>? = null

        private var resultValue: Any? = null
        private var throwableValue: Throwable? = null

        /** Setting it in [beforeHookedMethod] skips the original method. */
        var result: Any?
            get() = resultValue
            set(value) {
                resultValue = value
                throwableValue = null
                returnEarly = true
            }

        var throwable: Throwable?
            get() = throwableValue
            set(value) {
                throwableValue = value
                resultValue = null
                returnEarly = true
            }

        internal var returnEarly = false
            private set

        internal fun reset() = setResultInternal(null)

        internal fun setResultInternal(value: Any?) {
            resultValue = value
            throwableValue = null
            returnEarly = false
        }

        internal fun setThrowableInternal(t: Throwable) {
            throwableValue = t
            resultValue = null
            returnEarly = false
        }

        fun setObjectExtra(key: String, value: Any?) {
            (extras ?: HashMap<String, Any?>().also { extras = it })[key] = value
        }

        fun getObjectExtra(key: String): Any? = extras?.get(key)
    }
}
