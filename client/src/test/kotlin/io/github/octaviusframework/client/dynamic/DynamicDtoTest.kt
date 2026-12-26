package io.github.octaviusframework.client.dynamic

import io.github.octaviusframework.annotation.PgEnumType
import io.github.octaviusframework.annotation.PgName
import io.github.octaviusframework.client.AbstractClientIntegrationTest
import io.github.octaviusframework.client.OctaviusClient
import io.github.octaviusframework.driver.container.PgComposite
import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.exception.MappingExceptionReason
import io.github.octaviusframework.driver.type.withPgType
import io.github.octaviusframework.serializer.octaviusJson
import io.github.octaviusframework.type.BigDecimal
import io.github.octaviusframework.type.datetime.DISTANT_FUTURE
import io.github.octaviusframework.type.datetime.MAX
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Covers `dynamic_dto` end to end: one column holding several unrelated shapes, written from Kotlin and built
 * in SQL, and read back as the classes registered for them.
 */
class DynamicDtoTest : AbstractClientIntegrationTest() {

    sealed interface Benefit

    @Serializable
    data class LandGrant(val province: String, val iugera: Int) : Benefit

    @Serializable
    data class MilitaryPension(val legion: String, val annual: Int) : Benefit

    @Serializable
    data class Citation(val text: String)

    /** Without the annotation every class above has. */
    data class Unmarked(val iugera: Int)

    /** Two-word properties, keyed differently by the default Json and by one keyed by the Kotlin names. */
    @Serializable
    data class Stipend(val provinceName: String, val annualAmount: Int)

    /** One key named by hand and one converted, as the driver names a composite's attributes. */
    @Serializable
    data class Proconsul(@PgName("gov") val governorName: String, val provinceName: String)

    /** Labels are `SNAKE_CASE_UPPER` in the database and `PascalCase` here, which is what the defaults assume. */
    @PgEnumType(name = "magistrature")
    enum class Magistrature { Quaestor, Aedile, Praetor, Consul }

    /** Registered late, to prove the module is read per conversion and not composed once at startup. */
    @PgEnumType(name = "legion_status")
    enum class LegionStatus { Garrisoned, OnMarch, InBattle }

    /** No `@Serializable` on either enum, and no serializer written by hand: `@Contextual` is the whole of it. */
    @Serializable
    data class Appointment(@Contextual val office: Magistrature) : Benefit

    @Serializable
    data class Deployment(@Contextual val status: LegionStatus) : Benefit

    /**
     * The two types whose JSON form is not their column form. Neither encodes at all under a stock `Json`:
     * `BigDecimal` has no serializer, and `@Contextual` finds nothing for `LocalDate` either.
     */
    @Serializable
    data class TributeAssessment(
        val province: String,
        @Contextual val denarii: BigDecimal,
        @Contextual val until: LocalDate
    ) : Benefit

    /** A `time` that can be `24:00:00`, which a stock `Json` cannot read. */
    @Serializable
    data class Vigil(@Contextual val until: LocalTime) : Benefit

    data class Decorated(val id: Int, val name: String, val award: LandGrant)

    data class Awarded(val id: Int, val name: String, val awards: List<LandGrant>)

    data class Archived(val id: Int, val record: Benefit)

    /** Registered as nothing, and every property can go without a value, so a reflective read would succeed. */
    data class Colonia(val province: String? = null, val iugera: Int = 0)

    override val schema = "CREATE TYPE public.magistrature AS ENUM ('QUAESTOR', 'AEDILE', 'PRAETOR', 'CONSUL')"

