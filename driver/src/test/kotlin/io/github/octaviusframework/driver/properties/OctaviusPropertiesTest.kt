package io.github.octaviusframework.driver.properties

import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.ssl.SslMode
import io.github.octaviusframework.driver.ssl.SslNegotiation
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Properties
import kotlin.test.assertFailsWith

class OctaviusPropertiesTest {

    @Test
    fun `should parse host port database and query parameters`() {
        val props = OctaviusProperties.parse("jdbc:octavius://db.local:5433/res_publica?user=consul&socketTimeout=30")

        assertEquals("db.local", props.serverName)
        assertEquals(5433, props.portNumber)
        assertEquals("res_publica", props.databaseName)
        assertEquals("consul", props.user)
        assertEquals(30, props.socketTimeout)
    }

    @Test
    fun `should keep an equals sign inside a value, through toUrl and back too`() {
        val props = OctaviusProperties.parse("jdbc:octavius://localhost:5432/res_publica?user=con=sul=&options=-c search_path=curia")
        for (read in listOf(props, OctaviusProperties.parse(props.toUrl()))) {
            assertEquals("con=sul=", read.user)
            assertEquals("-c search_path=curia", read.additionalProperties["options"])
        }
    }

    @Test
    fun `toUrl should render neither the password nor the sslPassword`() {
        val original = OctaviusProperties()
        original.serverName = "localhost"
        original.password = "senatus"
        original.sslKey = "/etc/octavius/client.key"
        original.sslPassword = "populusque"

        val url = original.toUrl()

        // Both open something, and a URL is written where neither belongs. The key path is not a
        // secret and stays, which is what makes the omission of the one beside it visible at all.
        assertFalse(url.contains("senatus"), url)
        assertFalse(url.contains("populusque"), url)
        assertTrue(url.contains("sslkey=%2Fetc%2Foctavius%2Fclient.key"), url)

        val parsed = OctaviusProperties.parse(url)
        assertNull(parsed.password)
        assertNull(parsed.sslPassword)
    }

    @Test
    fun `should read an IPv6 host, in brackets or bare, and carry it through toUrl`() {
        val hosts = mapOf(
            // The brackets are the URL's, not the address's: what is stored is what gets connected to
            // and matched against a certificate.
            "[2001:db8::1]:5433" to ("2001:db8::1" to 5433),
            "[::1]" to ("::1" to null),
            // More than one colon is an address, with no room for a port
            "::1" to ("::1" to null)
        )
        for ((written, expected) in hosts) {
            val props = OctaviusProperties.parse("jdbc:octavius://$written/res_publica")
            assertEquals(expected, props.serverName to props.portNumber, written)
            assertEquals("res_publica", props.databaseName, written)
        }

        val bare = OctaviusProperties().apply {
            serverName = "::1"
            portNumber = 5433
        }
        assertEquals(listOf(ServerAddress("::1", 5433)), bare.servers())
        assertEquals(bare.servers(), OctaviusProperties.parse(bare.toUrl()).servers())
    }

    @Test
    fun `should parse several servers, each with a port of its own or the one for all, as the host parameter too`() {
        for (url in listOf(
            "jdbc:octavius://db1:5433,db2,[2001:db8::1]:5434/res_publica?port=6000",
            "jdbc:octavius:///res_publica?host=db1:5433,db2,[2001:db8::1]:5434&port=6000"
        )) {
            val props = OctaviusProperties.parse(url)
            // Kept as written: the ports that come with a server stay with it, and portNumber is the one for the rest
            assertEquals("db1:5433,db2,[2001:db8::1]:5434", props.serverName)
            assertEquals(
                listOf(ServerAddress("db1", 5433), ServerAddress("db2", 6000), ServerAddress("2001:db8::1", 5434)),
                props.servers()
            )
            assertEquals("res_publica", props.databaseName)
        }
    }

    @Test
    fun `should refuse an entry of the address it cannot read`() {
        val refused = listOf(
            "db.local:abc",
            "db1:5433,db2:abc",
            "db1,,db2"
        )

        for (address in refused) {
            val e = assertFailsWith<InvalidOperationException>(address) {
                OctaviusProperties.parse("jdbc:octavius://$address/res_publica")
            }
            assertEquals(InvalidOperationExceptionReason.INVALID_ARGUMENT, e.reason)
            assertTrue(e.details!!.contains(address), e.details)
        }
    }

