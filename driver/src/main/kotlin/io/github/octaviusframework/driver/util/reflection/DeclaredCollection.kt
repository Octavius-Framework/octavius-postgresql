package io.github.octaviusframework.driver.util.reflection

import kotlin.reflect.KClass

/**
 * A read-only view of a list or a set, equal to it, that keeps the element class its property declares, as an
 * `Array<T>` keeps `T`.
 */
internal sealed interface DeclaredCollection {
    val elementClass: KClass<*>

    companion object {
        /** [collection] viewed with [elementClass], or [collection] itself where it is neither a list nor a set. */
        fun of(collection: Collection<*>, elementClass: KClass<*>): Collection<*> = when (collection) {
            is List<*> -> DeclaredList(collection, elementClass)
            is Set<*> -> DeclaredSet(collection, elementClass)
            else -> collection
        }
    }
}

private class DeclaredList(
    private val list: List<Any?>,
    override val elementClass: KClass<*>
) : AbstractList<Any?>(), DeclaredCollection {
    override val size: Int get() = list.size
    override fun get(index: Int): Any? = list[index]
    override fun iterator(): Iterator<Any?> = list.iterator()
}

private class DeclaredSet(
    private val set: Set<Any?>,
    override val elementClass: KClass<*>
) : AbstractSet<Any?>(), DeclaredCollection {
    override val size: Int get() = set.size
    override fun iterator(): Iterator<Any?> = set.iterator()

    // The set's own lookup, which a sorted set makes by its comparator rather than by equals.
    override fun contains(element: Any?): Boolean = set.contains(element)
}
