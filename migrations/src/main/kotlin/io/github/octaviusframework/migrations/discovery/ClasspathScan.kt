package io.github.octaviusframework.migrations.discovery

import io.github.classgraph.ClassGraph
import io.github.classgraph.ClassInfo
import io.github.classgraph.Resource
import io.github.classgraph.ScanResult
import io.github.octaviusframework.migrations.MigratorConfig
import io.github.octaviusframework.migrations.OctaviusMigration

/**
 * One scan of the classpath for all of [configs], which each then ask for what lies under their own locations.
 *
 * ClassGraph, because a classpath path can be a jar inside a jar or a Spring Boot fat jar. Nothing is scanned where no
 * config names a place on the classpath.
 *
 * @param classLoader Where to look, for every one of [configs]; `null` for ClassGraph's own choice.
 */
internal class ClasspathScan(classLoader: ClassLoader?, configs: List<MigratorConfig>) : AutoCloseable {

    private val result: ScanResult? = run {
        val paths = configs.flatMap { classpathPaths(it.sqlLocations) }
        val packages = configs.flatMap { it.codePackages }
        if (paths.isEmpty() && packages.isEmpty()) return@run null

        val graph = ClassGraph().acceptPaths(*paths.toTypedArray())
        if (packages.isNotEmpty()) {
            graph.enableClassInfo().ignoreClassVisibility().acceptPackages(*packages.toTypedArray())
        }
        if (classLoader != null) graph.overrideClassLoaders(classLoader)
        graph.scan()
    }

    /** Every resource under those of [locations] that are on the classpath, subdirectories included. */
    fun resourcesUnder(locations: List<String>): List<Resource> {
        val places = classpathPaths(locations).map(::under)
        return result?.allResources.orEmpty().filter { resource -> places.any { it.matches(resource.path) } }
    }

    /** Every class under any of [packages] that is an [OctaviusMigration], abstract ones and interfaces aside. */
    fun migrationsUnder(packages: List<String>): List<ClassInfo> {
        // Without a package to look in, the scan may have read no classes at all, and would refuse to be asked.
        if (packages.isEmpty()) return emptyList()
        val places = packages.map { under(it.replace('.', '/')) }
        return result?.getClassesImplementing(OctaviusMigration::class.java.name).orEmpty()
            .filter { !it.isAbstract && !it.isInterface }
            .filter { classInfo -> places.any { it.matches(classInfo.name.replace('.', '/')) } }
    }

    override fun close() {
        result?.close()
    }

    /** Those of [locations] that are on the classpath, without the prefix. */
    private fun classpathPaths(locations: List<String>): List<String> =
        locations.filterNot { it.startsWith(SqlSources.FILESYSTEM_PREFIX) }
            .map { it.removePrefix(SqlSources.CLASSPATH_PREFIX) }

    /**
     * What lies under [location], read as ClassGraph reads an accepted path: either slash, `.` and `..` resolved, `*`
     * within one segment and `**` for any number of them.
     */
    private fun under(location: String): Regex {
        val segments = mutableListOf<String>()
        for (segment in location.replace('\\', '/').split('/')) {
            when (segment) {
                "", "." -> {}
                ".." -> segments.removeLastOrNull()
                else -> segments += segment
            }
        }
        val prefix = segments.joinToString("") { segment ->
            if (segment == "**") "(?:[^/]+/)*"
            else segment.split("*").joinToString("[^/]*") { Regex.escape(it) } + "/"
        }
        return Regex("$prefix.*")
    }
}
