package io.vaxcer.web.mvc

import io.vaxcer.runtime.BlockingDispatcher
import kotlinx.coroutines.withContext
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.KType
import kotlin.reflect.KTypeParameter
import kotlin.reflect.full.allSupertypes
import kotlin.reflect.full.createType
import kotlin.reflect.full.declaredMemberFunctions
import kotlin.reflect.full.valueParameters
import kotlin.reflect.full.withNullability
import kotlin.reflect.jvm.javaMethod
import kotlin.reflect.jvm.jvmErasure

/**
 * Invokes handler methods. When `vaxcer-ksp` supplies a [GeneratedInvoker], it calls the handler directly.
 * Otherwise it invokes the Java [Method]. Both paths avoid kotlin-reflect during request processing.
 *
 * - Suspend functions receive the current continuation as their final [Continuation] parameter.
 * - For [ArgumentBinder.Missing], the invoker calls the compiler-generated `name$default` static method with a bit mask.
 * - When [offload] is true, invocation runs on the blocking worker pool.
 */
internal class MethodInvoker(
    private val target: Any,
    function: KFunction<*>,
    private val offload: Boolean,
    private val generated: GeneratedInvoker? = null,
) {
    val isGenerated: Boolean get() = generated != null

    private val method: Method = function.javaMethod
        ?: throw IllegalStateException("${function.name}: JVM method not found")
    private val isSuspend = function.isSuspend
    private val valueParameterCount = function.parameters.count { it.kind == KParameter.Kind.VALUE }
    private val defaultsMethod: Method? =
        if (generated == null && function.parameters.any { it.isOptional }) findDefaultsMethod(function) else null

    init {
        method.isAccessible = true
        defaultsMethod?.isAccessible = true
    }

    suspend fun invoke(args: Array<Any?>): Any? =
        if (offload) withContext(BlockingDispatcher.dispatcher) { call(args) } else call(args)

    private suspend fun call(args: Array<Any?>): Any? =
        if (generated != null) {
            generated.invoke(target, args)
        } else if (isSuspend) {
            suspendCoroutineUninterceptedOrReturn { continuation -> reflectCall(args, continuation) }
        } else {
            reflectCall(args, null)
        }

    private fun reflectCall(args: Array<Any?>, continuation: Continuation<*>?): Any? {
        try {
            if (args.none { it === ArgumentBinder.Missing }) {
                val full = if (continuation == null) args else arrayOf(*args, continuation)
                return method.invoke(target, *full)
            }
            return callWithDefaults(args, continuation)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun callWithDefaults(args: Array<Any?>, continuation: Continuation<*>?): Any? {
        val defaults = defaultsMethod ?: throw IllegalStateException("${method.name}: default argument method not found")
        val maskCount = (valueParameterCount + 31) / 32
        val masks = IntArray(maskCount)
        val parameterTypes = defaults.parameterTypes
        val callArgs = arrayOfNulls<Any?>(1 + args.size + (if (continuation != null) 1 else 0) + maskCount + 1)
        callArgs[0] = target
        for (i in args.indices) {
            if (args[i] === ArgumentBinder.Missing) {
                masks[i / 32] = masks[i / 32] or (1 shl (i % 32))
                callArgs[1 + i] = zeroValue(parameterTypes[1 + i])
            } else {
                callArgs[1 + i] = args[i]
            }
        }
        var index = 1 + args.size
        if (continuation != null) callArgs[index++] = continuation
        for (mask in masks) callArgs[index++] = mask
        callArgs[index] = null
        return defaults.invoke(null, *callArgs)
    }

    private fun findDefaultsMethod(function: KFunction<*>): Method {
        defaultBridge(method)?.let { return it }
        // Kotlin emits the default bridge on the declaration that supplies the defaults.
        // Calling that bridge still dispatches the handler on the concrete controller.
        val expected = function.valueParameters.map { it.type }
        for (supertype in method.declaringClass.kotlin.allSupertypes) {
            val owner = supertype.jvmErasure
            val bindings = owner.typeParameters.zip(supertype.arguments.map { it.type }).toMap()
            for (parent in owner.declaredMemberFunctions) {
                if (parent.name != function.name || parent.isFinal || parent.isSuspend != isSuspend) continue
                val declaration = parent.javaMethod ?: continue
                if (declaration.name != method.name || declaration.parameterCount != method.parameterCount) continue
                if (parent.parameters.none { it.isOptional }) continue
                if (!declaration.parameterTypes.contentEquals(method.parameterTypes) &&
                    parent.valueParameters.map { it.type.substitute(bindings) } != expected) continue
                defaultBridge(declaration)?.let { return it }
            }
        }
        error("${method.declaringClass.simpleName}.${method.name}: default argument method not found")
    }

    private fun KType.substitute(bindings: Map<KTypeParameter, KType?>): KType {
        bindings[classifier]?.let { return if (isMarkedNullable) it.withNullability(true) else it }
        val type = classifier ?: return this
        if (bindings.isEmpty() || arguments.isEmpty()) return this
        val resolved = arguments.map { it.copy(type = it.type?.substitute(bindings)) }
        return if (resolved == arguments) this else type.createType(resolved, isMarkedNullable)
    }

    private fun defaultBridge(declaration: Method): Method? {
        val maskCount = (valueParameterCount + 31) / 32
        val types = buildList {
            add(declaration.declaringClass)
            addAll(declaration.parameterTypes)
            repeat(maskCount) { add(Int::class.javaPrimitiveType!!) }
            add(Any::class.java)
        }.toTypedArray()
        fun findIn(holder: Class<*>): Method? = try {
            holder.getDeclaredMethod("${declaration.name}\$default", *types)
        } catch (_: NoSuchMethodException) {
            null
        }
        val owner = declaration.declaringClass
        findIn(owner)?.let { return it }
        if (!owner.isInterface) return null
        // Kotlin libraries built with -jvm-default=disable keep the bridge in DefaultImpls.
        val holder = try {
            Class.forName("${owner.name}\$DefaultImpls", false, owner.classLoader)
        } catch (_: ClassNotFoundException) {
            return null
        }
        return findIn(holder)
    }

    private companion object {
        private val ZERO: Map<Class<*>, Any> = mapOf(
            Int::class.javaPrimitiveType!! to 0,
            Long::class.javaPrimitiveType!! to 0L,
            Short::class.javaPrimitiveType!! to 0.toShort(),
            Byte::class.javaPrimitiveType!! to 0.toByte(),
            Double::class.javaPrimitiveType!! to 0.0,
            Float::class.javaPrimitiveType!! to 0f,
            Boolean::class.javaPrimitiveType!! to false,
            Char::class.javaPrimitiveType!! to 0.toChar(),
        )

        fun zeroValue(type: Class<*>): Any? = if (type.isPrimitive) ZERO[type] else null
    }
}
