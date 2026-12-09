package io.vaxcer.web.mvc

import io.vaxcer.runtime.RequestContext
import io.vaxcer.runtime.currentRequestContext
import io.vaxcer.web.annotation.Blocking
import io.vaxcer.web.annotation.ExceptionHandler
import io.vaxcer.web.annotation.ResponseStatus
import io.vaxcer.web.annotation.resolveStatus
import io.vaxcer.web.error.ErrorHandler
import io.vaxcer.web.error.ResponseStatusException
import io.vaxcer.web.http.HttpHeaders
import io.vaxcer.web.http.HttpRequest
import io.vaxcer.web.http.HttpResponse
import io.vaxcer.web.http.HttpStatus
import io.vaxcer.web.json.JsonCodec
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KClass
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.hasAnnotation
import kotlin.reflect.full.isSubclassOf
import kotlin.reflect.full.memberFunctions
import kotlin.reflect.jvm.isAccessible

/** A single `@ExceptionHandler` method. */
internal class ExceptionHandlerMethod(target: Any, function: KFunction<*>, codec: JsonCodec, invokers: GeneratedInvokers = GeneratedInvokers.EMPTY) {
    private val description = "${target::class.simpleName}.${function.name}()"
    val exceptionTypes: List<Class<out Throwable>>
    private val arguments: Array<suspend (HttpRequest, Throwable) -> Any?>
    private val invoker: MethodInvoker
    val isGenerated: Boolean get() = invoker.isGenerated
    private val writer: ReturnValueWriter

    init {
        function.isAccessible = true
        val parameters = function.parameters.filter { it.kind == KParameter.Kind.VALUE }
        val exceptionParameter = parameters.singleOrNull { (it.type.classifier as? KClass<*>)?.isSubclassOf(Throwable::class) == true }

        val declared = function.findAnnotation<ExceptionHandler>()!!.value.map { it.java }
        exceptionTypes = declared.ifEmpty {
            @Suppress("UNCHECKED_CAST")
            listOfNotNull((exceptionParameter?.type?.classifier as? KClass<out Throwable>)?.java)
        }
        check(exceptionTypes.isNotEmpty()) { "$description: declare an exception type in @ExceptionHandler or as a method parameter" }

        exceptionParameter?.let { parameter ->
            val parameterType = (parameter.type.classifier as KClass<*>).java
            val incompatible = exceptionTypes.filterNot { parameterType.isAssignableFrom(it) }
            check(incompatible.isEmpty()) {
                "$description: parameter type ${parameterType.simpleName} cannot accept ${incompatible.joinToString { it.simpleName }}"
            }
        }

        arguments = parameters.map<KParameter, suspend (HttpRequest, Throwable) -> Any?> { parameter ->
            val type = parameter.type.classifier as? KClass<*>
            when {
                parameter == exceptionParameter -> { _, error -> error }
                type == HttpRequest::class -> { request, _ -> request }
                type == HttpHeaders::class -> { request, _ -> request.headers }
                type == RequestContext::class -> { _, _ -> currentRequestContext() }
                else -> throw IllegalStateException(
                    "$description: cannot bind parameter '${parameter.name}'. Expected an exception, HttpRequest, HttpHeaders, or RequestContext",
                )
            }
        }.toTypedArray()

        val offload = function.hasAnnotation<Blocking>() || target::class.hasAnnotation<Blocking>()
        invoker = MethodInvoker(target, function, offload, invokers.find(target, function))
        val status = function.findAnnotation<ResponseStatus>()?.resolveStatus() ?: HttpStatus.OK
        writer = ReturnValueWriter(codec, status, function.returnType, offload)
    }

    suspend fun handle(request: HttpRequest, error: Throwable): HttpResponse {
        val args = arrayOfNulls<Any?>(arguments.size)
        for (i in arguments.indices) args[i] = arguments[i](request, error)
        return writer.write(invoker.invoke(args), request)
    }

    override fun toString(): String = description

    companion object {
        fun collect(target: Any, codec: JsonCodec, invokers: GeneratedInvokers = GeneratedInvokers.EMPTY): List<ExceptionHandlerMethod> =
            target::class.memberFunctions
                .filter { it.hasAnnotation<ExceptionHandler>() }
                .sortedBy { it.name }
                .map { ExceptionHandlerMethod(target, it, codec, invokers) }
    }
}

/**
 * Selects the closest matching exception handler and caches the result per exception class.
 *
 * Only handlers that declare [ResponseStatusException] or one of its subtypes handle framework HTTP errors such as 404, 405, and binding or validation failures.
 * This prevents broad `RuntimeException` or `Exception` handlers from turning framework 4xx responses into 500 responses.
 */
internal class ExceptionHandlerResolver(private val methods: List<ExceptionHandlerMethod>, scope: String) {
    private val cache = ConcurrentHashMap<Class<*>, Any>()

    init {
        val seen = HashMap<Class<*>, ExceptionHandlerMethod>()
        for (method in methods) {
            for (type in method.exceptionTypes) {
                val previous = seen.put(type, method)
                check(previous == null) { "$scope: duplicate @ExceptionHandler for ${type.simpleName} ($previous, $method)" }
            }
        }
    }

    val isEmpty: Boolean get() = methods.isEmpty()

    fun find(error: Throwable): ExceptionHandlerMethod? {
        val found = cache.computeIfAbsent(error.javaClass) { type -> closest(type) ?: NONE }
        return found as? ExceptionHandlerMethod
    }

    private fun closest(type: Class<*>): ExceptionHandlerMethod? {
        val statusException = ResponseStatusException::class.java.isAssignableFrom(type)
        var best: ExceptionHandlerMethod? = null
        var bestDistance = Int.MAX_VALUE
        for (method in methods) {
            for (declared in method.exceptionTypes) {
                if (!declared.isAssignableFrom(type)) continue
                if (statusException && !ResponseStatusException::class.java.isAssignableFrom(declared)) continue
                val distance = distance(type, declared)
                if (distance < bestDistance) {
                    best = method
                    bestDistance = distance
                }
            }
        }
        return best
    }

    /** Counts superclass hops. Interfaces rank below classes. */
    private fun distance(type: Class<*>, declared: Class<*>): Int {
        if (declared.isInterface) return 10_000
        var current: Class<*>? = type
        var steps = 0
        while (current != null && current != declared) {
            current = current.superclass
            steps++
        }
        return steps
    }

    private companion object {
        val NONE = Any()
    }
}

/** Tries the `@ControllerAdvice` handlers, then passes unmatched exceptions to [fallback]. */
internal class AdviceErrorHandler(
    private val resolver: ExceptionHandlerResolver,
    private val fallback: ErrorHandler,
) : ErrorHandler {
    override suspend fun handle(request: HttpRequest, error: Throwable): HttpResponse {
        val method = resolver.find(error) ?: return fallback.handle(request, error)
        return try {
            method.handle(request, error)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (e !== error) e.addSuppressed(error)
            fallback.handle(request, e)
        }
    }
}
