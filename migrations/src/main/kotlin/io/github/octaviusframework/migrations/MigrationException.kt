package io.github.octaviusframework.migrations

import io.github.octaviusframework.driver.exception.OctaviusException

/** What has to be put right before a run can go on. What is actually wrong is in `details` and in the cause. */
enum class MigrationExceptionReason {
    /**
     * One migration cannot be used: its name carries no version, its script opens a transaction of its own,
     * it declares a directive nobody knows, or its class has no constructor to call.
     */
    INVALID_MIGRATION,

    /** Two migrations claim the same identity - the same version, or the same script in two places. */
    DUPLICATE_MIGRATION,

    /**
     * The migrator was set up in a way it cannot work with: nowhere to look, a directory that is not there, a
     * version that is not one, or a session already in a transaction.
     */
    CONFIGURATION,

    /**
     * The migrations on disk and the ones in the history disagree: one has changed since it ran, a versioned
     * one the database has run is gone, or one arrived with a version below what is already applied.
     */
    VALIDATION_FAILED,

    /**
     * A previous run died in the middle of a migration that was not in a transaction, so part of it is
     * applied and part is not. Only a person can say what to do about that.
     */
    HISTORY_INCOMPLETE,

    /** A migration's own code threw something other than an [OctaviusException]; what it threw is the cause. */
    MIGRATION_FAILED
}

/**
 * A run the migrator refuses until something is put right, or a migration whose own code threw.
 *
 * What the server or the connection reports is never this: it is thrown as the driver's own exception, with the
 * migration it happened in on its [path].
 *
 * @property details What is actually wrong, naming the file, class or version it is wrong about.
 * @param cause What a migration or the class loader threw.
 */
class MigrationException(
    val reason: MigrationExceptionReason,
    val details: String? = null,
    cause: Throwable? = null
) : OctaviusException("MIGRATION_EXCEPTION:${reason.name}", cause = cause) {

    override fun getDetailedMessage(): String = buildString {
        appendLine("Reason: ${generateDeveloperMessage(reason)}")
        if (details != null) appendLine("Details: $details")
    }
}

/** `INVALID_MIGRATION` for [problem], its details opening with [origin]: the file, class or version it is about. */
internal fun invalidMigration(origin: String, problem: String) =
    MigrationException(MigrationExceptionReason.INVALID_MIGRATION, "$origin: $problem")

private fun generateDeveloperMessage(reason: MigrationExceptionReason): String =
    when (reason) {
        MigrationExceptionReason.INVALID_MIGRATION ->
            "A migration cannot be used as it stands - see the details for what is wrong with it."
        MigrationExceptionReason.DUPLICATE_MIGRATION ->
            "Two migrations claim the same identity, and there is no way to tell which one ran."
        MigrationExceptionReason.CONFIGURATION ->
            "The migrator cannot run the way it was set up. See the details for what has to change."
        MigrationExceptionReason.VALIDATION_FAILED ->
            "The migrations on disk do not line up with what this database has already run."
        MigrationExceptionReason.HISTORY_INCOMPLETE ->
            "A previous run stopped part-way through a migration and left the database between two states."
        MigrationExceptionReason.MIGRATION_FAILED ->
            "A migration's own code threw. See the path for which one, and the cause for what it threw."
    }
