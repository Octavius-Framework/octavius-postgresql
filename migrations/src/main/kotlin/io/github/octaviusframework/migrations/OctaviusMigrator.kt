/*
 *                      ____   _____ _______  __      _______ _    _  _____
 *                     / __ \ / ____|__   __|/\ \    / /_   _| |  | |/ ____|
 *                    | |  | | |       | |  /  \ \  / /  | | | |  | | (___
 *                    | |  | | |       | | / /\ \ \/ /   | | | |  | |\___ \
 *                    | |__| | |____   | |/ ____ \  /   _| |_| |__| |____) |
 *                     \____/ \_____|  |_/_/    \_\/   |_____|\____/|_____/
 *                   --------------------------------------------------------
 *                                      OCTAVIUS MIGRATIONS
 *                   --------------------------------------------------------
 */
package io.github.octaviusframework.migrations

import io.github.octaviusframework.driver.exception.ConcurrencyException
import io.github.octaviusframework.driver.jdbc.getOctaviusSession
import io.github.octaviusframework.driver.session.OctaviusSession
import io.github.octaviusframework.driver.session.TransactionState
import io.github.octaviusframework.migrations.discovery.DiscoveredMigration
import io.github.octaviusframework.migrations.discovery.MigrationDiscovery
import io.github.octaviusframework.migrations.discovery.label
import io.github.octaviusframework.migrations.execution.MigrationInfo
import io.github.octaviusframework.migrations.execution.MigrationReport
import io.github.octaviusframework.migrations.execution.MigrationRunner
import io.github.octaviusframework.migrations.execution.MigrationStatus
import io.github.octaviusframework.migrations.execution.MigrationValidation
import io.github.octaviusframework.migrations.history.MigrationHistory
import io.github.octaviusframework.migrations.history.MigrationLock
import io.github.oshai.kotlinlogging.KotlinLogging
import javax.sql.DataSource

private val logger = KotlinLogging.logger {}

/**
 * Brings a database up to date with the migrations in this application.
 *
 * ```kotlin
 * val report = OctaviusMigrator(
 *     dataSource,
 *     MigratorConfig(
 *         sqlLocations = listOf("db/migration"),
 *         codePackages = listOf("com.roma.migrations")
 *     )
 * ).migrate()
 *
 * logger.info { "Octavius: $report" }
 * ```
 *
 * A run holds one session, and an advisory lock from before the history table is read until after the last
 * migration, so two instances starting together run once and wait once.
 *
 * There is no `undo`: a migration that turns out to be wrong is corrected by one that comes after it.
 */
