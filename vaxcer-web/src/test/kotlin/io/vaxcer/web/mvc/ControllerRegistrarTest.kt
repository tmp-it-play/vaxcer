package io.vaxcer.web.mvc

import io.vaxcer.runtime.BlockingDispatcher
import io.vaxcer.web.annotation.Blocking
import io.vaxcer.web.annotation.GetMapping
import io.vaxcer.web.annotation.PathVariable
import io.vaxcer.web.http.HttpHeaders
import io.vaxcer.web.http.HttpMethod
import io.vaxcer.web.http.HttpRequest
import io.vaxcer.web.http.HttpResponse
import io.vaxcer.web.http.ResponseEntity
import io.vaxcer.web.json.JacksonJsonCodec
import io.vaxcer.web.json.defaultJsonMapper
import io.vaxcer.web.routing.Router
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class ControllerRegistrarTest {
    private val registrar = ControllerRegistrar(Router(), JacksonJsonCodec(defaultJsonMapper()))

    class WrongPathVariable {
        @GetMapping("/items/{id}")
        fun get(@PathVariable itemId: Long) = itemId
    }

    @Test
    fun `rejects a path variable absent from the route`() {
        val error = assertFailsWith<IllegalStateException> { registrar.register(WrongPathVariable()) }
        assertContains(error.message.orEmpty(), "{itemId}")
    }

    class Unknown
    class UnbindableParameter {
        @GetMapping("/items")
        fun get(unknown: Unknown) = unknown.toString()
    }

    @Test
    fun `rejects parameters without a binder`() {
        val error = assertFailsWith<IllegalStateException> { registrar.register(UnbindableParameter()) }
        assertContains(error.message.orEmpty(), "unknown")
    }

    @Blocking
    class StreamingController {
        var finished = 0

        @GetMapping("/flow")
        fun chunks() = flow {
            assertSame(BlockingDispatcher.dispatcher, currentCoroutineContext()[ContinuationInterceptor])
            try {
                emit("item".encodeToByteArray())
                awaitCancellation()
            } finally {
                finished++
            }
        }

        @GetMapping("/entity")
        fun entity() = ResponseEntity.ok(chunks())

        @GetMapping("/raw")
        fun raw() = HttpResponse.stream(chunks())
    }

    @Test
    fun `blocking stream producers run on workers and stop when collection ends`() = runTest {
        val controller = StreamingController()
        val collector = currentCoroutineContext()[ContinuationInterceptor]
        val request = object : HttpRequest {
            override val method = HttpMethod.GET
            override val path = "/"
            override val headers = HttpHeaders()
            override val queryParameters = emptyMap<String, List<String>>()
            override val pathVariables = emptyMap<String, String>()
            override val body = byteArrayOf()
        }
        for (route in registrar.register(controller)) {
            val response = route.handler.handle(request)
            requireNotNull(response.stream).take(1).collect { chunk ->
                assertSame(collector, currentCoroutineContext()[ContinuationInterceptor])
                assertEquals("item", chunk.decodeToString())
            }
        }
        assertEquals(3, controller.finished)
    }
}
