package io.vaxcer.web.mvc

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import kotlin.reflect.full.memberFunctions
import kotlin.test.assertEquals

class MethodInvokerTest {
    open class Base {
        open fun page(index: Int = 1): String = "base"
    }

    class Controller : Base() {
        override fun page(index: Int): String = "page $index"
    }

    interface Lookup<T> {
        suspend fun find(value: T? = null): String
        suspend fun find(value: Int = 2): String = "number $value"
    }

    class StringLookup : Lookup<String> {
        override suspend fun find(value: String?): String {
            yield()
            return value ?: "no value"
        }
    }

    @Test
    fun `an override uses its parent default and dispatches to the child`() = runTest {
        val invoker = MethodInvoker(Controller(), Controller::page, false)

        assertEquals("page 1", invoker.invoke(arrayOf(ArgumentBinder.Missing)))
        assertEquals("page 3", invoker.invoke(arrayOf(3)))
    }

    @Test
    fun `a suspend override uses the default from its specialized interface method`() = runTest {
        val function = StringLookup::class.memberFunctions.single {
            it.name == "find" && it.parameters[1].type.classifier == String::class
        }
        val invoker = MethodInvoker(StringLookup(), function, false)

        assertEquals("no value", invoker.invoke(arrayOf(ArgumentBinder.Missing)))
        assertEquals("explicit", invoker.invoke(arrayOf("explicit")))
    }
}
