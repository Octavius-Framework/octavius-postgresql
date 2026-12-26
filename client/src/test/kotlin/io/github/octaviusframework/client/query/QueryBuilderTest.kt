package io.github.octaviusframework.client.query

import io.github.octaviusframework.client.AbstractClientIntegrationTest
import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Covers the four builders in both of the ways they can be wrong: the SQL they render, asserted directly, and
 * whether PostgreSQL accepts what they rendered, asserted by running it.
 */
class QueryBuilderTest : AbstractClientIntegrationTest() {

    data class Legion(val id: Int, val name: String, val strength: Int)

    override val schema = """
        CREATE TABLE builder_legions (
            id       SERIAL PRIMARY KEY,
            name     TEXT NOT NULL UNIQUE,
            strength INT  NOT NULL DEFAULT 0,
            province TEXT
        );

        CREATE TABLE builder_tribunes (
            id   INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
            name TEXT NOT NULL
        );

        CREATE TABLE builder_senators (
            id          SERIAL PRIMARY KEY,
            cognomen    TEXT NOT NULL,
            seat        INT  NOT NULL,
            expelled_at TIMESTAMPTZ
        );
        CREATE UNIQUE INDEX builder_senators_sitting ON builder_senators (cognomen) WHERE expelled_at IS NULL;
    """.trimIndent()

    @BeforeEach
    fun clearTable() {
        db.rawQuery("TRUNCATE builder_legions, builder_tribunes, builder_senators RESTART IDENTITY").execute()
    }

    // --- SELECT: what it renders ------------------------------------------------------------------

    @Test
    fun `a minimal select renders only what it was given`() {
        assertEquals("SELECT id, name\nFROM legions", db.select("id", "name").from("legions").toSql())
    }

    @Test
    fun `clauses with nothing to say leave themselves out`() {
        // The whole reason for a builder over a string: a filter that is absent today produces no WHERE,
        // rather than a WHERE with a dangling condition or a hand-assembled string.
        val sql = db.select("*")
            .from("legions")
            .where(null)
            .groupBy("")
            .window(null)
            .orderBy(null)
            .locking(" ")
            .toSql()

        assertEquals("SELECT *\nFROM legions", sql)
    }

    @Test
    fun `a full select renders every clause in order`() {
        val sql = db.select("province", "count(*) AS total", "rank() OVER w AS place")
            .with("active", "SELECT id FROM legions WHERE disbanded_at IS NULL")
            .from("legions l JOIN active a ON a.id = l.id")
            .where("l.strength > @min")
            .groupBy("province")
            .having("count(*) > 1")
            .window("w AS (ORDER BY count(*) DESC)")
            .orderBy("total DESC")
            .limit(10)
            .offset(20)
            .locking("FOR UPDATE OF l SKIP LOCKED")
            .toSql()

        assertEquals(
            """
            WITH active AS (SELECT id FROM legions WHERE disbanded_at IS NULL)
            SELECT province, count(*) AS total, rank() OVER w AS place
            FROM legions l JOIN active a ON a.id = l.id
            WHERE l.strength > @min
            GROUP BY province
            HAVING count(*) > 1
            WINDOW w AS (ORDER BY count(*) DESC)
            ORDER BY total DESC
            LIMIT 10
            OFFSET 20
            FOR UPDATE OF l SKIP LOCKED
            """.trimIndent(),
            sql
        )
    }

    @Test
    fun `page is counted from zero and sets both limit and offset`() {
        assertTrue(db.select("*").from("t").page(0, 20).toSql().endsWith("LIMIT 20"))
        assertTrue(db.select("*").from("t").page(2, 20).toSql().endsWith("LIMIT 20\nOFFSET 40"))
    }

    @Test
    fun `fromSubquery parenthesises and aliases`() {
        assertEquals(
            "SELECT *\nFROM (SELECT id FROM legions) AS l",
            db.select("*").fromSubquery("SELECT id FROM legions", "l").toSql()
        )
    }

