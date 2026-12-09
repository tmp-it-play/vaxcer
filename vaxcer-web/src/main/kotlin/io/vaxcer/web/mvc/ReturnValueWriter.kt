package io.vaxcer.web.mvc

import io.vaxcer.web.http.HttpHeaders
import io.vaxcer.web.http.HttpHeader
import io.vaxcer.web.http.HttpRequest
import io.vaxcer.web.http.HttpResponse
import io.vaxcer.web.http.HttpStatus
import io.vaxcer.web.http.ResponseEntity
import io.vaxcer.web.http.ServerSentEvent
import io.vaxcer.web.http.StandardHttpStatus
import io.vaxcer.web.error.ResponseStatusException
import io.vaxcer.web.json.JsonCodec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlin.reflect.KClass
import kotlin.reflect.KType

/**
 * Converts a handler return value into an HTTP response.
 *
 * - `HttpResponse` is returned directly.
 * - `ResponseEntity` supplies the status and headers. Its body follows the rules below.
 * - `Unit` or null produces an empty body.
 * - `String` uses text/plain, `ByteArray` uses application/octet-stream, and other values use JSON.
 * - `Flow<T>` streams the response in chunks.
 *   - [ServerSentEvent] elements default to SSE. Other flows also offer SSE and newline-delimited JSON.
 *   - The Accept header selects among the offered types. An explicit Content-Type limits the offer to that type.
 *   - `String` elements are sent as text/plain and `ByteArray` elements as raw bytes.
 *   - Other elements are streamed as a JSON array, starting with the opening bracket.
 */
internal class ReturnValueWriter(
    private val codec: JsonCodec,
    private val defaultStatus: HttpStatus,
    returnType: KType,
) {
    private val returnsUnit = returnType.classifier == Unit::class

    /** The element type X in `Flow<X>` or `ResponseEntity<Flow<X>>`. */
    private val elementType: KClass<*>? = run {
        val bodyType = if (returnType.classifier == ResponseEntity::class) {
            returnType.arguments.firstOrNull()?.type
        } else {
            returnType
        }
        if (bodyType?.classifier == Flow::class) bodyType.arguments.firstOrNull()?.type?.classifier as? KClass<*> else null
    }

    fun write(value: Any?, request: HttpRequest): HttpResponse = when {
        value is HttpResponse -> value
        value is ResponseEntity<*> -> body(value.body, value.status, value.headers.copy(), request)
        returnsUnit -> HttpResponse(defaultStatus)
        else -> body(value, defaultStatus, HttpHeaders(), request)
    }

    private fun body(value: Any?, status: HttpStatus, headers: HttpHeaders, request: HttpRequest): HttpResponse {
        if (value == null || value == Unit || status.code == 204 || status.code == 304) {
            return HttpResponse(status, headers)
        }
        if (value is Flow<*>) return stream(value, status, headers, request)
        val (contentType, bytes) = when (value) {
            is String -> TEXT to value.toByteArray(Charsets.UTF_8)
            is ByteArray -> OCTET to value
            else -> JsonCodec.CONTENT_TYPE to codec.write(value)
        }
        if (HttpHeaders.CONTENT_TYPE !in headers) headers[HttpHeaders.CONTENT_TYPE] = contentType
        return HttpResponse(status, headers, bytes)
    }

    private fun stream(source: Flow<*>, status: HttpStatus, headers: HttpHeaders, request: HttpRequest): HttpResponse {
        val declared = headers[HttpHeaders.CONTENT_TYPE]
        val offers = when {
            declared != null -> listOf(declared)
            elementType == ServerSentEvent::class -> listOf(SSE)
            elementType == String::class -> listOf(TEXT, SSE, NDJSON)
            elementType == ByteArray::class -> listOf(OCTET, SSE, NDJSON)
            else -> listOf(JsonCodec.CONTENT_TYPE, SSE, NDJSON)
        }
        val contentType = preferredStreamContentType(request.headers.getAll(HttpHeaders.ACCEPT), offers)
            ?: throw ResponseStatusException(StandardHttpStatus.NOT_ACCEPTABLE.httpStatus)
        val chunks = when (contentType.substringBefore(';').trim().lowercase()) {
            SSE -> {
                headers["Cache-Control"] = "no-cache"
                headers["X-Accel-Buffering"] = "no" // Disable nginx response buffering.
                source.map { sse(it) }
            }
            NDJSON -> source.map { codec.write(it) + NEWLINE }
            else -> when (elementType) {
                String::class -> source.map { (it as String).toByteArray(Charsets.UTF_8) }
                ByteArray::class -> source.map { it as ByteArray }
                else -> jsonArray(source)
            }
        }
        headers[HttpHeaders.CONTENT_TYPE] = contentType
        val vary = headers.getAll(HttpHeader.VARY).flatMap { it.split(',') }.map { it.trim() }
        if (vary.none { it == "*" || it.equals(HttpHeaders.ACCEPT, ignoreCase = true) }) {
            headers.add(HttpHeader.VARY, HttpHeaders.ACCEPT)
        }
        return HttpResponse(status, headers, stream = chunks)
    }

    private fun jsonArray(source: Flow<*>): Flow<ByteArray> = flow {
        var first = true
        source.collect { item ->
            emit((if (first) OPEN else COMMA) + codec.write(item))
            first = false
        }
        emit(if (first) EMPTY_ARRAY else CLOSE)
    }

    private fun sse(item: Any?): ByteArray {
        val event = item as? ServerSentEvent<*> ?: ServerSentEvent(item)
        val out = StringBuilder()
        event.comment?.lines()?.forEach { out.append(':').append(it).append('\n') }
        event.id?.let { out.append("id:").append(it.singleLine()).append('\n') }
        event.event?.let { out.append("event:").append(it.singleLine()).append('\n') }
        event.retry?.let { out.append("retry:").append(it.inWholeMilliseconds).append('\n') }
        event.data?.let { data ->
            val text = if (data is String) data else String(codec.write(data), Charsets.UTF_8)
            text.lines().forEach { out.append("data:").append(it).append('\n') }
        }
        out.append('\n')
        return out.toString().toByteArray(Charsets.UTF_8)
    }

    private fun String.singleLine() = replace('\n', ' ').replace('\r', ' ')

    private companion object {
        const val TEXT = "text/plain; charset=UTF-8"
        const val OCTET = "application/octet-stream"
        const val SSE = "text/event-stream"
        const val NDJSON = "application/x-ndjson"
        val NEWLINE = byteArrayOf('\n'.code.toByte())
        val OPEN = "[".toByteArray()
        val COMMA = ",".toByteArray()
        val CLOSE = "]".toByteArray()
        val EMPTY_ARRAY = "[]".toByteArray()
    }
}