    @Test
    fun `should round trip several servers and how to choose among them through toUrl`() {
        val original = OctaviusProperties().apply {
            serverName = "db1,[::1]:5434"
            portNumber = 5433
            targetSessionAttrs = TargetSessionAttrs.PRIMARY
            loadBalanceHosts = LoadBalanceHosts.RANDOM
        }

        val parsed = OctaviusProperties.parse(original.toUrl())

        assertEquals(original.servers(), parsed.servers())
        assertEquals(TargetSessionAttrs.PRIMARY, parsed.targetSessionAttrs)
        assertEquals(LoadBalanceHosts.RANDOM, parsed.loadBalanceHosts)
    }

    @Test
    fun `should read a libpq parameter under its own spelling and under the property's`() {
        val libpq = OctaviusProperties.parse(
            "jdbc:octavius://db1,db2/res_publica?target_session_attrs=prefer-standby&load_balance_hosts=random&application_name=LegioXIII"
        )
        val camelCased = OctaviusProperties.parse(
            "jdbc:octavius://db1,db2/res_publica?targetSessionAttrs=PREFER_STANDBY&loadBalanceHosts=RANDOM&applicationName=LegioXIII"
        )
        for (props in listOf(libpq, camelCased)) {
            assertEquals(TargetSessionAttrs.PREFER_STANDBY, props.targetSessionAttrs)
            assertEquals(LoadBalanceHosts.RANDOM, props.loadBalanceHosts)
            assertEquals("LegioXIII", props.applicationName)
            assertEquals(emptyMap<String, String>(), props.additionalProperties)
        }
    }

    @Test
    fun `merge should take what the other states and erase nothing it leaves out`() {
        val base = OctaviusProperties().apply {
            targetSessionAttrs = TargetSessionAttrs.STANDBY
            loadBalanceHosts = LoadBalanceHosts.RANDOM
            applicationName = "base"
        }
        base.merge(OctaviusProperties())
        assertEquals(TargetSessionAttrs.STANDBY, base.targetSessionAttrs)
        assertEquals(LoadBalanceHosts.RANDOM, base.loadBalanceHosts)
        assertEquals("base", base.applicationName)

        base.merge(OctaviusProperties().apply {
            targetSessionAttrs = TargetSessionAttrs.READ_WRITE
            applicationName = "overlay"
        })
        for (merged in listOf(base, base.copy())) {
            assertEquals(TargetSessionAttrs.READ_WRITE, merged.targetSessionAttrs)
            assertEquals(LoadBalanceHosts.RANDOM, merged.loadBalanceHosts)
            assertEquals("overlay", merged.applicationName)
        }
    }

    @Test
    fun `should read sslnegotiation and carry it through toUrl and copy`() {
        val props = OctaviusProperties.parse("jdbc:octavius://localhost/res_publica?sslmode=require&sslnegotiation=direct")

        assertEquals(SslNegotiation.DIRECT, props.sslNegotiation)
        assertEquals(emptyMap<String, String>(), props.additionalProperties)
        assertEquals(SslNegotiation.DIRECT, OctaviusProperties.parse(props.toUrl()).sslNegotiation)
        assertEquals(SslNegotiation.DIRECT, props.copy().sslNegotiation)
    }

    @Test
    fun `toUrl should render a serverName it cannot read rather than refuse it`() {
        val props = OctaviusProperties().apply { serverName = "db1,,db2" }

        // A URL is for a log line; the connection is what refuses it
        assertTrue(props.toUrl().startsWith("jdbc:octavius://db1,,db2:5432/"), props.toUrl())
        assertFailsWith<InvalidOperationException> { props.servers() }
    }

