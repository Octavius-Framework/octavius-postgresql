package io.github.octaviusframework.driver.converter.json

import io.github.octaviusframework.driver.type.isKnownOid

import io.github.octaviusframework.driver.converter.parameter.mapper.ParameterConverter
import io.github.octaviusframework.driver.converter.parameter.mapper.SerializationContext
import io.github.octaviusframework.driver.converter.result.mapper.DeserializationContext
import io.github.octaviusframework.driver.converter.result.mapper.ResultConverter
import io.github.octaviusframework.driver.type.PgStandardType
import io.github.octaviusframework.driver.type.PgType
import io.github.octaviusframework.driver.container.PgComposite
import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.exception.MappingExceptionReason
import io.github.octaviusframework.driver.type.withPgType
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.test.assertFailsWith
import kotlin.reflect.KType
import kotlin.reflect.typeOf

class JsonElementTest : AbstractIntegrationTest() {

    data class Dispatch(
        val id: Int,
        val report: JsonObject
    )

    data class SealedDispatch(
        val id: Int,
        val report: JsonObject
    )

    class DispatchResultConverter : ResultConverter<PgComposite, Dispatch> {
        override val supportedSourceClass = PgComposite::class
        override fun canConvert(sourceClass: kotlin.reflect.KClass<*>, expectedType: KType, sourceType: PgType, context: DeserializationContext): Boolean {
            return expectedType.classifier == Dispatch::class
        }

        private val jsonObjectType = typeOf<JsonObject>()

        override fun convert(
            source: PgComposite,
            expectedType: KType,
            sourceType: PgType,
            context: DeserializationContext
        ): Dispatch {
            return Dispatch(
                id = source.get("id"),
                report = context.convert(
                    source.get("report"),
                    jsonObjectType,
                    source.getAttributeOid("report")
                )
            )
        }
    }

    class DispatchParameterConverter : ParameterConverter<Dispatch> {
        override val supportedClass = Dispatch::class

        override fun convert(
            source: Dispatch,
            expectedOid: Int,
            context: SerializationContext
        ): Any {
            val composite = if (expectedOid.isKnownOid) {
                context.types.containers.createComposite(expectedOid)
            } else {
                context.types.containers.createComposite("dispatch")
            }
            composite["id"] = source.id
            composite["report"] = context.convert(source.report, composite.getAttributeOid("report"))
            return composite
        }
    }

    override val schema = """
        CREATE TABLE dispatches (id int PRIMARY KEY, data jsonb);
        CREATE TYPE dispatch AS (id int, report jsonb);
        CREATE DOMAIN report_json AS jsonb;
        CREATE TYPE sealed_dispatch AS (id int, report report_json);
    """.trimIndent()

    @Test
    fun `a JsonObject goes into a jsonb column and reads back`() {
        val conn = openSession()
        try {
            val inputJson = buildJsonObject {
                put("legio", JsonPrimitive("X Equestris"))
                put("cohortes", JsonPrimitive(10))
            }

            conn.createNamedQuery("INSERT INTO dispatches (id, data) VALUES (@id, @data)")
                .executeUpdate(mapOf("id" to 1, "data" to inputJson))

            val row = conn.createNamedQuery("SELECT data FROM dispatches WHERE id = @id")
                .fetchRowStrict(mapOf("id" to 1))

            val outputJson = row.get<JsonObject>("data")
            assertEquals("X Equestris", outputJson["legio"]?.let { (it as JsonPrimitive).content })
            assertEquals("10", outputJson["cohortes"]?.let { (it as JsonPrimitive).content })
        } finally {
            conn.close()
        }
    }

    @Test
    fun `a JsonObject inside a composite goes through hand-written converters`() {
        val conn = openSession()
        try {
            conn.reloadTypes()

            // Register hand-written converters for the composite
            conn.typeManager.registerResultConverter(DispatchResultConverter())
            conn.typeManager.registerParameterConverter(DispatchParameterConverter())

            val inputJson = buildJsonObject {
                put("outcome", JsonPrimitive("victoria"))
            }
            val holder = Dispatch(100, inputJson)

            val row = conn.createNamedQuery("SELECT @holder as res")
                .fetchRowStrict("holder" to holder)

            val outputHolder = row.get<Dispatch>("res")
            assertEquals(100, outputHolder.id)
            val outputJson = outputHolder.report
            assertEquals("victoria", (outputJson["outcome"] as JsonPrimitive).content)
        } finally {
            conn.close()
        }
    }

