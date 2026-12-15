package io.github.octaviusframework.driver.spring

import io.github.octaviusframework.testsupport.TestDatabase
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.AutoConfigureOrder
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration
import org.springframework.boot.transaction.autoconfigure.TransactionManagerCustomizationAutoConfiguration
import org.springframework.boot.transaction.autoconfigure.TransactionManagerCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.core.Ordered
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionManager
import org.springframework.transaction.support.TransactionTemplate
import javax.sql.DataSource
import org.springframework.beans.factory.getBean

class OctaviusSpringAutoConfigurationTest {

    private val contextRunner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(OctaviusSpringAutoConfiguration::class.java, DataSourceAutoConfiguration::class.java))
        .withPropertyValues(
            "spring.datasource.url=${TestDatabase.URL}",
            "spring.datasource.username=${TestDatabase.USER}",
            "spring.datasource.password=${TestDatabase.PASSWORD}",
            "spring.datasource.driver-class-name=io.github.octaviusframework.driver.jdbc.OctaviusDriver"
        )

    @Test
    fun `contributes a template and a transaction manager by default`() {
        contextRunner.run { context ->
            assertTrue(context.containsBean("octaviusTemplate"))
            assertInstanceOf(OctaviusJdbcTransactionManager::class.java, context.getBean<PlatformTransactionManager>())
        }
    }

    @Test
    fun `its transaction manager comes ahead of Boot's own, whatever the class names sort to`() {
        // Boot sorts auto-configurations by name before anything else, and io.github already sorts ahead of
        // org.springframework. An auto-configuration ordered first that runs after TransactionAutoConfiguration
        // pulls Boot's transaction manager forward with it, so only a declared ordering keeps Octavius's first.
        contextRunner
            .withConfiguration(
                AutoConfigurations.of(
                    DataSourceTransactionManagerAutoConfiguration::class.java,
                    TransactionAutoConfiguration::class.java,
                    AfterTransactionAutoConfiguration::class.java
                )
            )
            .run { context ->
                assertInstanceOf(OctaviusJdbcTransactionManager::class.java, context.getBean<PlatformTransactionManager>())
                // TransactionAutoConfiguration saw the one transaction manager and built its template on it.
                assertNotNull(context.getBean<TransactionTemplate>())
            }
    }

    @Test
    fun `a template of the application's replaces its own`() {
        contextRunner.withUserConfiguration(CustomTemplateConfiguration::class.java).run { context ->
            assertTrue(context.containsBean("customOctaviusTemplate"))
            assertFalse(context.containsBean("octaviusTemplate"))
        }
    }

    @Test
    fun `a bean created before it can inject its transaction manager as OctaviusJdbcTransactionManager`() {
        contextRunner.withUserConfiguration(TransactionManagerConsumerConfiguration::class.java).run { context ->
            assertNull(context.startupFailure)
            assertSame(context.getBean<OctaviusJdbcTransactionManager>(), context.getBean<TransactionManagerConsumer>().manager)
        }
    }

    @Test
    fun `any TransactionManager of the application's replaces its own, one that is not a PlatformTransactionManager included`() {
        contextRunner.withUserConfiguration(ReactiveStyleTransactionManagerConfiguration::class.java).run { context ->
            assertNull(context.startupFailure)
            assertFalse(context.containsBean("transactionManager"))
            assertTrue(context.getBeansOfType(PlatformTransactionManager::class.java).isEmpty())
        }
    }

    @Test
    fun `Boot's transaction manager customizers reach its transaction manager`() {
        contextRunner
            .withConfiguration(AutoConfigurations.of(TransactionManagerCustomizationAutoConfiguration::class.java))
            .withUserConfiguration(TransactionScopeCustomizerConfiguration::class.java)
            .withPropertyValues("spring.transaction.default-timeout=2s")
            .run { context ->
                val manager = context.getBean<OctaviusJdbcTransactionManager>()
                assertEquals(TransactionTimeoutScope.TRANSACTION, manager.timeoutScope)
                assertEquals(2, manager.defaultTimeout)
            }
    }

    @Test
    fun `contributes nothing when several DataSources have no primary`() {
        contextRunner.withUserConfiguration(TwoDataSourcesConfiguration::class.java).run { context ->
            assertNull(context.startupFailure)
            assertFalse(context.containsBean("octaviusTemplate"))
            assertFalse(context.containsBean("transactionManager"))
        }
    }

    @Test
    fun `builds on the primary DataSource when there are several`() {
        contextRunner.withUserConfiguration(TwoDataSourcesConfiguration::class.java, PrimaryDataSourceConfiguration::class.java)
            .run { context ->
                assertNull(context.startupFailure)
                assertTrue(context.containsBean("octaviusTemplate"))
                val primary = context.getBean("primaryDataSource")
                assertSame(primary, context.getBean<OctaviusJdbcTransactionManager>().dataSource)
            }
    }

    @AutoConfiguration(after = [TransactionAutoConfiguration::class])
    @AutoConfigureOrder(Ordered.HIGHEST_PRECEDENCE)
    open class AfterTransactionAutoConfiguration

    @Configuration
    open class CustomTemplateConfiguration {
        @Bean
        open fun customOctaviusTemplate(dataSource: DataSource): OctaviusTemplate {
            return OctaviusTemplate(dataSource)
        }
    }

    @Configuration
    open class TransactionScopeCustomizerConfiguration {
        @Bean
        open fun transactionScope() = TransactionManagerCustomizer<OctaviusJdbcTransactionManager> {
            it.timeoutScope = TransactionTimeoutScope.TRANSACTION
        }
    }

    class TransactionManagerConsumer(val manager: OctaviusJdbcTransactionManager)

    // User configuration is instantiated before auto-configuration, so the type has to be known from the declaration.
    @Configuration
    open class TransactionManagerConsumerConfiguration {
        @Bean
        open fun transactionManagerConsumer(manager: OctaviusJdbcTransactionManager) = TransactionManagerConsumer(manager)
    }

    // Stands in for a reactive one, such as R2DBC's: a TransactionManager, but not a PlatformTransactionManager.
    @Configuration
    open class ReactiveStyleTransactionManagerConfiguration {
        @Bean
        open fun customTransactionManager(): TransactionManager = object : TransactionManager {}
    }

    @Configuration
    open class TwoDataSourcesConfiguration {
        @Bean
        open fun senatusDataSource(): DataSource = testDataSource()

        @Bean
        open fun curiaDataSource(): DataSource = testDataSource()
    }

    @Configuration
    open class PrimaryDataSourceConfiguration {
        @Bean
        @Primary
        open fun primaryDataSource(): DataSource = testDataSource()
    }

    companion object {
        private fun testDataSource() = DriverManagerDataSource(TestDatabase.URL, TestDatabase.USER, TestDatabase.PASSWORD)
    }
}