    @BeforeAll
    fun setUp() {
        // Created after the pool was built, so the catalogue the driver read when it connected lacks the type
        // until the reload. Run twice, because the DDL claims to be safe run twice.
        db.rawQuery(DYNAMIC_DTO_DDL).execute()
        db.rawQuery(DYNAMIC_DTO_DDL).execute()
        db.execute { reloadTypes() }

        db.dynamicTypes.register<LandGrant>("land_grant")
        db.dynamicTypes.register<MilitaryPension>("military_pension")
        db.dynamicTypes.register<Citation>("citation")
        db.dynamicTypes.register<Stipend>("stipend")
        db.dynamicTypes.register<Proconsul>("proconsul")
        db.dynamicTypes.register<TributeAssessment>("tribute_assessment")
        db.dynamicTypes.register<Vigil>("vigil")
        db.dynamicTypes.register<Appointment>("appointment")
        db.dynamicTypes.register<Deployment>("deployment")

        // After the client was built, which is the only order there is: a client is constructed before
        // anything is registered on it.
        db.execute { typeManager.registerEnum<Magistrature>("magistrature") }

        db.rawQuery(
            """
            CREATE TABLE dyn_veterans (
                id       SERIAL PRIMARY KEY,
                name     TEXT NOT NULL,
                benefit  public.dynamic_dto,
                benefits public.dynamic_dto[],
                office   public.magistrature
            );
            CREATE TABLE dyn_grants (
                veteran_id INT  NOT NULL,
                province   TEXT NOT NULL,
                iugera     INT  NOT NULL
            );
            CREATE TABLE dyn_archives (
                id          SERIAL PRIMARY KEY,
                record_type TEXT  NOT NULL,
                payload     JSONB NOT NULL
            )
            """.trimIndent()
        ).execute()
    }

    @BeforeEach
    fun clearTable() {
        db.rawQuery("TRUNCATE dyn_veterans, dyn_grants, dyn_archives RESTART IDENTITY").execute()
    }

    // Unwrapped, which is what the default mode makes possible and what nearly every test here goes through.
    // Wrapping is covered on its own below.
    private fun record(name: String, benefit: Any) {
        db.insertInto("dyn_veterans").values(listOf("name", "benefit"))
            .executeUpdate("name" to name, "benefit" to benefit)
    }

    // --- The round trip ---------------------------------------------------------------------------

    @Test
    fun `one column holds several shapes and reads back as their common supertype`() {
        // This is what a COMPOSITE cannot do: the column's shape is decided per row, not per schema.
        record("Marcus", LandGrant("Gallia Narbonensis", 120))
        record("Lucius", MilitaryPension("X Fretensis", 900))
        record("Gaius", LandGrant("Hispania", 40))

        val benefits = db.select("benefit").from("dyn_veterans").orderBy("id")
            .fetchFields<Benefit>()

        assertEquals(
            listOf(
                LandGrant("Gallia Narbonensis", 120),
                MilitaryPension("X Fretensis", 900),
                LandGrant("Hispania", 40)
            ),
            benefits
        )
    }

    @Test
    fun `a value built in SQL reads back the same way`() {
        // Nothing about the read path needs the value to have come from Kotlin: SQL naming the type and
        // building the payload is the whole contract, which is what makes ad-hoc projections work.
        val benefit = db.rawQuery(
            "SELECT dynamic_dto('land_grant', jsonb_build_object('province', @p, 'iugera', @i))"
        ).fetchFieldStrict<Benefit>("p" to "Britannia", "i" to 75)

        assertEquals(LandGrant("Britannia", 75), benefit)
    }

    @Test
    fun `the raw form is still reachable, as a container or a Map of the composite's own attributes`() {
        record("Marcus", LandGrant("Gallia Narbonensis", 120))
        val raw = db.select("benefit").from("dyn_veterans").fetchFieldStrict<PgComposite>()

        assertEquals("land_grant", raw.get<String>("type_name"))
        // The payload comes back as the text the column holds, so it is JSON and it parses.
        assertEquals(
            "Gallia Narbonensis",
            Json.parseToJsonElement(raw.get<String>("data_payload")).jsonObject.getValue("province").jsonPrimitive.content
        )

        val asMap = db.select("benefit").from("dyn_veterans").fetchFieldStrict<Map<String, Any?>>()
        assertEquals(setOf("type_name", "data_payload"), asMap.keys)
        assertEquals("land_grant", asMap["type_name"])
    }

    // --- Where else it goes -----------------------------------------------------------------------

    @Test
    fun `several shapes in one array column come back as a list of their supertype`() {
        val benefits = listOf(LandGrant("Gallia Narbonensis", 120), MilitaryPension("X Gemina", 300))
        db.insertInto("dyn_veterans").values(listOf("name", "benefits"))
            .executeUpdate("name" to "Marcus", "benefits" to benefits)

        val asSupertype: List<Benefit> = db.select("benefits").from("dyn_veterans").fetchFieldStrict()
        val asAny: List<Any> = db.select("benefits").from("dyn_veterans").fetchFieldStrict()

        assertEquals(benefits, asSupertype)
        assertEquals(benefits, asAny)
    }

