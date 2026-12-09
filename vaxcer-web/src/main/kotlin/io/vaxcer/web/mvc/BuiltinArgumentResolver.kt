package io.vaxcer.web.mvc

import io.vaxcer.core.convert.StringConverters
import io.vaxcer.runtime.currentRequestContext
import io.vaxcer.runtime.RequestContext
import io.vaxcer.web.annotation.PathVariable
import io.vaxcer.web.annotation.RequestBody
import io.vaxcer.web.annotation.RequestHeader
import io.vaxcer.web.annotation.resolveName
import io.vaxcer.web.annotation.RequestParam
import io.vaxcer.web.error.BindingException
import io.vaxcer.web.error.ResponseStatusException
import io.vaxcer.web.http.HttpHeaders
import io.vaxcer.web.http.HttpRequest
import io.vaxcer.web.http.HttpStatus
import io.vaxcer.web.http.RequestBodyStream
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import io.vaxcer.web.json.JsonCodec
import io.vaxcer.web.validation.BodyValidator
import io.vaxcer.web.validation.FieldError
import io.vaxcer.web.validation.ValidationException
import kotlin.reflect.KClass
import kotlin.reflect.jvm.javaType

/**
 * Built-in parameter binding rules.
 *
 * - `@PathVariable`, `@RequestParam`, `@RequestHeader`, and `@RequestBody`. Use `@Valid` to validate a bound request body.
 * - Unannotated `HttpRequest`, `HttpHeaders`, and `RequestContext` parameters.
 * - Unannotated simple types (strings, numbers, enums, UUIDs, dates) bind to a query parameter of the same name.
 *
 * A missing value uses the declared default, or null for a nullable parameter. Otherwise the request fails with 400.
 */
