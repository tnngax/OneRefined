package com.example.hook

import android.app.Application
import android.content.SharedPreferences
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.io.File
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

internal object XposedRuntime {
    private const val LOG_TAG = "OneRefined"
    private val EMPTY_ARGS = emptyArray<Any?>()
    private val isLogging = ThreadLocal.withInitial { false }

    @Volatile
    private var attachedModule: XposedModule? = null

    fun attach(module: XposedModule) {
        attachedModule = module
    }

    fun getModule(): XposedModule? = attachedModule

    fun log(message: String) {
        if (isLogging.get() == true) return
        isLogging.set(true)
        try {
            val mod = attachedModule
            if (mod != null) {
                runCatching { mod.log(Log.INFO, LOG_TAG, message) }
                    .onFailure { Log.i(LOG_TAG, message) }
            } else {
                Log.i(LOG_TAG, message)
            }
        } finally {
            isLogging.set(false)
        }
    }

    fun log(throwable: Throwable) {
        if (throwable is StackOverflowError) {
            runCatching { Log.e(LOG_TAG, "StackOverflowError in hook callback") }
            return
        }
        if (isLogging.get() == true) return
        isLogging.set(true)
        try {
            val mod = attachedModule
            val msg = throwable.message ?: throwable.javaClass.simpleName
            if (mod != null) {
                runCatching { mod.log(Log.ERROR, LOG_TAG, msg, throwable) }
                    .onFailure { Log.e(LOG_TAG, msg, throwable) }
            } else {
                Log.e(LOG_TAG, msg, throwable)
            }
        } finally {
            isLogging.set(false)
        }
    }

    fun getRemotePreferences(name: String): SharedPreferences? {
        val mod = attachedModule ?: return null
        return runCatching { mod.getRemotePreferences(name) }.getOrNull()
    }

    fun hook(executable: Executable, callback: XC_MethodHook) {
        val mod = attachedModule
            ?: throw IllegalStateException("XposedModule is not attached yet")
        if (Modifier.isAbstract(executable.modifiers)) {
            throw IllegalArgumentException("Cannot hook abstract executable: $executable")
        }
        mod.hook(executable)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(CompatHooker(callback))
    }

    private class CompatHooker(
        private val callback: XC_MethodHook,
    ) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val chainArgs = chain.args
            val argCount = chainArgs.size
            val argsArray: Array<Any?>
            val singleOrigArg: Any?
            val multiOrigArgs: Array<Any?>?
            when (argCount) {
                0 -> {
                    argsArray = EMPTY_ARGS
                    singleOrigArg = null
                    multiOrigArgs = null
                }
                1 -> {
                    val arg0 = chainArgs[0]
                    argsArray = arrayOf(arg0)
                    singleOrigArg = arg0
                    multiOrigArgs = null
                }
                else -> {
                    val arr = Array<Any?>(argCount) { chainArgs[it] }
                    argsArray = arr
                    singleOrigArg = null
                    multiOrigArgs = arr.copyOf()
                }
            }

            val param = XC_MethodHook.MethodHookParam(
                method = chain.executable,
                thisObject = chain.thisObject,
                args = argsArray,
            )

            try {
                callback.beforeHookedMethod(param)
            } catch (t: Throwable) {
                log(t)
            }

            if (!param.returnEarly) {
                try {
                    val argsModified = when (argCount) {
                        0 -> false
                        1 -> argsArray[0] !== singleOrigArg
                        else -> {
                            val orig = multiOrigArgs!!
                            var changed = false
                            for (i in 0 until argCount) {
                                if (argsArray[i] !== orig[i]) {
                                    changed = true
                                    break
                                }
                            }
                            changed
                        }
                    }
                    val originResult = if (argsModified) {
                        chain.proceed(argsArray)
                    } else {
                        chain.proceed()
                    }
                    param.setResultInternal(originResult)
                } catch (t: Throwable) {
                    param.setThrowableInternal(t)
                }
            }

            try {
                callback.afterHookedMethod(param)
            } catch (t: Throwable) {
                log(t)
            }

            param.throwable?.let { throw it }
            return param.result
        }
    }
}