    @Test
    fun `copy leaves the base untouched`() {
        val base = db.select("*").from("legions").orderBy("name")
        val strong = base.copy().where("strength > 1000")
        val weak = base.copy().where("strength <= 1000")

        assertEquals("SELECT *\nFROM legions\nORDER BY name", base.toSql())
        assertTrue(strong.toSql().contains("WHERE strength > 1000"))
        assertTrue(weak.toSql().contains("WHERE strength <= 1000"))
    }

    @Test
    fun `toCountQuery wraps the query, leaving out its ordering, paging and locking`() {
        val base = db.select("province", "count(*) AS total")
            .with("active", "SELECT id FROM legions WHERE disbanded_at IS NULL")
            .from("legions l JOIN active a ON a.id = l.id")
            .where("l.strength > @min")
            .groupBy("province")
            .having("count(*) > 1")
            .orderBy("total DESC")
            .page(2, 20)
            .locking("FOR UPDATE OF l")

        assertEquals(
            """
            SELECT count(*)
            FROM (WITH active AS (SELECT id FROM legions WHERE disbanded_at IS NULL)
            SELECT province, count(*) AS total
            FROM legions l JOIN active a ON a.id = l.id
            WHERE l.strength > @min
            GROUP BY province
            HAVING count(*) > 1)
            """.trimIndent(),
            base.toCountQuery().toSql()
        )
        assertTrue(base.toSql().endsWith("ORDER BY total DESC\nLIMIT 20\nOFFSET 40\nFOR UPDATE OF l"))
    }

    // --- INSERT / UPDATE / DELETE: what they render -----------------------------------------------

    @Test
    fun `insert pairs each declared column with its own placeholder`() {
        assertEquals(
            "INSERT INTO legions (name, strength)\nVALUES (@name, @strength)",
            db.insertInto("legions").values(listOf("name", "strength")).toSql()
        )
    }

    @Test
    fun `insert from a map reads its keys and not its values`() {
        val row = mapOf<String, Any?>("name" to "IX Hispana", "strength" to 4800)

        assertEquals(
            "INSERT INTO legions (name, strength)\nVALUES (@name, @strength)",
            db.insertInto("legions").values(row).toSql()
        )
    }

    @Test
    fun `insert mixes placeholders with expressions, and renders ON CONFLICT and RETURNING`() {
        val sql = db.insertInto("legions")
            .value("name")
            .valueExpression("enrolled_at", "now()")
            .onConflict {
                onColumns("name")
                doUpdate("strength = excluded.strength", whereCondition = "legions.strength < excluded.strength")
            }
            .returning("id")
            .toSql()

        assertEquals(
            """
            INSERT INTO legions (name, enrolled_at)
            VALUES (@name, now())
            ON CONFLICT (name) DO UPDATE SET strength = excluded.strength WHERE legions.strength < excluded.strength
            RETURNING id
            """.trimIndent(),
            sql
        )
    }

    @Test
    fun `ON CONFLICT puts a partial index's predicate after its columns`() {
        assertEquals(
            "INSERT INTO senators (cognomen)\nVALUES (@cognomen)\nON CONFLICT (cognomen) WHERE expelled_at IS NULL DO NOTHING",
            db.insertInto("senators").value("cognomen")
                .onConflict {
                    onColumns("cognomen", where = "expelled_at IS NULL")
                    doNothing()
                }
                .toSql()
        )
        assertEquals(
            "INSERT INTO senators (cognomen)\nVALUES (@cognomen)\nON CONFLICT (cognomen) DO NOTHING",
            db.insertInto("senators").value("cognomen")
                .onConflict {
                    onColumns("cognomen", where = " ")
                    doNothing()
                }
                .toSql()
        )
    }

