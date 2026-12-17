package io.github.octaviusframework.client.transaction

import io.github.octaviusframework.client.query.RunnableQuery
import io.github.octaviusframework.driver.exception.InvalidOperationException

/**
 * Renders a value as the chain that will produce it, source first, never with a literal's value. A handle is
 * rendered by its place in [stepIndices]; without them it has no number to give.
 */
internal fun describeValue(
    value: TransactionValue<*>,
    stepIndices: Map<StepHandle<*>, Int>? = null
): String = when (value) {
    is TransactionValue.Value -> "literal"

    is StepHandle<*> -> when {
        stepIndices == null -> "a step"
        else -> stepIndices[value]?.let { "step $it" } ?: "a step of another plan"
    }

    is TransactionValue.Transformed<*, *> ->
        "${describeValue(value.source, stepIndices)}.map(#${value.position})"
}

/** As [describeValue], for the one thing that goes among a step's parameters without being one. */
private fun describeParameter(value: Any?, stepIndices: Map<StepHandle<*>, Int>): String = when (value) {
    is SpreadParameters -> describeValue(value.source, stepIndices)
    is TransactionValue<*> -> describeValue(value, stepIndices)
    else -> "literal"
}

/** What a plan will do, as text: one block per step with its index, its SQL, and where each parameter comes from. */
internal fun describePlan(entries: List<TransactionPlan.PlannedStep>): String {
    if (entries.isEmpty()) return "TransactionPlan, no steps"

    val indices = stepIndices(entries)

    return buildString {
        appendLine("TransactionPlan, ${entries.size} ${if (entries.size == 1) "step" else "steps"}")

        entries.forEachIndexed { index, step ->
            appendLine()
            appendLine("step $index")
            appendLine(renderSql(step.query).prependIndent("  "))

            // A spread is shown as one, its made-up key being no parameter. Padded to the longest label so the
            // arrows line up and the sources read as a column.
            val labels = step.params.map { (name, value) ->
                (if (value is SpreadParameters) "spread" else "@$name") to value
            }
            val width = labels.maxOfOrNull { it.first.length } ?: 0
            for ((label, value) in labels) {
                appendLine("  ${label.padEnd(width)} <- ${describeParameter(value, indices)}")
            }
        }
    }.trimEnd()
}

/** A step's SQL, or in its place why it cannot be rendered, so the other steps are still described. */
private fun renderSql(query: RunnableQuery<*>): String =
    try {
        query.toSql().trim()
    } catch (e: InvalidOperationException) {
        "<this query cannot be rendered: ${e.details}>"
    }