open class XC_MethodHook {
    class MethodHookParam(
        val method: Member,
        val thisObject: Any?,
        val args: Array<Any?>,
    ) {
        private var _result: Any? = null
        private var _throwable: Throwable? = null
        private var extras: MutableMap<String, Any?>? = null
        internal var returnEarly: Boolean = false
            private set

        var result: Any?
            get() = _result
            set(value) {
                _result = value
                _throwable = null
                returnEarly = true
            }

        var throwable: Throwable?
            get() = _throwable
            set(value) {
                _throwable = value
                returnEarly = true
            }

        fun hasThrowable(): Boolean = _throwable != null

        fun getObjectExtra(key: String): Any? = extras?.get(key)

        fun setObjectExtra(key: String, value: Any?) {
            val map = extras ?: HashMap<String, Any?>().also { extras = it }
            map[key] = value
        }

        internal fun setResultInternal(value: Any?) {
            _result = value
            _throwable = null
        }

        internal fun setThrowableInternal(value: Throwable) {
            _throwable = value
        }
    }

    open fun beforeHookedMethod(param: MethodHookParam) {}

    open fun afterHookedMethod(param: MethodHookParam) {}
}

abstract class XC_MethodReplacement : XC_MethodHook() {
    override fun beforeHookedMethod(param: MethodHookParam) {
        try {
            param.result = replaceHookedMethod(param)
        } catch (t: Throwable) {
            param.throwable = t
        }
    }

    protected abstract fun replaceHookedMethod(param: MethodHookParam): Any?

    companion object {
        fun returnConstant(result: Any?): XC_MethodReplacement = object : XC_MethodReplacement() {
            override fun replaceHookedMethod(param: MethodHookParam): Any? = result
        }
    }
}

object XposedBridge {
    fun log(text: String) {
        XposedRuntime.log(text)
    }

    fun log(t: Throwable) {
        XposedRuntime.log(t)
    }

    fun hookMethod(hookMethod: Member, callback: XC_MethodHook) {
        val executable = hookMethod as? Executable
            ?: throw IllegalArgumentException("Only Executable members can be hooked: $hookMethod")
        XposedRuntime.hook(executable, callback)
    }

    fun hookAllConstructors(hookClass: Class<*>, callback: XC_MethodHook) {
        for (constructor in hookClass.declaredConstructors) {
            XposedRuntime.hook(constructor, callback)
        }
    }
}

object XposedHelpers {
    private data class MemberKey(val clazz: Class<*>, val name: String)
    private data class MethodExactKey(
        val clazz: Class<*>,
        val name: String,
        val paramTypes: List<Class<*>>,
    )

    private val fieldCache = ConcurrentHashMap<MemberKey, Field>()
    private val exactMethodCache = ConcurrentHashMap<MethodExactKey, Method>()
    private val bestMethodCache = ConcurrentHashMap<MethodExactKey, Method>()

    fun findClassIfExists(className: String, classLoader: ClassLoader?): Class<*>? {
        return runCatching {
            val loader = classLoader ?: ClassLoader.getSystemClassLoader()
            Class.forName(className, false, loader)
        }.getOrNull()
    }

    fun findAndHookMethod(
        clazz: Class<*>,
        methodName: String,
        vararg parameterTypesAndCallback: Any?,
    ) {
        require(parameterTypesAndCallback.isNotEmpty()) {
            "parameterTypesAndCallback must end with XC_MethodHook"
        }
        val callback = parameterTypesAndCallback.last() as? XC_MethodHook
            ?: throw IllegalArgumentException("Last argument must be XC_MethodHook")
        val paramTypes = Array(parameterTypesAndCallback.size - 1) { index ->
            resolveParameterClass(parameterTypesAndCallback[index], clazz.classLoader)
        }
        val method = findMethodExact(clazz, methodName, paramTypes)
        XposedBridge.hookMethod(method, callback)
    }

    fun findAndHookMethod(
        className: String,
        classLoader: ClassLoader?,
        methodName: String,
        vararg parameterTypesAndCallback: Any?,
    ) {
        val clazz = findClassIfExists(className, classLoader)
            ?: throw ClassNotFoundException("Class not found: $className")
        findAndHookMethod(clazz, methodName, *parameterTypesAndCallback)
    }

