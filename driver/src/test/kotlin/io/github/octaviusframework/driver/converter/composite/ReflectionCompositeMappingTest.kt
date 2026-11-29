package io.github.octaviusframework.driver.converter.composite

import io.github.octaviusframework.annotation.PgName
import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.exception.MappingExceptionReason
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * How a registered class lines up with the attributes of its composite: by name, with a [PgName] standing in for
 * the property's own where the two differ, and a private constructor property and a private class counting like any
 * other. A private constructor is not called. A write needs a property for every attribute, and leaves out a
 * property with no attribute.
 *
 * The written side is read back attribute by attribute on the server, since a round trip alone would pass a
 * mapping that is wrong the same way in both directions.
 */
class ReflectionCompositeMappingTest : AbstractIntegrationTest() {

    data class Domicile(val street: String, val city: String)

    data class Freedman(
        val id: Int,
        @PgName("full_name") val name: String,
        @PgName("home_address") val address: Domicile
    )

    data class Informer(val cognomen: String, private val source: String)

    private data class Explorator(val cognomen: String, val province: String)

    data class Hostage private constructor(val cognomen: String, val origin: String) {
        companion object {
            fun of(cognomen: String, origin: String) = Hostage(cognomen, origin.uppercase())
        }
    }

    data class Provincia(val name: String, val governor: String)

    data class Municipium(val name: String, val magistrate: String? = null, val tribe: String = "Cornelia")

    override val schema = """
        CREATE TYPE domicile AS (street text, city text);
        CREATE TYPE freedman AS (id int, full_name text, home_address domicile);
        CREATE TYPE informer AS (cognomen text, source text);
        CREATE TYPE explorator AS (cognomen text, province text);
        CREATE TYPE hostage AS (cognomen text, origin text);
        CREATE TYPE provincia AS (name text, governor text, capital text);
        CREATE TYPE municipium AS (name text, magistrate text);
    """.trimIndent()

    @BeforeAll
    fun register() {
        openSession().use { s ->
            s.typeManager.registerAutoComposite<Domicile>("domicile")
            s.typeManager.registerAutoComposite<Freedman>("freedman")
            s.typeManager.registerAutoComposite<Informer>("informer")
            s.typeManager.registerAutoComposite<Explorator>("explorator")
            s.typeManager.registerAutoComposite<Hostage>("hostage")
            s.typeManager.registerAutoComposite<Provincia>("provincia")
            s.typeManager.registerAutoComposite<Municipium>("municipium")
        }
    }

    private val tiro = Freedman(15, "Marcus Tullius Tiro", Domicile("Via Sacra", "Roma"))

    @Test
    fun `a property under PgName reads from the attribute it names`() {
        val read = openSession().use {
            it.createNativeQuery("SELECT ROW(15, 'Marcus Tullius Tiro', ROW('Via Sacra', 'Roma')::domicile)::freedman")
                .fetchFieldStrict<Freedman>()
        }

        assertEquals(tiro, read)
    }

    @Test
    fun `a property under PgName is written to the attribute it names`() {
        val row = openSession().use {
            it.createNativeQuery("SELECT ($1).full_name AS name, (($1).home_address).city AS city, $1 AS back")
                .fetchRowStrict(tiro)
        }

        assertEquals("Marcus Tullius Tiro", row.get<String>("name"))
        assertEquals("Roma", row.get<String>("city"))
        assertEquals(tiro, row.get<Freedman>("back"))
    }

    @Test
    fun `a private constructor property is read and written like any other`() {
        val curius = Informer("Curius", "Fulvia")

        val row = openSession().use {
            it.createNativeQuery("SELECT ($1).source AS source, $1 AS back").fetchRowStrict(curius)
        }

        assertEquals("Fulvia", row.get<String>("source"))
        assertEquals(curius, row.get<Informer>("back"))
    }

    @Test
    fun `a private class is read and written like any other`() {
        val rufus = Explorator("Rufus", "Gallia")

        val read = openSession().use {
            it.createNativeQuery("SELECT $1").fetchFieldStrict<Explorator>(rufus)
        }

        assertEquals(rufus, read)
    }

    @Test
    fun `a class with a private constructor is written, and refused on reading by its name`() {
        val polybius = Hostage.of("Polybius", "Megalopolis")

        val row = openSession().use {
            it.createNativeQuery("SELECT ($1).origin AS origin, $1 AS back").fetchRowStrict(polybius)
        }

        assertEquals("MEGALOPOLIS", row.get<String>("origin"))
        val e = assertFailsWith<MappingException> { row.get<Hostage>("back") }
        assertEquals(MappingExceptionReason.CONVERSION_ERROR, e.reason)
        assertTrue(
            e.details.contains("${Hostage::class.qualifiedName} has a private primary constructor"),
            "Expected the class and its private constructor named, got: ${e.details}"
        )
    }

    @Test
    fun `an attribute the class has no property for is refused on writing`() {
        val e = assertFailsWith<MappingException> {
            openSession().use {
                it.createNativeQuery("SELECT $1").fetchFieldStrict<String>(Provincia("Africa", "Cato"))
            }
        }

        assertEquals(MappingExceptionReason.REQUIRED_ATTRIBUTE_MISSING, e.reason)
        assertEquals("capital", e.path.first())
    }

    @Test
    fun `a nullable property writes its NULL, and a property the type has no attribute for is left out`() {
        val row = openSession().use {
            it.createNativeQuery("SELECT ($1).name AS name, ($1).magistrate IS NULL AS unnamed, $1::text AS whole")
                .fetchRowStrict(Municipium("Arpinum"))
        }

        assertEquals("Arpinum", row.get<String>("name"))
        assertEquals(true, row.get<Boolean>("unnamed"))
        assertEquals("(Arpinum,)", row.get<String>("whole"))
    }
}