    @Test
    fun `ON CONFLICT DO SELECT puts the lock before the condition, and leaves out what is blank`() {
        fun insert(action: OnConflictClause.() -> Unit) = db.insertInto("legions").value("name")
            .onConflict {
                onColumns("name")
                action()
            }
            .returning("id")
            .toSql()

        assertEquals(
            "INSERT INTO legions (name)\nVALUES (@name)\nON CONFLICT (name) DO SELECT\nRETURNING id",
            insert { doSelect() }
        )
        assertEquals(
            "INSERT INTO legions (name)\nVALUES (@name)\n" +
                "ON CONFLICT (name) DO SELECT FOR UPDATE WHERE legions.strength > 0\nRETURNING id",
            insert { doSelect(whereCondition = "legions.strength > 0", locking = "FOR UPDATE") }
        )
        assertEquals(insert { doSelect() }, insert { doSelect(whereCondition = " ", locking = " ") })
    }

    @Test
    fun `insert from a select names its target columns instead of declaring values`() {
        assertEquals(
            "INSERT INTO legions (name, strength)\nSELECT name, strength FROM legion_drafts",
            db.insertInto("legions")
                .columns("name", "strength")
                .fromSelect("SELECT name, strength FROM legion_drafts")
                .toSql()
        )
    }

    @Test
    fun `insert puts OVERRIDING after its columns, in either form`() {
        assertEquals(
            "INSERT INTO tribunes (id, name) OVERRIDING SYSTEM VALUE\nVALUES (@id, @name)",
            db.insertInto("tribunes").values(listOf("id", "name")).overriding(OverridingValue.SYSTEM).toSql()
        )
        assertEquals(
            "INSERT INTO tribunes (id, name) OVERRIDING USER VALUE\nSELECT id, name FROM tribune_drafts",
            db.insertInto("tribunes")
                .columns("id", "name")
                .overriding(OverridingValue.USER)
                .fromSelect("SELECT id, name FROM tribune_drafts")
                .toSql()
        )
    }

    @Test
    fun `update renders assignments, from, where and returning`() {
        val sql = db.update("legion_supplies")
            .setExpression("quantity", "quantity - @taken")
            .setValue("last_drawn_at")
            .from("legions l")
            .where("legion_supplies.legion_id = l.id AND l.id = @id")
            .returning("quantity")
            .toSql()

        assertEquals(
            """
            UPDATE legion_supplies
            SET quantity = quantity - @taken, last_drawn_at = @last_drawn_at
            FROM legions l
            WHERE legion_supplies.legion_id = l.id AND l.id = @id
            RETURNING quantity
            """.trimIndent(),
            sql
        )
    }

    @Test
    fun `several expressions at once render as they do one by one`() {
        assertEquals(
            "INSERT INTO legions (name, enrolled_at, strength)\nVALUES (@name, now(), DEFAULT)",
            db.insertInto("legions")
                .value("name")
                .valueExpressions(mapOf("enrolled_at" to "now()", "strength" to "DEFAULT"))
                .toSql()
        )
        assertEquals(
            "UPDATE legions\nSET name = @name, strength = strength - @lost, enrolled_at = now()\nWHERE id = @id",
            db.update("legions")
                .setValue("name")
                .setExpressions(mapOf("strength" to "strength - @lost", "enrolled_at" to "now()"))
                .where("id = @id")
                .toSql()
        )
    }

    @Test
    fun `delete renders using, where and returning`() {
        assertEquals(
            "DELETE FROM mandates\nUSING legions l\nWHERE mandates.legion_id = l.id AND l.disbanded\nRETURNING mandates.id",
            db.deleteFrom("mandates")
                .using("legions l")
                .where("mandates.legion_id = l.id AND l.disbanded")
                .returning("mandates.id")
                .toSql()
        )
    }

    // --- What a builder refuses to render ---------------------------------------------------------

    private fun assertRefuses(message: String, block: () -> Unit) {
        val thrown = assertFailsWith<InvalidOperationException>(message, block)
        assertEquals(InvalidOperationExceptionReason.INVALID_ARGUMENT, thrown.reason)
    }

    @Test
    fun `a quoted column is refused where it would have to name its own parameter`() {
        // Left alone, @"order" is PostgreSQL's own @ operator on the column: its absolute value, and the parameter lost.
        val quoted = "\"order\""
        assertRefuses("setValue") { db.update("legions").setValue(quoted) }
        assertRefuses("setValues") { db.update("legions").setValues(mapOf(quoted to 1)) }
        assertRefuses("value") { db.insertInto("legions").value(quoted) }
        assertRefuses("values") { db.insertInto("legions").values(listOf("id", quoted)) }
    }