    fun callMethod(obj: Any?, methodName: String, vararg args: Any?): Any? {
        val target = obj ?: throw NullPointerException("Target object is null for method $methodName")
        val method = findBestMethod(target.javaClass, methodName, args)
        return invokeMethod(method, target, args)
    }

    fun callMethod(
        obj: Any?,
        methodName: String,
        parameterTypes: Array<Class<*>>,
        vararg args: Any?,
    ): Any? {
        val target = obj ?: throw NullPointerException("Target object is null for method $methodName")
        val method = findMethodExact(target.javaClass, methodName, parameterTypes)
        return invokeMethod(method, target, args)
    }

    fun callStaticMethod(clazz: Class<*>, methodName: String, vararg args: Any?): Any? {
        val method = findBestMethod(clazz, methodName, args)
        return invokeMethod(method, null, args)
    }

    fun callStaticMethod(
        clazz: Class<*>,
        methodName: String,
        parameterTypes: Array<Class<*>>,
        vararg args: Any?,
    ): Any? {
        val method = findMethodExact(clazz, methodName, parameterTypes)
        return invokeMethod(method, null, args)
    }

    fun getObjectField(obj: Any?, fieldName: String): Any? {
        val target = obj ?: throw NullPointerException("Target object is null for field $fieldName")
        return findField(target.javaClass, fieldName).get(target)
    }

    fun getBooleanField(obj: Any?, fieldName: String): Boolean {
        val target = obj ?: throw NullPointerException("Target object is null for field $fieldName")
        return findField(target.javaClass, fieldName).getBoolean(target)
    }

    fun setBooleanField(obj: Any?, fieldName: String, value: Boolean) {
        val target = obj ?: throw NullPointerException("Target object is null for field $fieldName")
        findField(target.javaClass, fieldName).setBoolean(target, value)
    }

    fun getIntField(obj: Any?, fieldName: String): Int {
        val target = obj ?: throw NullPointerException("Target object is null for field $fieldName")
        return findField(target.javaClass, fieldName).getInt(target)
    }

    fun getFloatField(obj: Any?, fieldName: String): Float {
        val target = obj ?: throw NullPointerException("Target object is null for field $fieldName")
        return findField(target.javaClass, fieldName).getFloat(target)
    }

    fun getStaticObjectField(clazz: Class<*>, fieldName: String): Any? {
        return findField(clazz, fieldName).get(null)
    }

    fun getStaticBooleanField(clazz: Class<*>, fieldName: String): Boolean {
        return findField(clazz, fieldName).getBoolean(null)
    }

    fun getStaticIntField(clazz: Class<*>, fieldName: String): Int {
        return findField(clazz, fieldName).getInt(null)
    }

    private fun resolveParameterClass(spec: Any?, classLoader: ClassLoader?): Class<*> {
        return when (spec) {
            is Class<*> -> spec
            is String -> findClassIfExists(spec, classLoader)
                ?: throw ClassNotFoundException("Parameter class not found: $spec")
            null -> throw IllegalArgumentException("Parameter type cannot be null")
            else -> throw IllegalArgumentException("Invalid parameter type spec: $spec")
        }
    }

    private fun findMethodExact(
        clazz: Class<*>,
        methodName: String,
        parameterTypes: Array<Class<*>>,
    ): Method {
        val key = MethodExactKey(clazz, methodName, parameterTypes.toList())
        exactMethodCache[key]?.let { return it }
        var current: Class<*>? = clazz
        while (current != null) {
            try {
                val method = current.getDeclaredMethod(methodName, *parameterTypes).apply {
                    isAccessible = true
                }
                exactMethodCache[key] = method
                return method
            } catch (_: NoSuchMethodException) {
                current = current.superclass
            }
        }
        throw NoSuchMethodException("${clazz.name}#$methodName(${parameterTypes.joinToString { it.name }})")
    }