    @Test
    fun `an object built in the projection lands in a property`() {
        db.rawQuery("INSERT INTO dyn_veterans (name) VALUES ('Marcus'), ('Gaius')").execute()
        db.rawQuery("INSERT INTO dyn_grants VALUES (2, 'Asia', 7)").execute()

        val decorated = db.rawQuery(
            """
            SELECT v.id, v.name,
                   dynamic_dto('land_grant', jsonb_build_object('province', g.province, 'iugera', g.iugera)) AS award
            FROM dyn_veterans v JOIN dyn_grants g ON g.veteran_id = v.id
            """
        ).fetchObjects<Decorated>()

        assertEquals(listOf(Decorated(2, "Gaius", LandGrant("Asia", 7))), decorated)
    }

    @Test
    fun `an array built in the projection is a list property, children and parent in one query`() {
        db.rawQuery("INSERT INTO dyn_veterans (name) VALUES ('Marcus'), ('Gaius'), ('Sine Praemio')").execute()
        db.rawQuery("INSERT INTO dyn_grants VALUES (1, 'Gallia', 120), (1, 'Hispania', 40), (2, 'Asia', 7)").execute()

        val awarded = db.rawQuery(
            """
            SELECT v.id, v.name,
                   ARRAY(
                       SELECT dynamic_dto('land_grant', jsonb_build_object('province', g.province, 'iugera', g.iugera))
                       FROM dyn_grants g WHERE g.veteran_id = v.id ORDER BY g.province
                   ) AS awards
            FROM dyn_veterans v ORDER BY v.id
            """
        ).fetchObjects<Awarded>()

        assertEquals(
            listOf(
                Awarded(1, "Marcus", listOf(LandGrant("Gallia", 120), LandGrant("Hispania", 40))),
                Awarded(2, "Gaius", listOf(LandGrant("Asia", 7))),
                Awarded(3, "Sine Praemio", emptyList())
            ),
            awarded
        )
    }

    @Test
    fun `plain columns take the type apart on the way in and put it back together on the way out`() {
        val benefits = listOf(LandGrant("Gallia Narbonensis", 120), MilitaryPension("X Gemina", 300))
        db.rawQuery("INSERT INTO dyn_archives (record_type, payload) SELECT type_name, data_payload FROM UNNEST(@records)")
            .executeUpdate("records" to benefits)
        db.rawQuery("INSERT INTO dyn_archives (record_type, payload) SELECT (@r).type_name, (@r).data_payload")
            .executeUpdate("r" to LandGrant("Asia", 7))

        // Stored as nothing but text and jsonb, which is the point: the table reads without the type.
        assertEquals(
            listOf("land_grant", "military_pension", "land_grant"),
            db.select("record_type").from("dyn_archives").orderBy("id").fetchFields<String>()
        )

        val archived = db.rawQuery("SELECT id, dynamic_dto(record_type, payload) AS record FROM dyn_archives ORDER BY id")
            .fetchObjects<Archived>()

        assertEquals(
            listOf(
                Archived(1, LandGrant("Gallia Narbonensis", 120)),
                Archived(2, MilitaryPension("X Gemina", 300)),
                Archived(3, LandGrant("Asia", 7))
            ),
            archived
        )
    }

