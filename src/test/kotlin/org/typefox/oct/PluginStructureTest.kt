package org.typefox.oct

import junit.framework.TestCase
import java.io.File

/**
 * The Java project model is an optional feature: everything in [OPTIONAL_PACKAGE] is registered in
 * oct-java.xml and only loaded if the Java plugin is present. Code that is always loaded must not
 * reference it, or the plugin fails with NoClassDefFoundError in IDEs without Java (e.g. WebStorm).
 *
 * The artifact transfer it uses ([ARTIFACTS_PACKAGE]) is core code: registered in plugin.xml, and
 * covered by the checks for core code above, so it can't depend on the Java feature either.
 */
class PluginStructureTest : TestCase() {

    private val sources = File("src/main/kotlin")
    private val resources = File("src/main/resources/META-INF")

    fun testCoreCodeDoesNotReferenceTheJavaFeature() {
        val offenders = coreFiles().filter { file -> file.readText().contains(OPTIONAL_PACKAGE) }
        assertEquals("Core files referencing $OPTIONAL_PACKAGE (register it through SessionExtension instead)",
            emptyList<String>(), offenders.map { it.path })
    }

    fun testCoreCodeDoesNotUseJavaPluginClasses() {
        val offenders = coreFiles().filter { file -> JAVA_PLUGIN_IMPORT.containsMatchIn(file.readText()) }
        assertEquals("Core files importing Java plugin classes (move the code to $OPTIONAL_PACKAGE)",
            emptyList<String>(), offenders.map { it.path })
    }

    fun testOnlyTheOptionalDescriptorRegistersTheJavaFeature() {
        assertTrue("run the tests from the project directory", resources.isDirectory)
        val offenders = resources.listFiles()!!.filter { it.name.endsWith(".xml") && it.name != "oct-java.xml" }
            .filter { it.readText().contains(OPTIONAL_PACKAGE) }
        assertEquals(emptyList<String>(), offenders.map { it.path })
    }

    fun testArtifactTransferIsPartOfTheCorePlugin() {
        val artifactsDir = File(sources, ARTIFACTS_PACKAGE.replace('.', '/'))
        assertTrue("$ARTIFACTS_PACKAGE exists", artifactsDir.isDirectory)
        assertTrue("$ARTIFACTS_PACKAGE is core code", coreFiles().any { it.startsWith(artifactsDir) })
        assertTrue("plugin.xml registers the artifact extension",
            File(resources, "plugin.xml").readText().contains("$ARTIFACTS_PACKAGE.ArtifactSharingExtension"))
    }

    private fun coreFiles(): List<File> {
        assertTrue("run the tests from the project directory", sources.isDirectory)
        val optionalDir = File(sources, OPTIONAL_PACKAGE.replace('.', '/'))
        return sources.walk().filter { it.isFile && it.extension == "kt" && !it.startsWith(optionalDir) }.toList()
    }

    private companion object {
        const val OPTIONAL_PACKAGE = "org.typefox.oct.javaProjectModel"
        const val ARTIFACTS_PACKAGE = "org.typefox.oct.artifacts"
        /** Packages of the Java plugin (com.intellij.java) that the platform doesn't have. */
        val JAVA_PLUGIN_IMPORT = Regex(
            """^import (com\.intellij\.openapi\.projectRoots\.JavaSdk|com\.intellij\.openapi\.module\.JavaModuleType|""" +
                """com\.intellij\.openapi\.module\.LanguageLevelUtil|com\.intellij\.pom\.java\.|org\.jetbrains\.jps\.model\.java\.)""",
            RegexOption.MULTILINE)
    }
}
