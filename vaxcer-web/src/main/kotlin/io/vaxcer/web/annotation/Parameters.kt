package io.vaxcer.web.annotation

import io.vaxcer.web.http.HttpHeader

/** Uses the parameter name when no name is specified. */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class PathVariable(val name: String = "")

/**
 * Binds a query parameter. A nullable parameter or one with a default value is optional.
 * The Kotlin declaration determines whether a value is required.
 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class RequestParam(val name: String = "")

/** Binds a header by its string name or [HttpHeader]. Omit both to infer a name such as `user-agent` from `userAgent`. */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class RequestHeader(val name: String = "", val header: HttpHeader = HttpHeader.PARAMETER_NAME)

private val HEADER_WORD_BOUNDARY = Regex("([a-z0-9])([A-Z])")

internal fun RequestHeader.resolveName(parameterName: String): String {
    if (header == HttpHeader.PARAMETER_NAME) return name.ifBlank {
        parameterName.replace(HEADER_WORD_BOUNDARY, "$1-$2").lowercase()
    }
    require(name.isEmpty()) { "Specify only one of name and header in @RequestHeader" }
    return header.fieldName
}

/** Deserializes the request body. A nullable parameter accepts an empty body. */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class RequestBody