internal class BuiltinArgumentResolver(
    private val codec: JsonCodec,
    private val validator: BodyValidator?,
) : ArgumentResolver {

    override fun binderFor(parameter: MethodParameter): ArgumentBinder? {
        val type = parameter.classifier ?: return null

        parameter.annotation<PathVariable>()?.let { annotation ->
            val name = annotation.name.ifBlank { parameter.name }
            return single(parameter, type, "path variable '$name'") { it.pathVariables[name] }
        }
        parameter.annotation<RequestParam>()?.let { annotation ->
            return requestParam(parameter, type, annotation.name.ifBlank { parameter.name })
        }
        parameter.annotation<RequestHeader>()?.let { annotation ->
            val name = annotation.resolveName(parameter.name)
            return if (type in COLLECTIONS) {
                multiple(parameter, "header '$name'") { it.headers.getAll(name) }
            } else {
                single(parameter, type, "header '$name'") { it.headers[name] }
            }
        }
        if (parameter.annotation<RequestBody>() != null) return body(parameter, type)

        when (type) {
            HttpRequest::class -> return ArgumentBinder { it }
            HttpHeaders::class -> return ArgumentBinder { it.headers }
            RequestContext::class -> return ArgumentBinder { currentRequestContext() }
        }
        if (StringConverters.isSimple(type) || (type in COLLECTIONS && elementType(parameter)?.let(StringConverters::isSimple) == true)) {
            return requestParam(parameter, type, parameter.name)
        }
        return null
    }

    private fun requestParam(parameter: MethodParameter, type: KClass<*>, name: String): ArgumentBinder =
        if (type in COLLECTIONS) {
            multiple(parameter, "query parameter '$name'") { it.queryParameters[name].orEmpty() }
        } else {
            single(parameter, type, "query parameter '$name'") { it.queryParameter(name) }
        }

    private fun single(
        parameter: MethodParameter,
        type: KClass<*>,
        description: String,
        read: (HttpRequest) -> String?,
    ): ArgumentBinder {
        val converter = StringConverters.converterFor(type)
            ?: throw IllegalStateException("$parameter: cannot convert a string to ${type.simpleName}")
        val isString = type == String::class
        return ArgumentBinder { request ->
            val raw = read(request)
            if (raw == null || (raw.isEmpty() && !isString)) {
                missing(parameter, description)
            } else {
                convert(converter, raw, type, description)
            }
        }
    }

    private fun multiple(parameter: MethodParameter, description: String, read: (HttpRequest) -> List<String>): ArgumentBinder {
        val element = elementType(parameter)
            ?: throw IllegalStateException("$parameter: cannot determine the collection element type")
        val converter = StringConverters.converterFor(element)
            ?: throw IllegalStateException("$parameter: cannot convert a string to ${element.simpleName}")
        val asSet = parameter.classifier == Set::class
        return ArgumentBinder { request ->
            val raw = read(request)
            if (raw.isEmpty() && (parameter.hasDefault || parameter.isNullable)) {
                missing(parameter, description)
            } else {
                val values = raw.map { convert(converter, it, element, description) }
                if (asSet) values.toSet() else values
            }
        }
    }

    private fun body(parameter: MethodParameter, type: KClass<*>): ArgumentBinder {
        when (type) {
            RequestBodyStream::class -> return ArgumentBinder { streamOf(it) }
            Flow::class -> return flowBody(parameter)
            String::class -> return ArgumentBinder { if (it.body.isEmpty()) missing(parameter, "request body") else it.bodyAsText() }
            ByteArray::class -> return ArgumentBinder { if (it.body.isEmpty()) missing(parameter, "request body") else it.body }
        }
        val javaType = parameter.type.javaType
        val validate = parameter.parameter.annotations.any { it.annotationClass.qualifiedName == VALID }
        if (validate && validator == null) {
            throw IllegalStateException("$parameter: add the hibernate-validator dependency to use @Valid")
        }
        return ArgumentBinder { request ->
            if (request.body.isEmpty()) return@ArgumentBinder missing(parameter, "request body")
            val contentType = request.headers[HttpHeaders.CONTENT_TYPE]
            if (contentType != null && !JsonCodec.isJson(contentType)) {
                throw ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Unsupported Content-Type: $contentType")
            }
            val value = codec.read(request.body, javaType)
                ?: return@ArgumentBinder if (parameter.isNullable) null else throw BindingException("Request body is required")
            if (validate) {
                val errors = validator!!.validate(value)
                if (errors.isNotEmpty()) throw ValidationException(errors)
            }
            value
        }
    }

    /** Supplies the buffered body as one chunk if the transport does not support streaming, for example when a test calls WebHandler directly. */
    private fun streamOf(request: HttpRequest): RequestBodyStream = request.bodyStream ?: object : RequestBodyStream {
        override val contentLength: Long = request.body.size.toLong()
        override suspend fun collect(collector: FlowCollector<ByteArray>) {
            if (request.body.isNotEmpty()) collector.emit(request.body)
        }
    }

    /**
     * `Flow<ByteArray>` delivers raw chunks.
     * `Flow<String>` delivers UTF-8 lines.
     * `Flow<T>` decodes one JSON value per line (NDJSON, `application/x-ndjson`). `@Valid` validates each element.
     */
    private fun flowBody(parameter: MethodParameter): ArgumentBinder {
        val element = parameter.type.arguments.singleOrNull()?.type
            ?: throw IllegalStateException("$parameter: cannot determine the Flow element type")
        val elementClass = element.classifier as? KClass<*>
        if (elementClass == ByteArray::class) return ArgumentBinder { streamOf(it) }
        if (elementClass == String::class) return ArgumentBinder { request -> lines(streamOf(request)).map { it.toString(Charsets.UTF_8) } }

        val javaType = element.javaType
        val validate = parameter.parameter.annotations.any { it.annotationClass.qualifiedName == VALID }
        if (validate && validator == null) {
            throw IllegalStateException("$parameter: add the hibernate-validator dependency to use @Valid")
        }
        return ArgumentBinder { request ->
            val contentType = request.headers[HttpHeaders.CONTENT_TYPE]
            if (contentType != null && contentType.substringBefore(';').trim().lowercase() !in NDJSON_TYPES) {
                throw ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Expected Content-Type application/x-ndjson for newline-delimited JSON, got $contentType")
            }
            var line = 0
            lines(streamOf(request)).map { bytes ->
                line++
                val value = try {
                    codec.read(bytes, javaType)
                } catch (e: BindingException) {
                    throw BindingException("Request body line $line: ${e.message}", e)
                } ?: throw BindingException("Null JSON value on request body line $line")
                if (validate) {
                    val errors = validator!!.validate(value)
                    if (errors.isNotEmpty()) throw ValidationException(errors.map { FieldError("[$line].${it.field}", it.message) })
                }
                value
            }
        }
    }

    /** Splits byte chunks into lines, skipping empty lines and stripping trailing carriage returns. A line longer than [MAX_LINE] bytes yields 413. */
    private fun lines(source: Flow<ByteArray>): Flow<ByteArray> = flow {
        val current = java.io.ByteArrayOutputStream()
        suspend fun flushLine() {
            var bytes = current.toByteArray()
            current.reset()
            if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes = bytes.copyOf(bytes.size - 1)
            if (bytes.any { it != ' '.code.toByte() && it != '\t'.code.toByte() }) emit(bytes)
        }
        source.collect { chunk ->
            var start = 0
            for (i in chunk.indices) {
                if (chunk[i] == '\n'.code.toByte()) {
                    current.write(chunk, start, i - start)
                    flushLine()
                    start = i + 1
                }
            }
            current.write(chunk, start, chunk.size - start)
            if (current.size() > MAX_LINE) throw ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Request body line exceeds $MAX_LINE bytes")
        }
        flushLine()
    }

    private fun missing(parameter: MethodParameter, description: String): Any? = when {
        parameter.hasDefault -> ArgumentBinder.Missing
        parameter.isNullable -> null
        else -> throw BindingException("Missing required $description")
    }

    private fun convert(converter: (String) -> Any, raw: String, type: KClass<*>, description: String): Any =
        try {
            converter(raw)
        } catch (e: Exception) {
            val shown = if (raw.length > 64) raw.take(64) + "..." else raw
            throw BindingException("Cannot convert $description value '$shown' to ${type.simpleName}", e)
        }

    private fun elementType(parameter: MethodParameter): KClass<*>? =
        parameter.type.arguments.singleOrNull()?.type?.classifier as? KClass<*>

    private companion object {
        const val VALID = "jakarta.validation.Valid"
        val COLLECTIONS: Set<KClass<*>> = setOf(List::class, Collection::class, Iterable::class, Set::class)
        val NDJSON_TYPES = setOf("application/x-ndjson", "application/jsonl", "application/json-lines")
        const val MAX_LINE = 10 * 1024 * 1024
    }
}
