package io.vaxcer.web.client

import io.vaxcer.runtime.currentRequestContextOrNull
import io.vaxcer.web.error.BindingException
import io.vaxcer.web.http.HttpHeader
import io.vaxcer.web.http.HttpHeaders
import io.vaxcer.web.http.HttpMethod
import io.vaxcer.web.http.HttpStatus
import io.vaxcer.web.json.JacksonJsonCodec
import io.vaxcer.web.json.JsonCodec
import io.vaxcer.web.json.defaultJsonMapper
import kotlinx.coroutines.future.await
import java.io.IOException
import java.lang.reflect.Type
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse.BodyHandlers
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import kotlin.reflect.javaType
import kotlin.reflect.typeOf
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration
import java.net.http.HttpClient as JdkHttpClient
import java.net.http.HttpRequest as JdkHttpRequest

public data class WebClientOptions(
    val connectTimeout: Duration = 5.seconds,
    /** Applies until the response headers arrive on JDK 25 or the full body arrives on JDK 26 and later. Override with [ClientRequest.timeout]. */
    val readTimeout: Duration = 30.seconds,
    /** Forwards the current request's `X-Request-Id` so logs can be correlated across services. */
    val propagateRequestId: Boolean = true,
    val followRedirects: Boolean = true,
)

/**
 * Nonblocking HTTP client. Its suspend calls allow the event loop to continue processing other work.
 * Share one instance to reuse its connection pool across threads.
 *
 * ```
 * val user = client.get("https://api.example.com/users/{id}", id).retrieve<User>()
 * val created = client.post("/users").body(CreateUser("kim")).retrieve<User>()
 * val maybe = client.get("/users/{id}", id).retrieveOrNull<User>()   // Returns null on 404.
 * ```
 */