    @Test
    fun `a list of JsonObjects goes out as a jsonb array with no type stated`() {
        val conn = openSession()
        try {
            val list = listOf(
                buildJsonObject { put("castra", JsonPrimitive("Vetera")) },
                buildJsonObject { put("castra", JsonPrimitive("Mogontiacum")) }
            )

            // Pass the list with no explicit type; it should be inferred as jsonb[]
            val row = conn.createNamedQuery("SELECT @list as res")
                .fetchRowStrict("list" to list)

            val outputList = row.get<List<JsonObject>>("res")
            assertEquals(2, outputList.size)
            assertEquals("Vetera", outputList[0]["castra"]?.let { (it as JsonPrimitive).content })
            assertEquals("Mogontiacum", outputList[1]["castra"]?.let { (it as JsonPrimitive).content })
        } finally {
            conn.close()
        }
    }

    @Test
    fun `a JsonArray in a list is one element of the jsonb array, not a dimension of it`() {
        openSession().use { session ->
            val cohorts = JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2)))
            val none = JsonArray(emptyList())
            val legion = buildJsonObject { put("legio", JsonPrimitive("X Equestris")) }

            for (documents in listOf(listOf(cohorts, cohorts), listOf(none), listOf(none, cohorts), listOf(legion, cohorts))) {
                assertEquals(documents, session.createNativeQuery("SELECT $1").fetchField<List<JsonElement>>(documents))
                assertEquals(
                    documents,
                    session.createNativeQuery("SELECT d FROM UNNEST($1) d").fetchFields<JsonElement>(documents)
                )
            }

            val grid = listOf(listOf(cohorts, none), listOf(none, legion))
            assertEquals(grid, session.createNativeQuery("SELECT $1").fetchField<List<List<JsonElement>>>(grid))
        }
    }

    @Test
    fun `withPgType sends a JsonElement as json rather than jsonb`() {
        val conn = openSession()
        try {
            val inputJson = buildJsonObject {
                put("nuntius", JsonPrimitive("veni vidi vici"))
            }

            val row = conn.createNamedQuery("SELECT pg_typeof(@data)::text as type_name, @data as res")
                .fetchRowStrict("data" to inputJson.withPgType(PgStandardType.JSON))

            val typeName = row.get<String>("type_name")
            assertEquals("json", typeName)

            val outputJson = row.get<JsonElement>("res")
            assertEquals("veni vidi vici", (outputJson as JsonObject)["nuntius"]?.let { (it as JsonPrimitive).content })
        } finally {
            conn.close()
        }
    }

    @Test
    fun `a JsonObject is not parsed out of a text column`() {
        openSession().use { session ->
            val exception = assertFailsWith<MappingException> {
                session.createNativeQuery("""SELECT '{"legio": "X Equestris"}'::text""").fetchFieldStrict<JsonObject>()
            }
            assertEquals(MappingExceptionReason.NO_CONVERTER_FOUND, exception.reason)

            // The same text cast to jsonb reads.
            val cast = session.createNativeQuery("""SELECT '{"legio": "X Equestris"}'::text::jsonb""")
                .fetchFieldStrict<JsonObject>()
            assertEquals("X Equestris", (cast["legio"] as JsonPrimitive).content)
        }
    }

    @Test
    fun `a JsonObject reads from a domain over jsonb inside a composite and an array`() {
        openSession().use { session ->
            session.reloadTypes()
            session.typeManager.registerAutoComposite<SealedDispatch>()

            val dispatch = session.createNativeQuery("""SELECT ROW(1, '{"outcome": "victoria"}')::sealed_dispatch""")
                .fetchFieldStrict<SealedDispatch>()
            assertEquals("victoria", (dispatch.report["outcome"] as JsonPrimitive).content)

            val reports = session.createNativeQuery("""SELECT ARRAY['{"outcome": "victoria"}'::report_json]""")
                .fetchFieldStrict<List<JsonObject>>()
            assertEquals("victoria", (reports.single()["outcome"] as JsonPrimitive).content)
        }
    }
}
