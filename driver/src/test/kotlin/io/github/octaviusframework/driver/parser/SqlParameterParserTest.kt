package io.github.octaviusframework.driver.parser

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SqlParameterParserTest {

    @Test
    fun `named parameters become positional ones in the order they first appear, one used twice taking one position`() {
        val parsed = SqlParameterParser.parse("SELECT @val::uuid, @other WHERE id = @val")
        assertEquals("SELECT $1::uuid, $2 WHERE id = $1", parsed.transformedSql)
        assertEquals(listOf("val", "other"), parsed.paramNames)
    }

    /** Asserts that [sql] holds `@param` for its one parameter, whatever else in it starts with an at sign. */
    private fun assertOnlyParam(sql: String) {
        val parsed = SqlParameterParser.parse(sql)
        assertEquals(sql.replace("@param", "$1"), parsed.transformedSql)
        assertEquals(listOf("param"), parsed.paramNames, sql)
    }

    @Test
    fun `an at sign inside a literal, a quoted string or a comment is not a parameter`() {
        assertOnlyParam("SELECT * -- this is a @comment\nFROM senators /* block @comment */ WHERE a = '@not' AND b = @param")
        assertOnlyParam("SELECT * FROM senators -- by @id, up to a lone carriage return\rWHERE id = @param")
        assertOnlyParam($$$"SELECT $$@not$$, $tag$@not2$tag$ WHERE id = @param")
        assertOnlyParam("SELECT E'a''b \\' @not', @param")
    }

    @Test
    fun `a dollar-quote tag may hold any character outside ASCII, and a dollar sign inside a name opens none`() {
        // A symbol, an emoji, a letter outside the BMP and a digit that is not 0-9: PostgreSQL takes them all.
        assertOnlyParam($$$"""SELECT $€$@a$€$, $😀$@b$😀$, $𝐀$@c$𝐀$, $٣$@d$٣$, @param""")
        assertOnlyParam($$$"""SELECT 1 AS a$b$, @param""")
    }

    @Test
    fun `an E of its own makes a literal escaped, in every part of it, and one at the end of a name does not`() {
        // `name'C:\'` is a literal of the name type closed by the quote after the backslash.
        assertOnlyParam("""SELECT name'C:\' AS path, (E'\' @not') WHERE path LIKE'C:\' AND id = @param""")
        assertOnlyParam(
            """
            SELECT E'Ave'
            '\' @not' -- a comment may stand between the parts
            '\' @not2', @param
            """.trimIndent()
        )
    }
}
