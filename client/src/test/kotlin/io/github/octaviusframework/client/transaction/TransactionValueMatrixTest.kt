package io.github.octaviusframework.client.transaction

import io.github.octaviusframework.client.AbstractClientIntegrationTest
import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.exception.MappingExceptionReason
import io.github.octaviusframework.driver.exception.OctaviusException
import io.github.octaviusframework.driver.row.Row
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Every kind of [TransactionValue] against every shape of result a step terminal can produce.
 *
 * A handle stands for one thing, the result typed as its terminal declared it, and everything read out of a
 * result is read in `map { }` over that type. What is pinned here is what runs: that each shape resolves, that
 * the driver can then send it, and what happens where it cannot. Reaching for a column of something that has
 * none does not compile, so it is not among these.
 */
class TransactionValueMatrixTest : AbstractClientIntegrationTest() {

    data class Probe(val id: Int, val name: String, val amount: Int)

    /** The same shape with no type registered for it. */
    data class Unregistered(val id: Int, val name: String, val amount: Int)

    /** Registered against `public.tv_rank`, which is what makes a converter claim that column. */
    enum class Rank { Legatus, Tribunus }

    override val schema = """
        CREATE TABLE tv_probe (
            id     SERIAL PRIMARY KEY,
            name   TEXT NOT NULL,
            amount INT  NOT NULL
        );
        CREATE TABLE tv_sink (
            id     SERIAL PRIMARY KEY,
            name   TEXT,
            amount INT
        );
        CREATE TYPE public.tv_probe_t AS (id int, name text, amount int);
        CREATE TYPE public.tv_rank AS ENUM ('LEGATUS', 'TRIBUNUS');
        CREATE TABLE tv_shapes (id SERIAL PRIMARY KEY, rank public.tv_rank, doc jsonb);
    """.trimIndent()

    @BeforeAll
    fun registerRank() {
        db.execute { typeManager.registerEnum<Rank>("tv_rank", "public") }
    }

    @BeforeEach
    fun seed() {
        db.rawQuery("TRUNCATE tv_sink, tv_probe, tv_shapes RESTART IDENTITY").execute()
        db.insertInto("tv_probe").values(listOf("name", "amount"))
            .executeUpdate("name" to "Gallia", "amount" to 300)
        db.insertInto("tv_probe").values(listOf("name", "amount"))
            .executeUpdate("name" to "Hispania", "amount" to 250)
        db.insertInto("tv_probe").values(listOf("name", "amount"))
            .executeUpdate("name" to "Britannia", "amount" to 100)
    }

    /** A step over all three probe rows, for the terminals that return many. */
    private fun probeAll(plan: TransactionPlan) =
        with(plan) { select("id", "name", "amount").from("tv_probe").orderBy("id").asStep() }

    /** A step over one probe row, for the terminals that insist on exactly one. */
    private fun probeOne(plan: TransactionPlan) =
        with(plan) { select("id", "name", "amount").from("tv_probe").where("id = 1").asStep() }

    /**
     * Adds a producing step, then a step that binds [use] of it and hands the bound value straight back.
     *
     * Passing the value through the server and reading it again is what says it really resolved *and* that
     * the driver could send it - a resolution nothing can bind is not a usable one.
     *
     * [H] is what the producing step's terminal declared, so [use] gets a handle carrying that type and can
     * reach into the result as ordinary Kotlin.
     */
    private inline fun <reified R, H> throughParameter(
        producer: TransactionPlan.() -> StepHandle<H>,
        sql: String = "SELECT @v AS v",
        use: (StepHandle<H>) -> Any?
    ): R {
        val plan = TransactionPlan()
        val source = plan.producer()
        val sink = with(plan) { rawQuery(sql).asStep().fetchFieldStrict<R>("v" to use(source)) }
        return db.executeTransactionPlan(plan)[sink]
    }

    // --- The handle, by what the terminal produced -------------------------------------------------