class OctaviusMigrator private constructor(
    private val dataSource: DataSource?,
    private val borrowedSession: OctaviusSession?,
    private val config: MigratorConfig
) {

    /**
     * @param dataSource Where to get the session from. One is borrowed for the run and returned after it.
     * @param config Where to look for migrations, and what to allow.
     */
    constructor(dataSource: DataSource, config: MigratorConfig = MigratorConfig()) :
        this(dataSource, null, config)

    private val history = MigrationHistory(config.historySchema, config.historyTable)
    private val lock = MigrationLock(config.historySchema, config.historyTable, config.lockTimeout)
    private val runner = MigrationRunner(history)

    // Parsed by the config, which refuses a value that is not a version at the point it was written down.
    private val baselineVersion = config.parsedBaselineVersion
    private val target = config.parsedTarget

    /**
     * Applies every migration this database has not run, in version order.
     *
     * Refuses before touching anything where the migrations and the history disagree - see
     * [MigrationStatus] for what each disagreement is called and [MigrationException] for what is raised.
     * What the server or the connection reports, in a migration or in the wait for the lock, is thrown as the
     * driver's own exception.
     *
     * A run ends with `reloadTypes()`, so a type the migrations created maps from the next query on, whichever session
     * runs it and whichever instance applied them.
     *
     * @return What was applied, read back from the history table. Empty where the database was already up
     * to date.
     * @throws MigrationException where the run is refused, or a migration's own code threw.
     * @throws ConcurrencyException where the wait for the migration lock ran out, or a migration lost to another
     * transaction. The same run again may well go through.
     */
    fun migrate(): MigrationReport = withSession { session ->
        val startedAt = System.nanoTime()
        val report = applyMissing(session, MigrationDiscovery.discover(config), startedAt)

        // The catalog was read when the first connection opened, before the migrations created their types. Also where
        // this run applied nothing: another instance may have applied them since.
        session.reloadTypes()
        report
    }

    /**
     * Applies those of [discovered] the history has not recorded, under this history's lock.
     *
     * @param reloadTypes Whether to read the type catalog again before the first of them, for a run whose session has
     * been through another history already: that may have created a type a Kotlin migration here maps.
     */
    private fun applyMissing(
        session: OctaviusSession,
        discovered: List<DiscoveredMigration>,
        startedAt: Long,
        reloadTypes: Boolean = false
    ): MigrationReport =
        lock.withLock(session) {
            if (!history.exists(session)) history.bootstrap(session)

            var recorded = history.readAll(session)
            // An empty history, not a missing one: a run that failed on its first migration leaves the table behind.
            if (baselineVersion != null && recorded.isEmpty()) {
                logger.info { "Nothing has run here yet - adopting this database at version ${baselineVersion.canonical}" }
                history.recordBaseline(session, baselineVersion)
                recorded = history.readAll(session)
            }

            val infos = MigrationValidation.merge(discovered, recorded, target)
            MigrationValidation.refuse(infos, config.outOfOrder)

            val newer = infos.filter { it.status == MigrationStatus.NEWER }
            if (newer.isNotEmpty()) {
                logger.warn {
                    "The database has run ${newer.joinToString(", ") { it.label }}, newer than every migration " +
                        "this application has - going past"
                }
            }

            val runnable = MigrationValidation.toRun(infos).map { it.script }.toSet()
            val toRun = discovered.filter { it.script in runnable }

            if (toRun.isEmpty()) {
                logger.info { "Database is up to date; nothing to apply" }
                return@withLock MigrationReport(emptyList(), elapsedMs(startedAt))
            }

            if (reloadTypes) session.reloadTypes()
            for (migration in toRun) {
                logger.info { "Applying ${migration.label} (${migration.origin})" }
                runner.run(session, migration)
            }

            // Read back: `installed_on` and `installed_by` are the database's answers, not ours.
            val applied = history.readAll(session).filter { it.script in runnable }
            val report = MigrationReport(applied, elapsedMs(startedAt))
            logger.info { "Octavius applied ${applied.size} migrations in ${report.durationMs}ms" }
            report
        }

    /**
     * What the run would do, without doing any of it.
     *
     * Takes no lock and creates nothing - a database with no history table answers with every migration
     * [MigrationStatus.PENDING] rather than getting one. What the history disagrees with is listed, not refused: a
     * checksum that has drifted comes back as [MigrationStatus.CHANGED].
     *
     * @return Every migration this application knows about and every one the database has run, merged.
     * @throws MigrationException for a migration that cannot be used, such as one with a wrong name.
     */
    fun info(): List<MigrationInfo> = withSession { session ->
        merged(session, MigrationDiscovery.discover(config))
    }

    /**
     * Refuses what [migrate] would refuse, and applies nothing.
     *
     * Creates nothing either, so a role that can read the history table is enough to run it. It waits for the
     * migration lock: a run in progress has rows that look half-applied until it finishes.
     *
     * @return The same list as [info]. A [MigrationStatus.PENDING] migration is not refused, being what the next
     * run is for; a caller that must have none looks for them here.
     * @throws MigrationException for anything [migrate] would refuse.
     * @throws ConcurrencyException where the wait for the migration lock ran out.
     */
    fun validate(): List<MigrationInfo> = withSession { session ->
        val discovered = MigrationDiscovery.discover(config)

        lock.withLock(session) {
            val infos = merged(session, discovered)
            MigrationValidation.refuse(infos, config.outOfOrder)
            infos
        }
    }

    /** What was found beside what has run, where a database with no history table has run nothing. */
    private fun merged(session: OctaviusSession, discovered: List<DiscoveredMigration>): List<MigrationInfo> {
        val applied = if (history.exists(session)) history.readAll(session) else emptyList()
        return MigrationValidation.merge(discovered, applied, target)
    }

    private fun <T> withSession(block: (OctaviusSession) -> T): T {
        if (borrowedSession != null) {
            requireAutoCommit(borrowedSession)
            return block(borrowedSession)
        }
        return dataSource!!.getOctaviusSession().use { session ->
            requireAutoCommit(session)
            block(session)
        }
    }

    private fun elapsedMs(startedAt: Long): Long = (System.nanoTime() - startedAt) / 1_000_000

    companion object {
        /**
         * A migrator running on a session you already hold, rather than one borrowed from a `DataSource`.
         *
         * For tests, and for code that has a session open and wants the run on that one. The session must be
         * in auto-commit: the run manages transactions itself, and nesting it inside one of yours would let
         * a migration be recorded as applied while its work was still uncommitted.
         */
        fun onSession(session: OctaviusSession, config: MigratorConfig = MigratorConfig()): OctaviusMigrator =
            OctaviusMigrator(null, session, config)

        /**
         * Runs [migrate] for each of [configs] in turn, for an application that keeps several histories in one
         * database, such as one per schema.
         *
         * They share one session, one scan of the classpath and the `reloadTypes()` at the end, and a Kotlin migration
         * maps a type that a history before its own created. Every migration is found before the first one runs, so one
         * that cannot be used stops all of them. A run that fails ends it there, and what the histories before it
         * applied stays.
         *
         * @param configs One for each history, in the order to run them.
         * @return What each of them applied, in the same order.
         * @throws MigrationException as [migrate] throws it, for any of them.
         * @throws ConcurrencyException as [migrate] throws it, for any of them.
         */
        fun migrateAll(dataSource: DataSource, configs: List<MigratorConfig>): List<MigrationReport> =
            dataSource.getOctaviusSession().use { session ->
                requireAutoCommit(session)
                val discovered = MigrationDiscovery.discoverAll(configs)

                val reports = configs.zip(discovered).mapIndexed { index, (config, found) ->
                    OctaviusMigrator(null, session, config)
                        .applyMissing(session, found, startedAt = System.nanoTime(), reloadTypes = index > 0)
                }

                session.reloadTypes()
                reports
            }

        private fun requireAutoCommit(session: OctaviusSession) {
            if (!session.autoCommit || session.transactionState != TransactionState.IDLE) {
                throw MigrationException(
                    MigrationExceptionReason.CONFIGURATION,
                    "This session already has a transaction open. The run opens and commits transactions of its " +
                        "own - one per migration - so it cannot be nested inside one: a migration would be " +
                        "recorded as applied while its work sat uncommitted in somebody else's transaction."
                )
            }
        }
    }
}