    @Test
    fun `an update without a where is refused`() {
        // Not a limitation - a decision. rawQuery() is where a whole-table update is written, and there it
        // is visible to whoever reads the diff.
        assertRefuses("update without where") { db.update("legions").setValue("strength").toSql() }
    }

    @Test
    fun `a delete without a where is refused`() {
        assertRefuses("delete without where") { db.deleteFrom("legions").toSql() }
    }

    @Test
    fun `a select whose clauses have nothing to apply to is refused`() {
        assertRefuses("where without from") { db.select("*").where("id = 1").toSql() }
        assertRefuses("having without group by") { db.select("*").from("t").having("count(*) > 1").toSql() }
    }

    @Test
    fun `an insert with neither values nor a select is refused`() {
        assertRefuses("insert with nothing") { db.insertInto("legions").toSql() }
    }

    @Test
    fun `an insert cannot take its rows from both values and a select`() {
        assertRefuses("values then select") {
            db.insertInto("legions").value("name").fromSelect("SELECT name FROM drafts").toSql()
        }
        assertRefuses("select then values") {
            db.insertInto("legions").fromSelect("SELECT name FROM drafts").value("name").toSql()
        }
    }

    @Test
    fun `an ON CONFLICT with no action is refused`() {
        assertRefuses("no action") {
            db.insertInto("legions").value("name").onConflict { onColumns("name") }.toSql()
        }
    }

    // --- QueryFragment ----------------------------------------------------------------------------

    @Test
    fun `join drops the filters that were not there and merges the parameters of those that were`() {
        fun filters(name: String?, minStrength: Int?) = listOfNotNull(
            name?.let { "name ILIKE @name" withParam ("name" to "%$it%") },
            minStrength?.let { "strength >= @minStrength" withParam ("minStrength" to it) }
        ).join(" AND ")

        val both = filters("hisp", 1000)
        assertEquals("(name ILIKE @name) AND (strength >= @minStrength)", both.sql)
        assertEquals(mapOf<String, Any?>("name" to "%hisp%", "minStrength" to 1000), both.params)

        val one = filters("hisp", null)
        assertEquals("(name ILIKE @name)", one.sql)
        assertEquals(mapOf<String, Any?>("name" to "%hisp%"), one.params)

        val none = filters(null, null)
        assertTrue(none.isEmpty)
        assertEquals(emptyMap<String, Any?>(), none.params)
    }

    @Test
    fun `join refuses two fragments that name one parameter differently`() {
        // Silently keeping one of the two values would make the result depend on the order the filters were
        // listed in, which is exactly the bug a fragment exists to prevent.
        assertRefuses("colliding names") {
            listOf(
                "a = @v" withParam ("v" to 1),
                "b = @v" withParam ("v" to 2)
            ).join(" AND ")
        }
    }

    @Test
    fun `join parenthesises each fragment so a joined OR keeps its precedence`() {
        // Without the parentheses this reads as `a = 1 OR (b = 2 AND c = 3)`, because AND binds tighter -
        // a different set of rows, and nothing in the code would say so.
        val joined = listOf(
            QueryFragment("a = 1 OR b = 2"),
            QueryFragment("c = 3")
        ).join(" AND ")

        assertEquals("(a = 1 OR b = 2) AND (c = 3)", joined.sql)
    }

    @Test
    fun `join can put the keyword in front, and drops it along with an empty filter`() {
        val present = listOf(QueryFragment("a = 1")).join(" AND ", prefix = "WHERE ")
        assertEquals("WHERE (a = 1)", present.sql)

        val absent = emptyList<QueryFragment>().join(" AND ", prefix = "WHERE ")
        assertEquals("", absent.sql)
    }

    @Test
    fun `an empty join leaves the WHERE out altogether`() {
        val filter = emptyList<QueryFragment>().join(" AND ")
        assertEquals("SELECT *\nFROM legions", db.select("*").from("legions").where(filter.sql).toSql())
    }