    @Test
    fun `value carries a scalar, a count from executeUpdate, and a list, which binds as an array`() {
        val scalar: Int = throughParameter(
            producer = { select("amount").from("tv_probe").where("id = 1").asStep().fetchFieldStrict<Int>() },
            use = { it }
        )
        assertEquals(300, scalar)

        val list: Long = throughParameter(
            producer = { select("amount").from("tv_probe").orderBy("id").asStep().fetchFields<Int>() },
            sql = "SELECT count(*) FROM unnest(@v) AS x",
            use = { it }
        )
        assertEquals(3L, list)

        val count: Long = throughParameter(
            producer = {
                update("tv_probe").setValues(listOf("amount")).where("true")
                    .asStep().executeUpdate("amount" to 1)
            },
            use = { it }
        )
        assertEquals(3L, count)
    }

    @Test
    fun `value on a row, a map or an unregistered class is refused naming what it could not send`() {
        fun refusal(run: () -> Unit) = assertFailsWith<OctaviusException> { run() }.getDetailedMessage()!!

        val row = refusal { throughParameter<Any?, Row>({ probeOne(this).fetchRowStrict() }) { it } }
        assertTrue(row.contains("Row"), row)

        val map = refusal {
            throughParameter<Any?, Map<String, Any?>>({ probeOne(this).fetchObjectStrict<Map<String, Any?>>() }) { it }
        }
        assertTrue(map.contains("Map"), map)

        val unregistered = refusal {
            throughParameter<Any?, Unregistered>({ probeOne(this).fetchObjectStrict<Unregistered>() }) { it }
        }
        assertTrue(unregistered.contains("Unregistered"), unregistered)
    }

    @Test
    fun `value on an object step binds where its class is a registered composite, and map takes a property of any`() {
        db.execute { typeManager.registerAutoComposite<Probe>("tv_probe_t", "public") }
        val whole: String = throughParameter(
            producer = { probeOne(this).fetchObjectStrict<Probe>() },
            sql = "SELECT (@v).name AS v",
            use = { it }
        )
        assertEquals("Gallia", whole)

        val property: String = throughParameter(
            producer = { probeOne(this).fetchObjectStrict<Unregistered>() },
            use = { handle -> handle.map { probe -> probe.name } }
        )
        assertEquals("Gallia", property)
    }

    // --- map(), which is how a row-shaped result is reached into -----------------------------------

    @Test
    fun `map reaches into a row, one that may be missing and a list of them, and nests`() {
        val column: String = throughParameter(
            producer = { probeOne(this).fetchRowStrict() },
            use = { handle -> handle.map { row -> row.get<String>("name") } }
        )
        assertEquals("Gallia", column)

        val nullable: String = throughParameter(
            producer = { probeOne(this).fetchRow() },
            use = { handle -> handle.map { row -> row!!.get<String>("name") } }
        )
        assertEquals("Gallia", nullable)

        val nested: Int = throughParameter(
            producer = { probeAll(this).fetchRows() },
            use = { handle -> handle.map { rows -> rows.size }.map { size -> size * 10 } }
        )
        assertEquals(30, nested)

        // The column is asked for at Int, so what comes out is a List<Int>, which the driver sends as an int array.
        val gathered: Long = throughParameter(
            producer = { probeAll(this).fetchRows() },
            sql = "SELECT count(*) FROM tv_probe WHERE id = ANY(@v)",
            use = { handle -> handle.map { rows -> rows.map { row -> row.get<Int>("id") } } }
        )
        assertEquals(3L, gathered)
    }

    // --- spread(), which fills a slot with parameters rather than with one -------------------------

