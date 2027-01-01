package io.github.octaviusframework.identifier

import io.github.octaviusframework.identifier.CaseConvention.CAMEL_CASE
import io.github.octaviusframework.identifier.CaseConvention.PASCAL_CASE
import io.github.octaviusframework.identifier.CaseConvention.SNAKE_CASE_LOWER
import io.github.octaviusframework.identifier.CaseConvention.SNAKE_CASE_UPPER
import kotlin.test.Test
import kotlin.test.assertEquals

class CaseConverterTest {

    @Test
    fun `a name converts between snake_case, camelCase and PascalCase and back`() {
        val spellings = mapOf(
            SNAKE_CASE_LOWER to "user_address_id", SNAKE_CASE_UPPER to "USER_ADDRESS_ID",
            CAMEL_CASE to "userAddressId", PASCAL_CASE to "UserAddressId"
        )
        for ((from, name) in spellings) for ((to, expected) in spellings) {
            assertEquals(expected, CaseConverter.convert(name, from, to), "$from to $to")
        }
    }

    @Test
    fun `an acronym stays one word`() {
        assertEquals("xml_parser", CaseConverter.convert("XMLParser", PASCAL_CASE, SNAKE_CASE_LOWER))
        assertEquals("http_client", CaseConverter.convert("HTTPClient", PASCAL_CASE, SNAKE_CASE_LOWER))
        assertEquals("my_http_client", CaseConverter.convert("MyHTTPClient", PASCAL_CASE, SNAKE_CASE_LOWER))
    }

    @Test
    fun `a digit stays in the word it follows`() {
        assertEquals("user1_id", CaseConverter.convert("user1Id", CAMEL_CASE, SNAKE_CASE_LOWER))
        assertEquals("v1_api", CaseConverter.convert("V1Api", PASCAL_CASE, SNAKE_CASE_LOWER))
        assertEquals("b2b_customer", CaseConverter.convert("b2bCustomer", CAMEL_CASE, SNAKE_CASE_LOWER))
        assertEquals("b2bCustomer", CaseConverter.convert("b2b_customer", SNAKE_CASE_LOWER, CAMEL_CASE))
    }

    @Test
    fun `empty separators are dropped, and an empty string stays one`() {
        assertEquals("userId", CaseConverter.convert("user__id", SNAKE_CASE_LOWER, CAMEL_CASE))
        assertEquals("", CaseConverter.convert("", CAMEL_CASE, SNAKE_CASE_LOWER))
    }
}
