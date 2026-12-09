package io.vaxcer.web.http

import io.vaxcer.web.annotation.RequestHeader
import io.vaxcer.web.annotation.resolveName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class HttpHeaderTest {
    @Test
    fun `reads and writes the same header using enum and string names`() {
        val headers = HttpHeaders()
        headers[HttpHeader.SET_COOKIE] = "first=1"
        headers.add("set-cookie", "second=2")
        assertEquals("first=1", headers["Set-Cookie"])
        assertEquals(listOf("first=1", "second=2"), headers.getAll(HttpHeader.SET_COOKIE))
        headers.remove(HttpHeader.SET_COOKIE)
        assertFalse("Set-Cookie" in headers)
        assertFailsWith<IllegalArgumentException> { headers[HttpHeader.PARAMETER_NAME] }
    }

    @Test
    fun `distinguishes enum header names from explicit and inferred strings`() {
        assertEquals("Authorization", RequestHeader(header = HttpHeader.AUTHORIZATION).resolveName("token"))
        assertEquals("X-Tenant", RequestHeader("X-Tenant").resolveName("tenant"))
        assertEquals("xTenantId", RequestHeader("xTenantId").resolveName("xTenantId"))
        assertEquals("x-tenant-id", RequestHeader().resolveName("xTenantId"))
        assertFailsWith<IllegalArgumentException> { RequestHeader("X-Tenant", HttpHeader.HOST).resolveName("host") }
    }
}