    @Test
    fun `spread puts a map's entries into parameters of their own`() {
        val plan = TransactionPlan()
        val source = probeOne(plan).fetchObjectStrict<Map<String, Any?>>()
        with(plan) {
            insertInto("tv_sink").values(listOf("name", "amount"))
                .asStep().executeUpdate(source.spread())
        }
        db.executeTransactionPlan(plan)

        assertEquals(
            Probe(1, "Gallia", 300),
            db.select("id", "name", "amount").from("tv_sink").fetchObjectStrict<Probe>()
        )
    }

    @Test
    fun `two spreads in one step each bring their own entries`() {
        // Each spread files itself under a key of its own, so neither takes the other's place.
        val plan = TransactionPlan()
        val source = probeOne(plan).fetchObjectStrict<Map<String, Any?>>()
        with(plan) {
            insertInto("tv_sink").values(listOf("name", "amount")).asStep().executeUpdate(
                source.map { mapOf("name" to it["name"]) }.spread(),
                source.map { mapOf("amount" to it["amount"]) }.spread()
            )
        }
        db.executeTransactionPlan(plan)

        assertEquals(
            Probe(1, "Gallia", 300),
            db.select("id", "name", "amount").from("tv_sink").fetchObjectStrict<Probe>()
        )
    }

    @Test
    fun `spread comes after map, which is how a row is picked and an entry dropped or overwritten on the way`() {
        // The mark is on the parameter slot rather than on the value in it, so everything ordinary Kotlin
        // does to a map can be done first.
        val plan = TransactionPlan()
        val source = probeAll(plan).fetchObjects<Map<String, Any?>>()
        with(plan) {
            insertInto("tv_sink").values(listOf("name", "amount")).asStep().executeUpdate(
                source.map { rows -> rows[2] - "id" + ("amount" to 7) }.spread()
            )
        }
        db.executeTransactionPlan(plan)
        assertEquals(
            Probe(1, "Britannia", 7),
            db.select("id", "name", "amount").from("tv_sink").fetchObjectStrict<Probe>()
        )
    }

    @Test
    fun `an entry and another parameter under one name go to the one written later`() {
        val plan = TransactionPlan()
        val source = probeOne(plan).fetchObjectStrict<Map<String, Any?>>()
        val dearer = source.map { row -> row + ("amount" to 900) }
        with(plan) {
            fun sink() = insertInto("tv_sink").values(listOf("name", "amount")).asStep()
            sink().executeUpdate(source.spread(), "amount" to 7)
            sink().executeUpdate("amount" to 7, source.spread())
            sink().executeUpdate(source.spread(), dearer.spread())
            sink().executeUpdate(dearer.spread(), source.spread())
        }
        db.executeTransactionPlan(plan)

        assertEquals(
            listOf(7, 300, 900, 300),
            db.select("amount").from("tv_sink").orderBy("id").fetchFields<Int>()
        )
    }

    @Test
    fun `the map's value type is the terminal's to choose, and the spread carries what it made`() {
        // The terminal decides what the columns are converted to. At Any? this jsonb column is a JsonElement,
        // which goes back out as jsonb and a text column refuses; asked for as String no converter claims it
        // and the codec's own text arrives, which the text column takes.
        db.rawQuery("INSERT INTO tv_shapes (rank, doc) VALUES ('LEGATUS', '{\"a\": 1}')").execute()

        val plan = TransactionPlan()
        val source = with(plan) {
            rawQuery("SELECT doc AS name FROM tv_shapes").asStep().fetchObjectStrict<Map<String, String>>()
        }
        with(plan) {
            insertInto("tv_sink").values(listOf("name"))
                .asStep().executeUpdate(source.spread())
        }
        db.executeTransactionPlan(plan)

        assertTrue(
            db.select("name").from("tv_sink").fetchFieldStrict<String>().contains("\"a\""),
            "the text the codec produced, not a JsonElement the converters made"
        )
    }

    // --- Value and Transformed ---------------------------------------------------------------------

