package com.roma.census

import io.github.octaviusframework.driver.exception.OctaviusException
import io.github.octaviusframework.migrations.MigratorConfig
import io.github.octaviusframework.migrations.OctaviusMigrator
import kotlin.system.exitProcess

/**
 * The census's migrations: what startup applies, and what the `dbMigrate`, `dbInfo` and `dbValidate` Gradle tasks
 * run with none of the rest of the application around them. One [config] for both, so the two cannot disagree.
 */
object Migrations {

    val config = MigratorConfig(codePackages = listOf("com.roma.census.migrations"))

    @JvmStatic
    fun main(args: Array<String>) {
        System.setProperty("kotlin-logging.logStartupMessage", "false")

        val status = censusDataSource().use { dataSource ->
            val migrator = OctaviusMigrator(dataSource, config)
            try {
                when (args.singleOrNull()) {
                    "migrate" -> println(migrator.migrate())
                    "info" -> migrator.info().forEach(::println)
                    "validate" -> migrator.validate().forEach(::println)
                    else -> {
                        System.err.println("Usage: Migrations migrate|info|validate")
                        return@use 2
                    }
                }
                0
            } catch (e: OctaviusException) {
                System.err.println(e)
                1
            }
        }
        exitProcess(status)
    }
}