    // --- Against the server -----------------------------------------------------------------------

    @Test
    fun `what the builders render, PostgreSQL runs`() {
        val id = db.insertInto("builder_legions")
            .values(listOf("name", "strength"))
            .valueExpression("province", "'Hispania'")
            .returning("id")
            .fetchFieldStrict<Int>("name" to "IX Hispana", "strength" to 4800)

        db.insertInto("builder_legions")
            .values(listOf("name", "strength"))
            .executeUpdate("name" to "X Fretensis", "strength" to 5200)

        val strong = db.select("id", "name", "strength")
            .from("builder_legions")
            .where("strength > @min")
            .orderBy("name")
            .fetchObjects<Legion>("min" to 5000)

        assertEquals(listOf("X Fretensis"), strong.map { it.name })

        val newStrength = db.update("builder_legions")
            .setExpression("strength", "strength - @lost")
            .where("id = @id")
            .returning("strength")
            .fetchFieldStrict<Int>("lost" to 800, "id" to id)

        assertEquals(4000, newStrength)

        val removed = db.deleteFrom("builder_legions")
            .where("strength < @floor")
            .returning("name")
            .fetchFields<String>("floor" to 4500)

        assertEquals(listOf("IX Hispana"), removed)
    }

    @Test
    fun `a named window runs in a select with no GROUP BY`() {
        db.rawQuery("INSERT INTO builder_legions (name, strength) VALUES ('IX Hispana', 4800), ('X Fretensis', 5200)")
            .executeUpdate()

        val running = db.select("name", "sum(strength) OVER w AS running")
            .from("builder_legions")
            .window("w AS (ORDER BY id)")
            .orderBy("id")
            .fetchRows()
            .map { it.get<Long>("running") }

        assertEquals(listOf(4800L, 10000L), running)
    }

    @Test
    fun `ON CONFLICT DO UPDATE upserts against the server`() {
        db.insertInto("builder_legions")
            .values(listOf("name", "strength"))
            .executeUpdate("name" to "IX Hispana", "strength" to 4800)

        db.insertInto("builder_legions")
            .values(listOf("name", "strength"))
            .onConflict {
                onColumns("name")
                doUpdate("strength = excluded.strength")
            }
            .executeUpdate("name" to "IX Hispana", "strength" to 5000)

        val rows = db.select("name", "strength").from("builder_legions").fetchRows()
        assertEquals(1, rows.size)
        assertEquals(5000, rows.single().get<Int>("strength"))
    }

    @Test
    fun `ON CONFLICT DO SELECT returns the row already there, unchanged`() {
        val version = db.rawQuery("SELECT current_setting('server_version_num')::int").fetchFieldStrict<Int>()
        assumeTrue(version >= 190000, "ON CONFLICT DO SELECT needs PostgreSQL 19.")

        val insert = db.insertInto("builder_legions")
            .values(listOf("name", "strength"))
            .returning("id", "name", "strength")
        val plain = insert.copy().onConflict {
            onColumns("name")
            doSelect()
        }
        val conditional = insert.copy().onConflict {
            onColumns("name")
            doSelect(whereCondition = "builder_legions.strength < excluded.strength", locking = "FOR UPDATE")
        }

        val created = plain.fetchObjectStrict<Legion>("name" to "IX Hispana", "strength" to 4800)
        assertEquals(4800, created.strength)
        assertEquals(created, plain.fetchObjectStrict<Legion>("name" to "IX Hispana", "strength" to 5000))

        assertEquals(
            listOf(created),
            conditional.fetchObjects<Legion>("name" to "IX Hispana", "strength" to 5000)
        )
        assertEquals(
            emptyList(),
            conditional.fetchObjects<Legion>("name" to "IX Hispana", "strength" to 100)
        )
    }