    @Test
    fun `a plain value and a wrapped known one resolve to themselves`() {
        val plan = TransactionPlan()
        val sinks = with(plan) {
            listOf(42, 42.toTransactionValue()).map { rawQuery("SELECT @v AS v").asStep().fetchFieldStrict<Int>("v" to it) }
        }
        val results = db.executeTransactionPlan(plan)
        assertEquals(listOf(42, 42), sinks.map { results[it] })
    }

    // --- What a value looks like when it is carried between steps -----------------------------------

    @Test
    fun `an enum and a jsonb column carry between steps, type and all`() {
        // These are the two that would not, were the codec's own output carried: an enum's label and a jsonb
        // document are both Strings, and a parameter's type is declared from its Kotlin class, so both would
        // go back out as `text` and be refused by the column they came from. Map<String, Any?> asks the
        // result converters what each column is instead, and what they produce - the enum, a JsonElement -
        // has a parameter converter that names its own PostgreSQL type.
        db.rawQuery("INSERT INTO tv_shapes (rank, doc) VALUES ('LEGATUS', '{\"a\": 1}')").execute()

        val plan = TransactionPlan()
        val source = with(plan) {
            select("rank", "doc").from("tv_shapes").asStep().fetchObjectStrict<Map<String, Any?>>()
        }
        with(plan) {
            insertInto("tv_shapes").values(listOf("rank", "doc"))
                .asStep().executeUpdate(source.spread())
        }
        db.executeTransactionPlan(plan)

        assertEquals(
            2L,
            db.rawQuery("SELECT count(*) FROM tv_shapes WHERE rank = 'LEGATUS' AND doc = '{\"a\": 1}'")
                .fetchFieldStrict<Long>()
        )
        assertEquals(
            listOf(Rank.Legatus, Rank.Legatus),
            db.select("rank").from("tv_shapes").orderBy("id").fetchFields<Rank>()
        )
    }

    // --- What the caller's own code does ------------------------------------------------------------

    @Test
    fun `a transformation that throws is a MappingException naming the step, the parameter and which map it was`() {
        // A lambda has no name to report and the parameter is the same in both, so the number is the whole of
        // what separates two maps of one chain.
        fun failureOf(chain: (StepHandle<Row>) -> TransactionValue<Int>): MappingException {
            val plan = TransactionPlan()
            val source = probeOne(plan).fetchRowStrict()
            with(plan) {
                insertInto("tv_sink").values(listOf("amount"))
                    .asStep().executeUpdate("amount" to chain(source))
            }
            return assertFailsWith<MappingException> { db.executeTransactionPlan(plan) }
        }

        val first = failureOf { it.map { row -> row.get<String>("name").toInt() }.map { n -> n + 1 } }
        for (named in listOf("Step 1 of the plan", "'amount'", "map #1 over step 0")) {
            assertTrue(first.details.contains(named), first.details)
        }
        assertIs<NumberFormatException>(first.cause, "what was actually thrown has to survive as the cause")

        val second = failureOf { it.map { row -> row.get<Int>("amount") }.map { n -> listOf<Int>()[n] } }
        assertTrue(second.details.contains("'amount'") && second.details.contains("map #2"), second.details)
        assertIs<IndexOutOfBoundsException>(second.cause)

        assertEquals(0L, db.rawQuery("SELECT count(*) FROM tv_sink").fetchFieldStrict<Long>())
    }

    @Test
    fun `a transformation throwing an OctaviusException is passed through as it is`() {
        val plan = TransactionPlan()
        val source = probeOne(plan).fetchRowStrict()
        with(plan) {
            insertInto("tv_sink").values(listOf("amount")).asStep().executeUpdate(
                "amount" to source.map<Row, Any?> {
                    throw InvalidOperationException(
                        InvalidOperationExceptionReason.INVALID_ARGUMENT,
                        details = "raised by the caller's own code"
                    )
                }
            )
        }

        val thrown = assertFailsWith<InvalidOperationException> { db.executeTransactionPlan(plan) }
        assertEquals("raised by the caller's own code", thrown.details)
        // Passed through as it was thrown, and told where it was thrown from: the path is on the whole
        // hierarchy, so this says as much about where it happened as a MappingException does.
        assertEquals(listOf("step 1", "parameter 'amount'", "map #1"), thrown.path.asReversed())
    }