    @Test
    fun `inside an anonymous record, however deep, each one reads as its class`() {
        // The anonymous record of the driver's ComplexDataTest without dynamic_dto, which the driver
        // does not know: a record read as a map hands every value to the chain as Any, and that is enough for each
        // discriminator to be resolved where it sits - beside an enum, in a nested record, in an array, in a
        // record in an array.
        val grant = "dynamic_dto('land_grant', jsonb_build_object('province', 'Asia', 'iugera', 7))"
        val pension = "dynamic_dto('military_pension', jsonb_build_object('legion', 'X Fretensis', 'annual', 900))"

        val rec = db.rawQuery(
            """
            SELECT ROW(
                'plain', 'insanity'::text,
                'office', 'PRAETOR'::magistrature,
                'benefit', $grant,
                'nested', ROW(
                    'appointment', dynamic_dto('appointment', jsonb_build_object('office', 'CONSUL')),
                    'benefits', ARRAY[$grant, $pension]
                ),
                'rows', ARRAY[
                    ROW('id', 1, 'benefit', $pension),
                    ROW('id', 2, 'benefit', NULL::public.dynamic_dto)
                ]::record[]
            )
            """
        ).fetchFieldStrict<Map<String, Any?>>()

        assertEquals("insanity", rec["plain"])
        assertEquals(Magistrature.Praetor, rec["office"])
        assertEquals(LandGrant("Asia", 7), rec["benefit"])

        @Suppress("UNCHECKED_CAST")
        val nested = rec["nested"] as Map<String, Any?>
        assertEquals(Appointment(Magistrature.Consul), nested["appointment"])
        assertEquals(listOf(LandGrant("Asia", 7), MilitaryPension("X Fretensis", 900)), nested["benefits"])

        @Suppress("UNCHECKED_CAST")
        val rows = rec["rows"] as List<Map<String, Any?>>
        assertEquals(listOf(mapOf("id" to 1, "benefit" to MilitaryPension("X Fretensis", 900)), mapOf("id" to 2, "benefit" to null)), rows)
    }

    @Test
    fun `and as the key of that map, it is its class as well`() {
        // A record read as a map converts its keys through the chain too, against the key type asked for - so
        // a key can be a dynamic_dto, and what it becomes is an object with equals, which a map can look up.
        val grant = "dynamic_dto('land_grant', jsonb_build_object('province', 'Asia', 'iugera', 7))"
        val pension = "dynamic_dto('military_pension', jsonb_build_object('legion', 'X Gemina', 'annual', 300))"

        val byBenefit = db.rawQuery("SELECT ROW($grant, 1, $pension, 2)").fetchFieldStrict<Map<Benefit, Int>>()
        assertEquals(mapOf(LandGrant("Asia", 7) to 1, MilitaryPension("X Gemina", 300) to 2), byBenefit)
        assertEquals(1, byBenefit[LandGrant("Asia", 7)])

        val both = db.rawQuery("SELECT ROW($grant, $pension)").fetchFieldStrict<Map<Any, Any?>>()
        assertEquals(mapOf<Any, Any?>(LandGrant("Asia", 7) to MilitaryPension("X Gemina", 300)), both)
    }

    //---------------------------------------------------PAYLOAD KEYS---------------------------------------------------

    @Test
    fun `a payload is keyed as a composite is, by PgName or the property name in snake_case`() {
        val proconsul = Proconsul("Quintus Cicero", "Asia")
        db.insertInto("dyn_veterans").values(listOf("name", "benefit"))
            .executeUpdate("name" to "Lucius", "benefit" to proconsul)

        assertEquals(
            "Quintus Cicero",
            db.select("(benefit).data_payload ->> 'gov'").from("dyn_veterans").fetchFieldStrict<String>()
        )
        assertEquals(
            "Asia",
            db.select("(benefit).data_payload ->> 'province_name'").from("dyn_veterans").fetchFieldStrict<String>()
        )
        assertEquals(
            proconsul,
            db.rawQuery("SELECT to_dynamic_dto('proconsul', p) FROM (SELECT @g AS gov, @p AS province_name) p")
                .fetchFieldStrict<Proconsul>("g" to "Quintus Cicero", "p" to "Asia")
        )
    }

    // --- A different Json, for one query --------------------------------------------------------------

    @Test
    fun `a Json given to one query reads and writes payloads keyed its way, and the client's own refuses them`() {
        val camelCased = db.rawQuery("SELECT dynamic_dto('stipend', jsonb_build_object('provinceName', @p, 'annualAmount', @a))")
        val binding = arrayOf<Pair<String, Any?>>("p" to "Aegyptus", "a" to 500)
        assertFailsWith<MappingException> { camelCased.fetchFieldStrict<Stipend>(*binding) }
        assertEquals(
            Stipend("Aegyptus", 500),
            camelCased.registerResultConverter(db.dynamicTypes.resultConverter(octaviusJson)).fetchFieldStrict<Stipend>(*binding)
        )

        db.insertInto("dyn_veterans").values(listOf("name", "benefit"))
            .registerParameterConverter(db.dynamicTypes.parameterConverter(octaviusJson))
            .executeUpdate("name" to "Lucius", "benefit" to Stipend("Cyrenaica", 220))
        assertEquals(
            "Cyrenaica",
            db.select("(benefit).data_payload ->> 'provinceName'").from("dyn_veterans").fetchFieldStrict<String>()
        )
    }

