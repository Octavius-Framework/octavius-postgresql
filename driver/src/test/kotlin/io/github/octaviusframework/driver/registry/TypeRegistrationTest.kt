package io.github.octaviusframework.driver.registry

import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.identifier.CaseConvention
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.reflect.KClass
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A type name is registered for one class and a class under one type name, composites and enums alike: a value read
 * as `Any` and one written without its type stated each have one answer, which a second registration could only
 * replace.
 */
class TypeRegistrationTest {

    data class Address(val city: String, val street: String)
    data class Residence(val city: String, val street: String)
    class Milestone(val road: Int, val mile: Int)

    enum class Rank { Legatus, Tribunus }
    enum class Grade { Legatus, Tribunus }

    object Elsewhere {
        data class Address(val city: String, val street: String)
        enum class Rank { Legatus, Tribunus }
    }

    private val holder = CatalogHolder()
    private val types = TypeManager(holder)

    /** Runs [registration], which has to be refused naming each of [named] and leave the catalog as it was. */
    private fun assertRefused(vararg named: String, registration: () -> Unit) {
        val before = holder.catalog
        val ex = assertThrows<InvalidOperationException> { registration() }
        assertEquals(InvalidOperationExceptionReason.INVALID_ARGUMENT, ex.reason)
        for (name in named) assertTrue(ex.details!!.contains(name), ex.details)
        assertSame(before, holder.catalog)
    }

    private val KClass<*>.fullName get() = qualifiedName!!

    @Test
    fun `one type name for two classes is refused, telling two of one simple name apart`() {
        types.registerAutoComposite<Address>("address", "public")
        assertRefused { types.registerAutoComposite<Residence>("address", "public") }
        assertRefused(Address::class.fullName, Elsewhere.Address::class.fullName) {
            types.registerAutoComposite<Elsewhere.Address>("address", "public")
        }

        types.registerEnum<Rank>("rank", "public")
        assertRefused { types.registerEnum<Grade>("rank", "public") }
        assertRefused(Rank::class.fullName, Elsewhere.Rank::class.fullName) {
            types.registerEnum<Elsewhere.Rank>("rank", "public")
        }
    }

    @Test
    fun `one class under two type names is refused, a name with a schema and without one being two`() {
        types.registerAutoComposite<Address>("address", "public")
        assertRefused { types.registerAutoComposite<Address>("domicile", "public") }
        assertRefused { types.registerAutoComposite<Address>("address") }

        types.registerEnum<Rank>("rank", "public")
        assertRefused { types.registerEnum<Rank>("grade", "public") }
        assertRefused { types.registerEnum<Rank>("rank") }
    }

    @Test
    fun `one enum under one name with other conventions is refused`() {
        types.registerEnum<Rank>("rank", "public")
        assertRefused("SNAKE_CASE_UPPER", "SNAKE_CASE_LOWER") {
            types.registerEnum<Rank>("rank", "public", pgConvention = CaseConvention.SNAKE_CASE_LOWER)
        }
    }

    @Test
    fun `a composite class that is not a data class is refused by name`() {
        assertRefused("Milestone") { types.registerAutoComposite<Milestone>("milestone", "public") }
    }

    @Test
    fun `the same registration again changes nothing`() {
        types.registerAutoComposite<Address>("address", "public")
        types.registerEnum<Rank>("rank", "public")

        val before = holder.catalog
        types.registerAutoComposite<Address>("address", "public")
        types.registerEnum<Rank>("rank", "public")
        assertSame(before, holder.catalog)
    }
}
