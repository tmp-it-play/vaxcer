package io.vaxcer.web.annotation

import io.vaxcer.core.Component
import io.vaxcer.web.http.HttpMethod
import io.vaxcer.web.http.HttpStatus
import io.vaxcer.web.http.StandardHttpStatus
import kotlin.reflect.KFunction

/** Marks a controller whose handler return values supply response bodies. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
@Component
public annotation class RestController(val name: String = "")

/** Sets the path prefix on a class or maps the HTTP methods in [method] and [methods] to a function. */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class RequestMapping(
    val path: String = "",
    val method: Array<String> = [],
    val methods: Array<HttpMethod> = [],
)

internal inline fun RequestMapping.resolveMethods(invalid: (String) -> Nothing): List<HttpMethod> {
    val resolved = method.map { HttpMethod.resolve(it) ?: invalid("Unknown HTTP method '$it'") } + methods
    if (resolved.size != resolved.distinct().size) invalid("@RequestMapping contains a duplicate HTTP method")
    return resolved
}

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class GetMapping(val path: String = "")

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class PostMapping(val path: String = "")

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class PutMapping(val path: String = "")

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class PatchMapping(val path: String = "")

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class DeleteMapping(val path: String = "")

internal class ResolvedMapping(val methods: List<HttpMethod>, val path: String)

internal fun KFunction<*>.resolveMapping(invalid: (String) -> Nothing): ResolvedMapping? {
    var mapping: ResolvedMapping? = null
    for (annotation in annotations) {
        val next = when (annotation) {
            is GetMapping -> ResolvedMapping(listOf(HttpMethod.GET), annotation.path)
            is PostMapping -> ResolvedMapping(listOf(HttpMethod.POST), annotation.path)
            is PutMapping -> ResolvedMapping(listOf(HttpMethod.PUT), annotation.path)
            is PatchMapping -> ResolvedMapping(listOf(HttpMethod.PATCH), annotation.path)
            is DeleteMapping -> ResolvedMapping(listOf(HttpMethod.DELETE), annotation.path)
            is RequestMapping -> ResolvedMapping(annotation.resolveMethods(invalid), annotation.path)
            else -> continue
        }
        if (mapping != null) invalid("only one mapping annotation is allowed")
        mapping = next
    }
    return mapping
}

private const val NO_STATUS_CODE = Int.MIN_VALUE

/** Sets the default response status of a handler. Specify either a numeric [code] or a standard [status]. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class ResponseStatus(
    val code: Int = NO_STATUS_CODE,
    val status: StandardHttpStatus = StandardHttpStatus.FROM_CODE,
)

internal fun ResponseStatus.resolveStatus(): HttpStatus {
    if (status == StandardHttpStatus.FROM_CODE) {
        require(code != NO_STATUS_CODE) { "Specify code or status in @ResponseStatus" }
        return HttpStatus.valueOf(code)
    }
    require(code == NO_STATUS_CODE) { "Specify only one of code and status in @ResponseStatus" }
    return status.httpStatus
}

/**
 * Marks a handler that calls blocking code such as JDBC, file I/O, or Thread.sleep.
 * The framework runs it on the blocking worker pool. Applied to a class, the annotation covers all its handlers.
 * For a streaming response, the worker pool also runs the flow that produces the response body.
 *
 * Unannotated handlers run on the event loop, including suspend functions.
 * A blocking call on the event loop stalls every connection assigned to it.
 */
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class Blocking