    // --- Types JSON does not carry --------------------------------------------------------------------

    @Test
    fun `a decimal is a JSON number in the payload, at full precision`() {
        // 20 significant digits are past what a Double carries
        val assessment = TributeAssessment("Aegyptus", BigDecimal("12345678901234567890.99"), LocalDate(44, 3, 15))
        record("Marcus", assessment)

        assertEquals(assessment, db.select("benefit").from("dyn_veterans").fetchFieldStrict<TributeAssessment>())
        val stored = db.rawQuery(
            """
            SELECT jsonb_typeof(d) AS kind, (d #>> '{}')::numeric AS denarii
            FROM (SELECT (benefit).data_payload -> 'denarii' FROM dyn_veterans) t(d)
            """
        ).fetchRowStrict()
        assertEquals("number", stored.get<String>("kind"))
        assertEquals(assessment.denarii, stored.get<BigDecimal>("denarii"))
    }

    @Test
    fun `a date is in the payload what PostgreSQL writes it as, so it casts back and reads back`() {
        val written = mapOf(
            LocalDate.DISTANT_FUTURE to "infinity",
            LocalDate(10000, 1, 2) to "10000-01-02",
            LocalDate(5874897, 12, 31) to "5874897-12-31",
            // ISO counts through a year zero and PostgreSQL counts BC from one
            LocalDate(-1, 1, 2) to "0002-01-02 BC",
            LocalDate(-4712, 1, 1) to "4713-01-01 BC"
        )
        for ((date, text) in written) {
            clearTable()
            val assessment = TributeAssessment("Aegyptus", BigDecimal("1"), date)
            record("Marcus", assessment)

            val until = "(benefit).data_payload ->> 'until'"
            val stored = db.select("$until AS written", "($until)::date = @d AS same").from("dyn_veterans")
                .fetchRowStrict("d" to date)
            assertEquals(text, stored.get<String>("written"))
            // Against the driver's own binary encoding of the same value, which is the column's answer.
            assertEquals(true, stored.get<Boolean>("same"), text)
            assertEquals(assessment, db.select("benefit").from("dyn_veterans").fetchFieldStrict<TributeAssessment>())
        }
    }

    @Test
    fun `the end of the day is the same value in a payload as in a time column`() {
        // The column reads 24:00:00 as LocalTime.MAX and writes it back as 24:00:00, and a payload built from that
        // column has to read the same.
        assertEquals(LocalTime.MAX, db.rawQuery("SELECT '24:00:00'::time").fetchFieldStrict<LocalTime>())
        assertEquals(
            true,
            db.rawQuery("SELECT @t = '24:00:00'::time").fetchFieldStrict<Boolean>("t" to LocalTime.MAX)
        )
        assertEquals(
            Vigil(LocalTime.MAX),
            db.rawQuery("SELECT to_dynamic_dto('vigil', v) FROM (SELECT '24:00:00'::time AS until) v")
                .fetchFieldStrict<Vigil>()
        )

        // Written back, it is PostgreSQL's spelling and not 23:59:59.999999999, which a cast would round to the
        // same time but no reader of the text would recognise.
        record("Marcus", Vigil(LocalTime.MAX))
        assertEquals(
            "24:00:00",
            db.select("(benefit).data_payload ->> 'until'").from("dyn_veterans").fetchFieldStrict<String>()
        )
    }

    // --- Enums, under the labels they were registered with ---------------------------------------------

    @Test
    fun `an enum in a payload carries the label the enum column holds, and reads back from it`() {
        db.insertInto("dyn_veterans").values(listOf("name", "benefit", "office"))
            .executeUpdate(
                "name" to "Marcus",
                "benefit" to Appointment(Magistrature.Praetor),
                "office" to Magistrature.Praetor
            )
        val stored = db.select("(benefit).data_payload ->> 'office' AS payload", "office::text AS label")
            .from("dyn_veterans").fetchRowStrict()
        assertEquals("PRAETOR", stored.get<String>("payload"))
        assertEquals("PRAETOR", stored.get<String>("label"))

        // Built in SQL, where only a serializer that knows the conventions turns CONSUL back into Consul.
        val read = db.rawQuery("SELECT dynamic_dto('appointment', jsonb_build_object('office', @o))")
            .fetchFieldStrict<Appointment>("o" to Magistrature.Consul)
        assertEquals(Appointment(Magistrature.Consul), read)
    }

