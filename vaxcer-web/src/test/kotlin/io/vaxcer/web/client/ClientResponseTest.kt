package io.vaxcer.web.client

import io.vaxcer.web.error.BindingException
import io.vaxcer.web.http.HttpHeaders
import io.vaxcer.web.http.HttpMethod
import io.vaxcer.web.http.HttpStatus
import io.vaxcer.web.json.JacksonJsonCodec
import io.vaxcer.web.json.defaultJsonMapper
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class ClientResponseTest {
    private val uri = URI.create("https://example.test/count")
    private val codec = JacksonJsonCodec(defaultJsonMapper())

    private fun response(text: String) =
        ClientResponse(HttpMethod.GET, uri, HttpStatus.OK, HttpHeaders(), text.encodeToByteArray(), codec)

    @Test
    fun `a JSON type mismatch identifies the upstream request and preserves the decoding cause`() {
        val error = assertFailsWith<WebClientDecodingException> { response("\"unknown\"").body<Int>() }
        assertEquals(HttpMethod.GET, error.method)
        assertEquals(uri, error.uri)
        assertIs<BindingException>(error.cause)
        assertEquals(42, response("42").body<Int>())
    }

    @Test
    fun `an empty body can be read as text or discarded but cannot supply a JSON value`() {
        val empty = response("")
        assertEquals("", empty.body<String>())
        assertEquals(Unit, empty.body<Unit>())
        assertFailsWith<WebClientDecodingException> { empty.body<Int>() }
    }
}
