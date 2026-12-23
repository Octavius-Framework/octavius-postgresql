package io.github.octaviusframework.driver.notice

import io.github.octaviusframework.driver.jdbc.OctaviusDataSource
import io.github.octaviusframework.driver.jdbc.getOctaviusSession
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import io.github.octaviusframework.testsupport.TestDatabase
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

object TestNoticeHandler : NoticeHandler {
    var lastNotice: PgNotice? = null
    override fun handleNotice(notice: PgNotice) {
        lastNotice = notice
    }
}

class NoticeHandlerTest : AbstractIntegrationTest() {

    @Test
    fun `a notice reaches the handler named by class, with the backend that raised it`() = runBlocking {
        TestNoticeHandler.lastNotice = null
        
        val session = openSession { noticeHandlerClassName = "io.github.octaviusframework.driver.notice.TestNoticeHandler" }
        
        // Generate a notice
        session.createNativeQuery("DO $$ BEGIN RAISE NOTICE 'the augurs report a flight of crows'; END; $$;").execute()
        
        val notice = TestNoticeHandler.lastNotice
        assertNotNull(notice)
        assertEquals("the augurs report a flight of crows", notice.message)
        assertEquals("NOTICE", notice.severity)

        // A shared handler tells connections apart by this, so it has to be the backend that raised it
        val backendPid: Int = session.createNativeQuery("SELECT pg_backend_pid()").fetchFieldStrict()
        assertEquals(backendPid, notice.processId)

        session.close()
    }

    /**
     * A `NoticeResponse` carries the same fields an `ErrorResponse` does, and `RAISE ... USING` is what
     * fills in the ones naming an object.
     */
    @Test
    fun `a notice carries every field the server sends`() = runBlocking {
        TestNoticeHandler.lastNotice = null

        val session = openSession { noticeHandlerClassName = "io.github.octaviusframework.driver.notice.TestNoticeHandler" }

        session.createNativeQuery(
            """DO $$ BEGIN
                 RAISE NOTICE 'tribute short' USING
                   DETAIL = 'Gallia paid half', HINT = 'send a quaestor', ERRCODE = '22000',
                   COLUMN = 'denarii', CONSTRAINT = 'tribute_paid', DATATYPE = 'numeric',
                   TABLE = 'tributes', SCHEMA = 'aerarium';
               END; $$;"""
        ).execute()

        val notice = TestNoticeHandler.lastNotice
        assertNotNull(notice)

        assertEquals("tribute short", notice.message)
        assertEquals("22000", notice.code)
        assertEquals("Gallia paid half", notice.detail)
        assertEquals("send a quaestor", notice.hint)
        assertEquals("aerarium", notice.schema)
        assertEquals("tributes", notice.table)
        assertEquals("denarii", notice.column)
        assertEquals("numeric", notice.datatype)
        assertEquals("tribute_paid", notice.constraint)

        // Sent with every notice, wherever it came from.
        assertNotNull(notice.file)
        assertNotNull(notice.line)
        assertNotNull(notice.routine)
        assertNotNull(notice.where)

        // severity is read from the non-localized field, so it is English on a localized server too
        assertEquals("NOTICE", notice.severity)

        session.close()
    }

    @Test
    fun `an instance set on the data source takes the notices in place of the class it names`() {
        TestNoticeHandler.lastNotice = null
        val received = mutableListOf<String>()

        val dataSource = OctaviusDataSource().apply {
            url = TestDatabase.URL
            user = TestDatabase.USER
            password = TestDatabase.PASSWORD
            noticeHandlerClassName = "io.github.octaviusframework.driver.notice.TestNoticeHandler"
            noticeHandler = object : NoticeHandler {
                override fun handleNotice(notice: PgNotice) {
                    received += notice.message
                }
            }
        }

        dataSource.getOctaviusSession().use { session ->
            session.createNativeQuery("DO $$ BEGIN RAISE NOTICE 'the omens are favourable'; END; $$;").execute()
        }

        assertEquals(listOf("the omens are favourable"), received)
        assertNull(TestNoticeHandler.lastNotice)
    }

    @Test
    fun `a handler that throws, an Error too, leaves the statement that raised the notice as it was`() {
        val failures = listOf<() -> Throwable>({ IllegalStateException("no augur on duty") }, { NotImplementedError() })
        for (failure in failures) {
            val dataSource = OctaviusDataSource().apply {
                url = TestDatabase.URL
                user = TestDatabase.USER
                password = TestDatabase.PASSWORD
                noticeHandler = object : NoticeHandler {
                    override fun handleNotice(notice: PgNotice) = throw failure()
                }
            }
            dataSource.getOctaviusSession().use { session ->
                session.createNativeQuery("DO $$ BEGIN RAISE NOTICE 'the augurs report a flight of crows'; END; $$;").execute()
                assertEquals(7, session.createNativeQuery("SELECT $1").fetchField<Int>(7))
            }
        }
    }
}
