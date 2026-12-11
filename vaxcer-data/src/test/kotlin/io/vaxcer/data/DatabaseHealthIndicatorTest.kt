package io.vaxcer.data

import io.mockk.every
import io.mockk.mockk
import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ValidationDepth
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactive.asPublisher
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

class DatabaseHealthIndicatorTest {
    @Test
    fun `when validation is cancelled then the check releases the connection`() = runBlocking {
        val validating = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val connection = mockk<Connection>()
        every { connection.validate(ValidationDepth.REMOTE) } returns flow<Boolean> {
            validating.complete(Unit)
            awaitCancellation()
        }.asPublisher()
        every { connection.close() } returns flow<Void> { released.complete(Unit) }.asPublisher()
        val factory = mockk<ConnectionFactory> { every { create() } returns flowOf(connection).asPublisher() }
        val database = mockk<Database> { every { connectionFactory } returns factory }

        val check = launch { DatabaseHealthIndicator(database).check() }
        validating.await()
        check.cancelAndJoin()

        assertTrue(released.isCompleted)
    }
}