    @Test
    fun `url should win over info where it states something, and leave it alone where it does not`() {
        val info = Properties().apply {
            setProperty("serverName", "from-info")
            setProperty("portNumber", "1111")
            setProperty("databaseName", "db-from-info")
        }
        val merged = mapOf(
            "jdbc:octavius://from-url:2222/db-from-url" to Triple("from-url", 2222, "db-from-url"),
            "jdbc:octavius://from-url:2222" to Triple("from-url", 2222, "db-from-info"),
            "jdbc:octavius://from-url/db" to Triple("from-url", 1111, "db"),
            "jdbc:octavius://?user=consul" to Triple("from-info", 1111, "db-from-info"),
            // Not a URL of this driver's
            "jdbc:postgresql://elsewhere:9999/other" to Triple("from-info", 1111, "db-from-info")
        )
        for ((url, expected) in merged) {
            val props = OctaviusProperties.parse(url, info)
            assertEquals(expected, Triple(props.serverName, props.portNumber, props.databaseName), url)
        }

        val unstated = OctaviusProperties.parse("jdbc:octavius://")
        assertEquals(Triple(null, null, null), Triple(unstated.serverName, unstated.portNumber, unstated.databaseName))
    }

    @Test
    fun `should read query parameters from a url that omits the database`() {
        val props = OctaviusProperties.parse("jdbc:octavius://db.local:5433?user=consul&socketTimeout=30")

        assertEquals("db.local", props.serverName)
        assertEquals(5433, props.portNumber)
        assertNull(props.databaseName)
        assertEquals("consul", props.user)
        assertEquals(30, props.socketTimeout)
    }

    @Test
    fun `a query parameter should win over the authority it follows`() {
        val props = OctaviusProperties.parse("jdbc:octavius://from-authority:2222/db?host=from-query&port=3333")

        assertEquals("from-query", props.serverName)
        assertEquals(3333, props.portNumber)
    }

    @Test
    fun `should render the application name once, the property's ahead of one left in additionalProperties`() {
        val props = OctaviusProperties()
        props.additionalProperties["application_name"] = "by-hand"
        props.applicationName = "Legio XIII"

        // Both would render under the same key, and the one the startup message sends is the one shown
        val url = props.toUrl()
        assertTrue(url.contains("application_name=Legio+XIII"), url)
        assertFalse(url.contains("by-hand"), url)
        assertEquals("Legio XIII", OctaviusProperties.parse(url).applicationName)
    }

    @Test
    fun `should refuse a stated value it does not recognise`() {
        // Each of these used to resolve to the property's default, which for the two ssl ones means
        // asking for a guarantee and silently connecting without it.
        val refused = listOf(
            "sslmode=verify-fll",
            "sslnegotiation=directly",
            "channelBinding=requir",
            "scramMaxIterations=many",
            "ssl=yes",
            "port=abc",
            "socketTimeout=30s",
            "logParameterValues=tak",
            "target_session_attrs=master",
            "load_balance_hosts=true",
            "host=db1,,db2",
            "host=db1:abc,db2"
        )

        for (parameter in refused) {
            val e = assertFailsWith<InvalidOperationException>(parameter) {
                OctaviusProperties.parse("jdbc:octavius://localhost:5432/res_publica?$parameter")
            }
            assertEquals(InvalidOperationExceptionReason.INVALID_ARGUMENT, e.reason)
            // The offending value is quoted back - `message` being the machine identifier here, the
            // one a human reads is the detail line
            assertTrue(e.details!!.contains(parameter.substringAfter('=')), e.details)
        }
    }

    @Test
    fun `should still take a name it does not recognise as a startup parameter`() {
        // The strictness is about values, not names: an unknown name is not a typo the driver can
        // rule on, since a startup parameter is exactly a name the driver has never heard of.
        val props = OctaviusProperties.parse("jdbc:octavius://localhost:5432/res_publica?statement_timeout=5s&sslmode=verify-full")

        assertEquals("5s", props.additionalProperties["statement_timeout"])
        assertEquals(SslMode.VERIFY_FULL, props.sslMode)
    }

    @Test
    fun `should ignore a query entry that has no value`() {
        val props = OctaviusProperties.parse("jdbc:octavius://localhost:5432/res_publica?ssl&=orphan&user=consul")

        assertNull(props.ssl)
        assertEquals("consul", props.user)
        assertEquals(emptyMap<String, String>(), props.additionalProperties)
    }
}