    @Test
    fun `a driver failure inside a transformation arrives as the driver raised it, with the step on its path`() {
        val plan = TransactionPlan()
        val source = probeOne(plan).fetchRowStrict()
        with(plan) {
            insertInto("tv_sink").values(listOf("name"))
                .asStep().executeUpdate("name" to source.map { it.get<String>("tribute") })
        }
        val thrown = assertFailsWith<MappingException> { db.executeTransactionPlan(plan) }
        assertEquals(MappingExceptionReason.COLUMN_NOT_FOUND, thrown.reason)
        assertTrue(thrown.getDetailedMessage()!!.contains("tribute"), thrown.getDetailedMessage()!!)
        assertEquals(listOf("step 1", "parameter 'name'", "map #1"), thrown.path.asReversed().take(3))
    }

    // --- Handles across plans ----------------------------------------------------------------------

    @Test
    fun `a handle from another plan is refused before the transaction is opened, wrapped or spread as it may be`() {
        val other = TransactionPlan()
        val row = probeOne(other).fetchRowStrict()
        val map = probeOne(other).fetchObjectStrict<Map<String, Any?>>()

        val foreign = listOf<TransactionPlan.() -> Unit>(
            {
                insertInto("tv_sink").values(listOf("name")).asStep()
                    .executeUpdate("name" to row.map { it.get<String>("name") }.map { it.uppercase() })
            },
            { insertInto("tv_sink").values(listOf("name", "amount")).asStep().executeUpdate(map.spread()) }
        )
        for (step in foreign) {
            // A step ahead of it, which would leave its row behind if anything ran
            val plan = TransactionPlan().apply {
                insertInto("tv_sink").values(listOf("name")).asStep().executeUpdate("name" to "Roma")
                step()
            }
            val thrown = assertFailsWith<InvalidOperationException> { db.executeTransactionPlan(plan) }
            assertEquals(InvalidOperationExceptionReason.INVALID_ARGUMENT, thrown.reason)
            assertTrue(thrown.details!!.contains("not a step of"), thrown.details)
            assertTrue(thrown.path.isEmpty(), "refused by validation, not by the executor partway through")
        }
    }

    @Test
    fun `a step whose query cannot render is refused before anything runs, and says which step`() {
        val plan = TransactionPlan()
        with(plan) { insertInto("tv_sink").values(listOf("name")).asStep().executeUpdate("name" to "Gallia") }
        // An UPDATE with no WHERE never renders, and until now that surfaced only once step 1 had inserted.
        with(plan) { update("tv_sink").setValues(listOf("name")).asStep().executeUpdate("name" to "Roma") }

        val thrown = assertFailsWith<OctaviusException> { db.executeTransactionPlan(plan) }
        assertTrue(thrown.getDetailedMessage()!!.contains("Step 1"), thrown.getDetailedMessage()!!)
        assertEquals(0L, db.rawQuery("SELECT count(*) FROM tv_sink").fetchFieldStrict<Long>())
    }

    // --- Saying which step, and which map ----------------------------------------------------------

    /** A merged plan whose last step maps a result produced by a step of the plan that was merged in. */
    private fun mergedPlan(): TransactionPlan {
        val head = TransactionPlan()
        with(head) { insertInto("tv_sink").values(listOf("name")).asStep().executeUpdate("name" to "Roma") }
        with(head) { insertInto("tv_sink").values(listOf("name")).asStep().executeUpdate("name" to "Ostia") }

        val tail = TransactionPlan()
        val source = probeOne(tail).fetchRowStrict()
        with(tail) {
            insertInto("tv_sink").values(listOf("amount"))
                .asStep().executeUpdate("amount" to source.map { it.get<String>("name").toInt() })
        }

        // The source is step 0 of tail; after this merge it is step 2 of head.
        head.addPlan(tail)
        return head
    }