    private fun findBestMethod(
        clazz: Class<*>,
        methodName: String,
        args: Array<out Any?>,
    ): Method {
        val argTypes = List<Class<*>>(args.size) { index ->
            args[index]?.javaClass ?: Any::class.java
        }
        val cacheKey = MethodExactKey(clazz, methodName, argTypes)
        bestMethodCache[cacheKey]?.let { cached ->
            if (argsMatch(cached.parameterTypes, args)) return cached
        }
        var current: Class<*>? = clazz
        while (current != null) {
            for (method in current.declaredMethods) {
                if (method.name != methodName) continue
                val paramTypes = method.parameterTypes
                if (paramTypes.size != args.size) continue
                if (argsMatch(paramTypes, args)) {
                    method.isAccessible = true
                    bestMethodCache[cacheKey] = method
                    return method
                }
            }
            current = current.superclass
        }
        throw NoSuchMethodException("${clazz.name}#$methodName with ${args.size} arg(s)")
    }

    private fun argsMatch(paramTypes: Array<Class<*>>, args: Array<out Any?>): Boolean {
        for (i in paramTypes.indices) {
            val expected = paramTypes[i]
            val arg = args[i]
            if (arg == null) {
                if (expected.isPrimitive) return false
                continue
            }
            val actual = arg.javaClass
            if (expected.isAssignableFrom(actual)) continue
            if (isPrimitiveMatch(expected, actual)) continue
            return false
        }
        return true
    }

    private fun isPrimitiveMatch(expected: Class<*>, actual: Class<*>): Boolean {
        if (!expected.isPrimitive) return false
        return when (expected) {
            Boolean::class.javaPrimitiveType -> actual == java.lang.Boolean::class.java
            Int::class.javaPrimitiveType -> actual == java.lang.Integer::class.java
            Long::class.javaPrimitiveType -> actual == java.lang.Long::class.java
            Float::class.javaPrimitiveType -> actual == java.lang.Float::class.java
            Double::class.javaPrimitiveType -> actual == java.lang.Double::class.java
            Byte::class.javaPrimitiveType -> actual == java.lang.Byte::class.java
            Short::class.javaPrimitiveType -> actual == java.lang.Short::class.java
            Char::class.javaPrimitiveType -> actual == java.lang.Character::class.java
            else -> false
        }
    }

    private fun invokeMethod(method: Method, receiver: Any?, args: Array<out Any?>): Any? {
        return try {
            method.invoke(receiver, *args)
        } catch (e: InvocationTargetException) {
            throw (e.cause ?: e)
        }
    }

    private fun findField(clazz: Class<*>, fieldName: String): Field {
        val key = MemberKey(clazz, fieldName)
        fieldCache[key]?.let { return it }
        var current: Class<*>? = clazz
        while (current != null) {
            try {
                val field = current.getDeclaredField(fieldName).apply {
                    isAccessible = true
                }
                fieldCache[key] = field
                return field
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            }
        }
        throw NoSuchFieldException("${clazz.name}#$fieldName")
    }
}

class XSharedPreferences(
    val packageName: String,
    val prefFileName: String,
) {
    val file: File = File("/data/misc/libxposed/$packageName/$prefFileName.xml")

    @Volatile
    private var cachedPrefs: SharedPreferences? = null

    private fun resolvePrefs(): SharedPreferences? {
        return cachedPrefs ?: XposedRuntime.getRemotePreferences(prefFileName)?.also {
            cachedPrefs = it
        }
    }

    fun reload() {
        XposedRuntime.getRemotePreferences(prefFileName)?.let {
            cachedPrefs = it
        }
    }

    fun canReadPrefs(): Boolean = all.isNotEmpty()

    val all: MutableMap<String, *>
        get() = resolvePrefs()?.all ?: mutableMapOf<String, Any?>()

    fun contains(key: String): Boolean = resolvePrefs()?.contains(key) == true

    fun getBoolean(key: String, defValue: Boolean): Boolean {
        return resolvePrefs()?.getBoolean(key, defValue) ?: defValue
    }

    fun getFloat(key: String, defValue: Float): Float {
        return resolvePrefs()?.getFloat(key, defValue) ?: defValue
    }

    fun getString(key: String, defValue: String?): String? {
        return resolvePrefs()?.getString(key, defValue) ?: defValue
    }
}

object AndroidAppHelper {
    fun currentApplication(): Application? {
        return runCatching {
            val activityThread = Class.forName("android.app.ActivityThread")
            val currentApplication = activityThread.getDeclaredMethod("currentApplication")
            currentApplication.isAccessible = true
            currentApplication.invoke(null) as? Application
        }.getOrNull()
    }
}