    @Test
    fun `an enum registered after the first query still takes effect`() {
        // The reason the module is resolved per conversion rather than composed when the client was built:
        // this write goes through a Json that did not exist when the one above ran.
        record("Marcus", Appointment(Magistrature.Aedile))
        assertEquals(1, db.select("count(*)").from("dyn_veterans").fetchFieldStrict<Long>())

        db.execute { typeManager.registerEnum<LegionStatus>("legion_status") }
        record("Lucius", Deployment(LegionStatus.OnMarch))

        assertEquals(
            "ON_MARCH",
            db.select("(benefit).data_payload ->> 'status'").from("dyn_veterans").where("name = @n")
                .fetchFieldStrict<String>("n" to "Lucius")
        )
    }

    @Test
    fun `a client that registered no dynamic type at all still hands out the module`() {
        // It reads the driver's registry, which a dynamic type happens to be the usual way of reaching - but
        // the case this exists for is a jsonb column written through the driver, where there is no
        // dynamic_dto anywhere.
        OctaviusClient.fromDataSource(dataSource).use { fresh ->
            val api = Json { serializersModule = fresh.dynamicTypes.enumSerializers }

            assertEquals("""{"office":"CONSUL"}""", api.encodeToString(Appointment(Magistrature.Consul)))
        }
    }

    // --- What it refuses --------------------------------------------------------------------------

    @Test
    fun `a payload under an unknown name, or one its class does not fit, is refused naming the type`() {
        val triumph = assertFailsWith<MappingException> {
            db.rawQuery("SELECT dynamic_dto('triumph', jsonb_build_object('x', 1))").fetchFieldStrict<Benefit>()
        }
        assertTrue(triumph.details.contains("'triumph'"), triumph.details)

        val halfFilled = assertFailsWith<MappingException> {
            db.rawQuery("SELECT dynamic_dto('land_grant', jsonb_build_object('province', 'Gallia'))").fetchFieldStrict<Benefit>()
        }
        assertTrue(halfFilled.details.contains("land_grant"), halfFilled.details)
    }

    @Test
    fun `a value of one class asked for as another is refused naming both, before its payload is read`() {
        // The payload has no iugera, so it would not decode as a LandGrant either.
        val grant = db.rawQuery("SELECT dynamic_dto('land_grant', jsonb_build_object('province', 'Gallia'))")

        val registered = assertFailsWith<MappingException> { grant.fetchFieldStrict<MilitaryPension>() }.details
        assertTrue(registered.contains("LandGrant") && registered.contains("not a MilitaryPension"), registered)

        // Colonia is registered as nothing, and is not built from the composite's own attributes instead.
        val unregistered = assertFailsWith<MappingException> { grant.fetchFieldStrict<Colonia>() }.details
        assertTrue(unregistered.contains("LandGrant") && unregistered.contains("Colonia"), unregistered)
    }

    @Test
    fun `an unregistered class sent as a dynamic_dto points at the fix, and a value none could be registered for does not`() {
        data class Unregistered(val x: Int)

        fun refusal(benefit: Any): MappingException =
            assertFailsWith<MappingException> { record("Marcus", benefit.withPgType("dynamic_dto", "public")) }
                .also { assertEquals(MappingExceptionReason.NO_CONVERTER_FOUND, it.reason) }

        val unregistered = refusal(Unregistered(1)).details
        assertTrue(unregistered.contains("Unregistered") && unregistered.contains("register"), unregistered)

        val text = refusal("a land grant").details
        assertTrue(text.contains("String cannot be written as public.dynamic_dto"), text)
        assertFalse(text.contains("register<String>"), text)
    }

    @Test
    fun `a class that is not Serializable is refused by name, however it is registered`() {
        for (register in listOf(
            { db.dynamicTypes.register<Unmarked>("unmarked") },
            { db.dynamicTypes.register(Unmarked::class, "unmarked") }
        )) {
            val thrown = assertFailsWith<InvalidOperationException> { register() }
            assertEquals(InvalidOperationExceptionReason.INVALID_ARGUMENT, thrown.reason)
            assertTrue(thrown.details!!.contains("Unmarked"), thrown.details)
        }
    }
}
