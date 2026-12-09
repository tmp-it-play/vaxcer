package io.vaxcer.web.client

import io.vaxcer.web.annotation.PathVariable
import io.vaxcer.web.annotation.RequestBody
import io.vaxcer.web.annotation.RequestHeader
import io.vaxcer.web.annotation.RequestMapping
import io.vaxcer.web.annotation.RequestParam
import io.vaxcer.web.annotation.resolveMapping
import io.vaxcer.web.annotation.resolveName
import io.vaxcer.web.http.HttpMethod
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.lang.reflect.Type
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.reflect.KClass
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.jvm.javaMethod
import kotlin.reflect.jvm.javaType

/**
 * Declares an HTTP client interface using controller annotations. Interfaces in scanned packages are registered as Vaxels.
 *
 * ```
 * @HttpClient(url = "\${services.user.url}")
 * interface UserClient {
 *     @GetMapping("/users/{id}")
 *     suspend fun find(@PathVariable id: Long): User?          // Returns null on 404.
 *
 *     @PostMapping("/users")
 *     suspend fun create(@RequestBody request: CreateUser): User
 * }
 * ```
 *
 * Declare all methods as suspend functions. The return type determines how the response is handled:
 * - A non-null value requires a 2xx status. Other statuses raise [WebClientResponseException].
 * - A nullable value returns null on 404.
 * - `Unit` discards the response body.
 * - [ClientResponse] returns the full response for any status.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class HttpClient(
    /** Base URL. Supports property placeholders such as `${services.user.url}`. */
    val url: String,
    /** Vaxel name. Defaults to the interface name with a lowercase first letter. */
    val name: String = "",
)

public object HttpInterfaceClients {
    /** Implements the [type] interface. Invalid method declarations fail during creation. */
    public fun <T : Any> create(type: KClass<T>, client: WebClient): T {
        require(type.java.isInterface) { "${type.qualifiedName} is not an interface" }
        val prefix = type.findAnnotation<RequestMapping>()?.path.orEmpty()
        val calls = type.members.filterIsInstance<KFunction<*>>()
            .filter { it.javaMethod?.declaringClass?.isInterface == true && it.javaMethod?.declaringClass != Any::class.java }
            .associate { function -> function.javaMethod!! to MethodCall.of(type, function, prefix) }
        val handler = Handler(type, client, calls)
        return type.java.cast(Proxy.newProxyInstance(type.java.classLoader, arrayOf(type.java), handler))
    }

    private class Handler(
        private val type: KClass<*>,
        private val client: WebClient,
        private val calls: Map<Method, MethodCall>,
    ) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            if (method.declaringClass == Any::class.java) {
                return when (method.name) {
                    "toString" -> "HttpClient(${type.simpleName}, ${client.baseUrl})"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.get(0)
                    else -> throw UnsupportedOperationException(method.name)
                }
            }
            val call = calls[method] ?: throw UnsupportedOperationException("${type.simpleName}.${method.name}")
            val arguments = args!!
            @Suppress("UNCHECKED_CAST")
            val continuation = arguments.last() as Continuation<Any?>
            val values = arguments.copyOfRange(0, arguments.size - 1)
            // Resume the suspend function using its last argument, the continuation.
            val block: suspend () -> Any? = { call.execute(client, values) }
            return block.startCoroutineUninterceptedOrReturn(continuation)
        }
    }

    private sealed interface Arg {
        data class Path(val name: String) : Arg
        data class Query(val name: String) : Arg
        data class Header(val name: String) : Arg
        data object Body : Arg
    }

    private class MethodCall(
        private val method: HttpMethod,
        private val path: String,
        private val args: List<Arg>,
        private val returnType: Type,
        private val kind: Kind,
    ) {
        enum class Kind { BODY, NULLABLE_BODY, UNIT, RESPONSE }

        suspend fun execute(client: WebClient, values: Array<out Any?>): Any? {
            var resolvedPath = path
            args.forEachIndexed { i, arg ->
                if (arg is Arg.Path) {
                    val value = requireNotNull(values[i]) { "Path variable {${arg.name}} cannot be null" }
                    resolvedPath = resolvedPath.replace("{${arg.name}}", WebClient.encodePath(value.toString()))
                }
            }
            val request = client.method(method, resolvedPath)
            args.forEachIndexed { i, arg ->
                val value = values[i]
                when (arg) {
                    is Arg.Path -> Unit
                    is Arg.Query -> request.query(arg.name, value)
                    is Arg.Header -> if (value != null) request.header(arg.name, value.toString())
                    Arg.Body -> if (value != null) request.body(value)
                }
            }
            return when (kind) {
                Kind.RESPONSE -> request.exchange()
                Kind.UNIT -> { request.exchange().requireSuccess(); Unit }
                Kind.NULLABLE_BODY -> request.retrieveOrNull(returnType)
                Kind.BODY -> request.retrieve(returnType)
            }
        }

        companion object {
            fun of(type: KClass<*>, function: KFunction<*>, prefix: String): MethodCall {
                val where = "${type.simpleName}.${function.name}"
                require(function.isSuspend) {
                    "$where: @HttpClient methods must be suspend functions to avoid blocking a thread while waiting for the response"
                }
                val mapping = function.resolveMapping { throw IllegalArgumentException("$where: $it") }
                    ?: throw IllegalArgumentException("$where: missing a mapping annotation such as @GetMapping or @PostMapping")
                val method = mapping.methods.singleOrNull()
                    ?: throw IllegalArgumentException("$where: specify exactly one HTTP method in @RequestMapping")
                val fullPath = joinPath(prefix, mapping.path)
                val args = function.parameters.filter { it.kind == KParameter.Kind.VALUE }.map { argument(where, it) }
                require(args.count { it == Arg.Body } <= 1) { "$where: only one @RequestBody parameter is allowed" }
                val declared = Regex("\\{([^}]+)}").findAll(fullPath).map { it.groupValues[1] }.toSet()
                val bound = args.filterIsInstance<Arg.Path>().map { it.name }.toSet()
                require(declared == bound) { "$where: variables $declared in path '$fullPath' do not match @PathVariable parameters $bound" }

                val returns = function.returnType
                val classifier = returns.classifier
                val kind = when {
                    classifier == Unit::class -> Kind.UNIT
                    classifier == ClientResponse::class -> Kind.RESPONSE
                    returns.isMarkedNullable -> Kind.NULLABLE_BODY
                    else -> Kind.BODY
                }
                return MethodCall(method, fullPath, args, returns.javaType, kind)
            }

            private fun argument(where: String, parameter: KParameter): Arg {
                val name = parameter.name ?: "arg${parameter.index}"
                parameter.findAnnotation<PathVariable>()?.let { return Arg.Path(it.name.ifEmpty { name }) }
                parameter.findAnnotation<RequestParam>()?.let { return Arg.Query(it.name.ifEmpty { name }) }
                parameter.findAnnotation<RequestHeader>()?.let { return Arg.Header(it.resolveName(name)) }
                parameter.findAnnotation<RequestBody>()?.let { return Arg.Body }
                throw IllegalArgumentException(
                    "$where: annotate parameter '$name' with @PathVariable, @RequestParam, @RequestHeader, or @RequestBody",
                )
            }

            private fun joinPath(prefix: String, path: String): String {
                val joined = "/" + listOf(prefix, path).map { it.trim('/') }.filter { it.isNotEmpty() }.joinToString("/")
                return joined
            }
        }
    }
}