    @Test
    fun `ON CONFLICT upserts against a partial unique index, leaving the rows outside it alone`() {
        db.rawQuery("INSERT INTO builder_senators (cognomen, seat, expelled_at) VALUES ('Catilina', 1, now())")
            .executeUpdate()

        val upsert = db.insertInto("builder_senators")
            .values(listOf("cognomen", "seat"))
            .onConflict {
                onColumns("cognomen", where = "expelled_at IS NULL")
                doUpdate("seat = excluded.seat")
            }
        upsert.executeUpdate("cognomen" to "Catilina", "seat" to 2)
        upsert.executeUpdate("cognomen" to "Catilina", "seat" to 3)

        val seats = db.select("seat", "expelled_at IS NOT NULL AS expelled").from("builder_senators")
            .orderBy("id")
            .fetchRows()
            .map { it.get<Int>("seat") to it.get<Boolean>("expelled") }

        assertEquals(listOf(1 to true, 3 to false), seats)
    }

    @Test
    fun `OVERRIDING puts a value into a GENERATED ALWAYS column, or leaves the column its own`() {
        val insert = db.insertInto("builder_tribunes").values(listOf("id", "name")).returning("id")

        val kept = insert.copy().overriding(OverridingValue.SYSTEM)
            .fetchFieldStrict<Int>("id" to 100, "name" to "Ti. Gracchus")
        val generated = insert.copy().overriding(OverridingValue.USER)
            .fetchFieldStrict<Int>("id" to null, "name" to "P. Clodius")

        assertEquals(100, kept)
        assertEquals(1, generated)
    }

    @Test
    fun `a filter assembled at runtime binds only the parameters that survived`() {
        db.insertInto("builder_legions").values(listOf("name", "strength"))
            .executeUpdate("name" to "IX Hispana", "strength" to 4800)
        db.insertInto("builder_legions").values(listOf("name", "strength"))
            .executeUpdate("name" to "X Fretensis", "strength" to 5200)

        fun search(name: String?, minStrength: Int?): List<String> {
            val filter = listOfNotNull(
                name?.let { "name ILIKE @name" withParam ("name" to "%$it%") },
                minStrength?.let { "strength >= @minStrength" withParam ("minStrength" to it) }
            ).join(" AND ")

            return db.select("name")
                .from("builder_legions")
                .where(filter.sql)
                .orderBy("name")
                .fetchFields<String>(filter.params)
        }

        assertEquals(listOf("IX Hispana", "X Fretensis"), search(null, null))
        assertEquals(listOf("X Fretensis"), search("fret", null))
        assertEquals(listOf("X Fretensis"), search(null, 5000))
        assertEquals(emptyList(), search("hisp", 5000))
    }

    @Test
    fun `a builder composes into another statement through toSql`() {
        db.insertInto("builder_legions").values(listOf("name", "strength"))
            .executeUpdate("name" to "IX Hispana", "strength" to 4800)

        val strong = db.select("name").from("builder_legions").where("strength >= @min")
        val counted = db.rawQuery("SELECT count(*) FROM (${strong.toSql()}) AS s")

        assertEquals(1L, counted.fetchFieldStrict<Long>("min" to 4000))
        assertEquals(0L, counted.fetchFieldStrict<Long>("min" to 9000))
    }

    @Test
    fun `toCountQuery counts every page of a filtered query, and the groups of a grouped one`() {
        db.rawQuery(
            """
            INSERT INTO builder_legions (name, strength, province) VALUES
                ('IX Hispana', 4800, 'Hispania'), ('X Fretensis', 5200, 'Iudaea'),
                ('VI Ferrata', 5100, 'Iudaea'), ('II Augusta', 3000, 'Britannia')
            """
        ).executeUpdate()

        val strong = db.select("name").from("builder_legions")
            .where("strength > @min")
            .orderBy("name")
            .page(0, 1)

        assertEquals(3L, strong.toCountQuery().fetchFieldStrict<Long>("min" to 4000))

        val provinces = db.select("province", "count(*)")
            .with("stationed", "SELECT * FROM builder_legions WHERE province IS NOT NULL")
            .from("stationed")
            .groupBy("province")

        assertEquals(3L, provinces.toCountQuery().fetchFieldStrict<Long>())
    }
}