public class WebClient private constructor(
    private val http: JdkHttpClient,
    private val owner: Boolean,
    public val baseUrl: String?,
    @PublishedApi internal val codec: JsonCodec,
    private val defaultHeaders: Map<String, String>,
    public val options: WebClientOptions,
) : AutoCloseable {

    /** Shares the connection pool and uses a different base URL. */
    public fun withBaseUrl(baseUrl: String): WebClient =
        WebClient(http, false, validateBaseUrl(baseUrl), codec, defaultHeaders, options)

    /** Shares the connection pool and adds the [name] header to every request, for example to send an authentication token. */
    public fun withHeader(name: String, value: String): WebClient =
        WebClient(http, false, baseUrl, codec, defaultHeaders + (name to value), options)

    public fun withHeader(header: HttpHeader, value: String): WebClient = withHeader(header.fieldName, value)

    /** Substitutes encoded [uriVariables] for path placeholders in declaration order. */
    public fun get(uri: String, vararg uriVariables: Any): ClientRequest = method(HttpMethod.GET, uri, *uriVariables)
    public fun post(uri: String, vararg uriVariables: Any): ClientRequest = method(HttpMethod.POST, uri, *uriVariables)
    public fun put(uri: String, vararg uriVariables: Any): ClientRequest = method(HttpMethod.PUT, uri, *uriVariables)
    public fun patch(uri: String, vararg uriVariables: Any): ClientRequest = method(HttpMethod.PATCH, uri, *uriVariables)
    public fun delete(uri: String, vararg uriVariables: Any): ClientRequest = method(HttpMethod.DELETE, uri, *uriVariables)
    public fun head(uri: String, vararg uriVariables: Any): ClientRequest = method(HttpMethod.HEAD, uri, *uriVariables)

    public fun method(method: HttpMethod, uri: String, vararg uriVariables: Any): ClientRequest {
        var index = 0
        val expanded = VARIABLE.replace(uri) {
            require(index < uriVariables.size) { "Missing value for {${it.groupValues[1]}} in '$uri'" }
            encodePath(uriVariables[index++].toString())
        }
        require(index == uriVariables.size) { "URI '$uri' has $index variables but received ${uriVariables.size} values" }
        return ClientRequest(this, method, expanded).apply { defaultHeaders.forEach { (k, v) -> header(k, v) } }
    }

    internal fun resolve(path: String): URI {
        if (path.startsWith("http://") || path.startsWith("https://")) return URI.create(path)
        val base = requireNotNull(baseUrl) { "An absolute URL is required when the client has no base URL: $path" }
        return URI.create(base.trimEnd('/') + "/" + path.trimStart('/'))
    }

    internal suspend fun send(request: ClientRequest): ClientResponse {
        val uri = request.uri()
        val builder = JdkHttpRequest.newBuilder(uri).timeout((request.timeout ?: options.readTimeout).toJavaDuration())
        request.headers.forEach { name, value -> builder.header(name, value) }
        if (options.propagateRequestId && REQUEST_ID !in request.headers) {
            currentRequestContextOrNull()?.let { builder.header(REQUEST_ID, it.requestId) }
        }
        val body = request.body
        builder.method(request.method.name, if (body == null) BodyPublishers.noBody() else BodyPublishers.ofByteArray(body))

        val response = try {
            // Cancelling the awaiting coroutine also cancels the request.
            http.sendAsync(builder.build(), BodyHandlers.ofByteArray()).await()
        } catch (e: HttpTimeoutException) {
            throw WebClientRequestException(request.method, uri, "Response timed out after ${request.timeout ?: options.readTimeout}", e)
        } catch (e: IOException) {
            throw WebClientRequestException(request.method, uri, e.message ?: e.javaClass.simpleName, e)
        }
        val headers = HttpHeaders.of()
        response.headers().map().forEach { (name, values) -> if (!name.startsWith(":")) values.forEach { headers.add(name, it) } }
        return ClientResponse(request.method, uri, HttpStatus.valueOf(response.statusCode()), headers, response.body() ?: EMPTY, codec)
    }

    /** Closes the connection pool only for its owner. Clients created by [withBaseUrl] share that pool. */
    override fun close() {
        if (owner) http.close()
    }

    override fun toString(): String = "WebClient(${baseUrl ?: "no base URL"})"

    public companion object {
        public const val REQUEST_ID: String = "X-Request-Id"
        private val VARIABLE = Regex("\\{([^}/]+)}")
        private val EMPTY = ByteArray(0)

        public fun create(
            baseUrl: String? = null,
            codec: JsonCodec = JacksonJsonCodec(defaultJsonMapper()),
            options: WebClientOptions = WebClientOptions(),
        ): WebClient {
            val http = JdkHttpClient.newBuilder()
                .connectTimeout(options.connectTimeout.toJavaDuration())
                .followRedirects(if (options.followRedirects) JdkHttpClient.Redirect.NORMAL else JdkHttpClient.Redirect.NEVER)
                .build()
            return WebClient(http, true, baseUrl?.let(::validateBaseUrl), codec, emptyMap(), options)
        }

        private fun validateBaseUrl(url: String): String {
            require(url.startsWith("http://") || url.startsWith("https://")) { "Base URL must start with http:// or https://: '$url'" }
            return url
        }

        internal fun encodePath(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")
        internal fun encodeQuery(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")
    }
}

/** A request under construction. Create one instance per request. */
public class ClientRequest internal constructor(
    private val client: WebClient,
    public val method: HttpMethod,
    private val path: String,
) {
    internal val headers: HttpHeaders = HttpHeaders.of()
    private val query = ArrayList<Pair<String, String>>()
    internal var body: ByteArray? = null
        private set
    internal var timeout: Duration? = null
        private set

    public fun header(name: String, value: String): ClientRequest = apply { headers[name] = value }
    public fun header(header: HttpHeader, value: String): ClientRequest = header(header.fieldName, value)

    /** Adds a query parameter. Omits null values and repeats the name for each element in a collection. */
    public fun query(name: String, value: Any?): ClientRequest = apply {
        when (value) {
            null -> Unit
            is Iterable<*> -> value.filterNotNull().forEach { query += name to it.toString() }
            is Array<*> -> value.filterNotNull().forEach { query += name to it.toString() }
            else -> query += name to value.toString()
        }
    }

    /** Sends the object as JSON. */
    public fun body(value: Any): ClientRequest = apply {
        body = client.codec.write(value)
        if (HttpHeaders.CONTENT_TYPE !in headers) headers[HttpHeaders.CONTENT_TYPE] = JsonCodec.CONTENT_TYPE
    }

    public fun body(bytes: ByteArray, contentType: String): ClientRequest = apply {
        body = bytes
        headers[HttpHeaders.CONTENT_TYPE] = contentType
    }

    public fun textBody(text: String, contentType: String = "text/plain; charset=utf-8"): ClientRequest =
        body(text.toByteArray(StandardCharsets.UTF_8), contentType)

    /** Overrides the response timeout for this request. */
    public fun timeout(timeout: Duration): ClientRequest = apply { this.timeout = timeout }

    internal fun uri(): URI {
        val base = client.resolve(path)
        if (query.isEmpty()) return base
        val encoded = query.joinToString("&") { (k, v) -> WebClient.encodeQuery(k) + "=" + WebClient.encodeQuery(v) }
        val separator = if (base.rawQuery == null) "?" else "&"
        return URI.create(base.toString() + separator + encoded)
    }

    /** Returns the response regardless of status. */
    public suspend fun exchange(): ClientResponse {
        if (HttpHeaders.ACCEPT !in headers) headers[HttpHeaders.ACCEPT] = "application/json, */*;q=0.5"
        return client.send(this)
    }

    /** Reads the body as [type]. Throws [WebClientResponseException] for non-2xx responses. */
    public suspend fun retrieve(type: Type): Any? = exchange().requireSuccess().bodyAs(type)

    public suspend inline fun <reified T> retrieve(): T {
        @OptIn(ExperimentalStdlibApi::class)
        @Suppress("UNCHECKED_CAST")
        return retrieve(typeOf<T>().javaType) as T
    }

    /** Returns null on 404. Other non-2xx responses raise [WebClientResponseException]. */
    public suspend fun retrieveOrNull(type: Type): Any? {
        val response = exchange()
        if (response.status.code == 404) return null
        return response.requireSuccess().bodyAs(type)
    }

    public suspend inline fun <reified T : Any> retrieveOrNull(): T? {
        @OptIn(ExperimentalStdlibApi::class)
        @Suppress("UNCHECKED_CAST")
        return retrieveOrNull(typeOf<T>().javaType) as T?
    }

    override fun toString(): String = "$method $path"
}

public class ClientResponse internal constructor(
    public val method: HttpMethod,
    public val uri: URI,
    public val status: HttpStatus,
    public val headers: HttpHeaders,
    public val body: ByteArray,
    private val codec: JsonCodec,
) {
    public val isSuccess: Boolean get() = status.code in 200..299

    public fun bodyAsString(): String = String(body, StandardCharsets.UTF_8)

    /**
     * Discards the body for `Unit`, returns text for `String` or bytes for `ByteArray`, and decodes other types as JSON.
     * Throws [WebClientDecodingException] if the response cannot supply the requested JSON value.
     */
    public fun bodyAs(type: Type): Any? = when (type) {
        Unit::class.java, Void::class.java, Void.TYPE -> Unit
        String::class.java -> bodyAsString()
        ByteArray::class.java -> body
        else -> {
            if (body.isEmpty()) throw WebClientDecodingException(method, uri, "Empty response body")
            try {
                codec.read(body, type)
            } catch (e: BindingException) {
                throw WebClientDecodingException(method, uri, "Cannot decode response body as ${type.typeName}", e)
            }
        }
    }

    public inline fun <reified T> body(): T {
        @OptIn(ExperimentalStdlibApi::class)
        @Suppress("UNCHECKED_CAST")
        return bodyAs(typeOf<T>().javaType) as T
    }

    public fun requireSuccess(): ClientResponse {
        if (!isSuccess) throw WebClientResponseException(method, uri, status, headers, bodyAsString())
        return this
    }

    override fun toString(): String = "$status ($method $uri)"
}

public open class WebClientException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** The response body could not be decoded as the requested type. */
public class WebClientDecodingException(
    public val method: HttpMethod,
    public val uri: URI,
    reason: String,
    cause: Throwable? = null,
) : WebClientException("$method $uri: $reason", cause)

/** Indicates that the client failed to receive a response, for example after a connection failure or timeout. */
public class WebClientRequestException(
    public val method: HttpMethod,
    public val uri: URI,
    reason: String,
    cause: Throwable,
) : WebClientException("$method $uri request failed: $reason", cause)

/** A non-2xx response. The message includes a preview of the response body. */
public class WebClientResponseException(
    public val method: HttpMethod,
    public val uri: URI,
    public val status: HttpStatus,
    public val headers: HttpHeaders,
    public val body: String,
) : WebClientException("$method $uri returned $status" + if (body.isBlank()) "" else ": ${body.take(300)}")