    @Test
    fun `a failure and describe number a step by where it sits in the merged plan`() {
        val described = mergedPlan().describe()
        assertTrue(described.startsWith("TransactionPlan, 4 steps"), described)
        assertTrue(described.contains("@amount <- step 2.map(#1)"), described)

        val thrown = assertFailsWith<MappingException> { db.executeTransactionPlan(mergedPlan()) }
        assertTrue(thrown.details.contains("Step 3 of the plan"), thrown.details)
        assertTrue(thrown.details.contains("over step 2"), thrown.details)
    }

    // --- describe() ---------------------------------------------------------------------------------

    @Test
    fun `describe gives every step its index, its SQL and where each parameter comes from`() {
        val plan = TransactionPlan()
        val source = probeOne(plan).fetchRowStrict()
        with(plan) {
            insertInto("tv_sink").values(listOf("name", "amount")).asStep().executeUpdate(
                "name" to "Roma",
                "amount" to source.map { it.get<Int>("amount") }.map { it * 2 }
            )
        }

        val described = plan.describe()

        assertTrue(described.startsWith("TransactionPlan, 2 steps"), described)
        assertTrue(described.contains("step 0"), described)
        assertTrue(described.contains("tv_probe"), described)
        assertTrue(described.contains("@amount <- step 0.map(#1).map(#2)"), described)
        // Padded to the longest name, so the sources read as a column.
        assertTrue(described.contains("@name   <- literal"), described)
    }

    @Test
    fun `describe shows a spread as one, without the key it was filed under`() {
        val plan = TransactionPlan()
        val source = probeOne(plan).fetchObjectStrict<Map<String, Any?>>()
        with(plan) {
            insertInto("tv_sink").values(listOf("name", "amount"))
                .asStep().executeUpdate(source.map { it - "id" }.spread())
        }

        val described = plan.describe()

        assertTrue(described.contains("spread <- step 0.map(#1)") && !described.contains("@spread"), described)
    }

    @Test
    fun `a value outside any plan names no step number, and describe marks a handle from another plan`() {
        // One step sits at a different place in every plan merged into another, so a handle has no number to
        // give: only a plan says where a step is.
        val other = TransactionPlan()
        val stray = probeOne(other).fetchRowStrict()
        val strayAmount = stray.map { it.get<Int>("amount") }

        val plan = TransactionPlan()
        with(plan) { insertInto("tv_sink").values(listOf("amount")).asStep().executeUpdate("amount" to strayAmount) }

        assertEquals("a step.map(#1)", strayAmount.toString())
        val described = plan.describe()
        assertTrue(described.contains("@amount <- a step of another plan.map(#1)"), described)
    }

    @Test
    fun `describe says so where a step's query cannot render, and describes the rest anyway`() {
        // A plan holding one is among the things worth describing, so this is the one place the rendering
        // failure is reported instead of thrown.
        val plan = TransactionPlan()
        with(plan) { insertInto("tv_sink").values(listOf("name")).asStep().executeUpdate("name" to "Roma") }
        with(plan) { update("tv_sink").setValues(listOf("name")).asStep().executeUpdate("name" to "Ostia") }

        val described = plan.describe()

        assertTrue(described.contains("step 0"), described)
        assertTrue(described.contains("tv_sink"), described)
        assertTrue(described.contains("cannot be rendered"), described)
    }

    @Test
    fun `an empty plan describes as one, and a plan says its size where a line has room for no more`() {
        assertEquals("TransactionPlan, no steps", TransactionPlan().describe())
        assertEquals("TransactionPlan(0 steps)", TransactionPlan().toString())
        assertEquals(0, db.executeTransactionPlan(TransactionPlan()).size)
    }
}
