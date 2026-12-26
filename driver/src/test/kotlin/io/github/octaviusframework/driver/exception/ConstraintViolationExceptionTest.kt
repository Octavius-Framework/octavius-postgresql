package io.github.octaviusframework.driver.exception

import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import io.github.oshai.kotlinlogging.KotlinLogging
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ConstraintViolationExceptionTest : AbstractIntegrationTest() {

    companion object {
        private val logger = KotlinLogging.logger {}
    }

    override val schema = """
        CREATE TABLE provinces (id INT PRIMARY KEY);
        CREATE TABLE governors (
            id          INT PRIMARY KEY,
            province_id INT REFERENCES provinces(id),
            cognomen    VARCHAR(50) NOT NULL,
            term_years  INT CHECK (term_years > 0)
        );
        CREATE TABLE garrisons (id INT PRIMARY KEY, province_id INT REFERENCES provinces(id) ON DELETE RESTRICT);
        INSERT INTO provinces VALUES (1), (2);
        INSERT INTO governors VALUES (1, 1, 'Varus', 5);
        INSERT INTO garrisons VALUES (1, 2);
    """.trimIndent()

    private class Violation(
        val sql: String,
        val reason: ConstraintViolationExceptionReason,
        val sqlState: String,
        val table: String,
        val constraint: String? = null,
        val column: String? = null
    )

    @Test
    fun `each kind of constraint is a reason of its own, naming what was violated`() {
        val violations = listOf(
            Violation(
                "INSERT INTO provinces VALUES (1)",
                ConstraintViolationExceptionReason.UNIQUE_CONSTRAINT_VIOLATION, "23505", "provinces", "provinces_pkey"
            ),
            Violation(
                "INSERT INTO governors VALUES (2, 999, 'Varus', 5)",
                ConstraintViolationExceptionReason.FOREIGN_KEY_VIOLATION, "23503", "governors", "governors_province_id_fkey"
            ),
            Violation(
                "DELETE FROM provinces WHERE id = 1",
                ConstraintViolationExceptionReason.FOREIGN_KEY_VIOLATION, "23503", "governors", "governors_province_id_fkey"
            ),
            // ON DELETE RESTRICT refuses under a code of its own
            Violation(
                "DELETE FROM provinces WHERE id = 2",
                ConstraintViolationExceptionReason.FOREIGN_KEY_VIOLATION, "23001", "garrisons", "garrisons_province_id_fkey"
            ),
            Violation(
                "INSERT INTO governors VALUES (2, NULL, NULL, 5)",
                ConstraintViolationExceptionReason.NOT_NULL_VIOLATION, "23502", "governors", column = "cognomen"
            ),
            Violation(
                "INSERT INTO governors VALUES (2, NULL, 'Varus', 0)",
                ConstraintViolationExceptionReason.CHECK_CONSTRAINT_VIOLATION, "23514", "governors", "governors_term_years_check"
            )
        )
        openSession().use { session ->
            assertAll(violations.map { violation ->
                {
                    val exception = assertFailsWith<ConstraintViolationException>(violation.sql) {
                        session.createNativeQuery(violation.sql).execute()
                    }
                    logger.error(exception) { "" }
                    assertEquals(violation.reason, exception.reason)
                    assertEquals(violation.sqlState, exception.sqlState)
                    assertEquals("public", exception.schema)
                    assertEquals(violation.table, exception.table)
                    assertEquals(violation.constraint, exception.constraint)
                    assertEquals(violation.column, exception.column)
                }
            })
        }
    }
}
