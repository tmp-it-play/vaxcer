package io.vaxcer.data

import io.r2dbc.spi.ValidationDepth
import io.vaxcer.core.health.Health
import io.vaxcer.core.health.HealthIndicator
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.reactive.awaitFirstOrNull
import kotlinx.coroutines.reactive.awaitSingle
import kotlinx.coroutines.withContext

/** Reports DOWN when the pool cannot supply a connection that passes remote validation. */
internal class DatabaseHealthIndicator(private val database: Database) : HealthIndicator {
    override val name: String = "database"

    override suspend fun check(): Health {
        val connection = database.connectionFactory.create().awaitSingle()
        try {
            val valid = connection.validate(ValidationDepth.REMOTE).awaitSingle()
            return if (valid) Health.up() else Health.down(mapOf("reason" to "validation failed"))
        } finally {
            withContext(NonCancellable) { connection.close().awaitFirstOrNull() }
        }
    }
}
