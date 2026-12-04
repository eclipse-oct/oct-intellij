package org.typefox.oct.projectModel

import com.google.gson.Gson
import junit.framework.TestCase

class JvmProjectModelsTest : TestCase() {

    private val sha256 = "a".repeat(64)
    private val sha1 = "b".repeat(40)

    private fun artifact(fileName: String = "lib-1.0.jar", coordinates: Coordinates? = null) =
        Artifact(sha256, sha1, 10, fileName, coordinates, null)

    private fun model(modules: List<JvmModule>, libraries: Map<String, JvmLibrary>) =
        JvmProjectModel(JVM_PROJECT_MODEL_SCHEMA_VERSION, JdkInfo("21", null), modules, libraries)

    fun testUnknownSchemaVersionIsIgnored() {
        assertNull(JvmProjectModels.sanitize(model(emptyList(), emptyMap()).copy(schemaVersion = 2)))
        assertNull(JvmProjectModels.sanitize(null))
    }

    fun testArtifactsThatCouldEscapeTheCacheAreDropped() {
        val library = JvmLibrary("lib", listOf(
            artifact("../../.bashrc"),
            artifact("a/b.jar"),
            artifact(".."),
            artifact().copy(sha256 = "../x"),
            artifact("ok.jar", Coordinates("../evil", "a", "1", null, "jar")),
        ), emptyList())
        val sanitized = JvmProjectModels.sanitize(model(emptyList(), mapOf("lib" to library)))!!
        val classes = sanitized.libraries.getValue("lib").classes
        assertEquals(listOf("ok.jar"), classes.map { it.fileName })
        assertNull("unsafe coordinates are dropped", classes.single().coordinates)
    }

    fun testUnsafePathsAndDanglingDependenciesAreDropped() {
        val module = JvmModule("app", "JDK_21",
            contentRoots = listOf("root/app", "../etc", "/abs", "root/./x"),
            sourceRoots = listOf(SourceRoot("root/app/src", SourceRootKind.SOURCE, false, null),
                SourceRoot("root/app/other", "weird", false, null)),
            excludedRoots = listOf("root/app/target"),
            dependencies = listOf(
                JvmDependency(null, "lib", DependencyScopes.COMPILE, false),
                JvmDependency(null, "missing", DependencyScopes.COMPILE, false),
                JvmDependency("unknown-module", null, DependencyScopes.COMPILE, false),
                JvmDependency(null, "lib", "weird-scope", false),
            ))
        val sanitized = JvmProjectModels.sanitize(model(listOf(module), mapOf("lib" to JvmLibrary("lib", listOf(artifact()), emptyList()))))!!
        val result = sanitized.modules.single()
        assertEquals(listOf("root/app"), result.contentRoots)
        assertEquals(listOf("root/app/src"), result.sourceRoots.map { it.path })
        assertEquals(listOf("lib"), result.dependencies.map { it.library })
    }

    fun testFieldsMissingInJsonBecomeEmpty() {
        val parsed = Gson().fromJson("""{"schemaVersion":1,"modules":[{"name":"app"}],"libraries":{"l":{"classes":[{"sha256":"$sha256","sha1":"$sha1","size":1,"fileName":"x.jar"}]}}}""",
            JvmProjectModel::class.java)
        val sanitized = JvmProjectModels.sanitize(parsed)!!
        assertEquals(emptyList<String>(), sanitized.modules.single().contentRoots)
        assertEquals("l", sanitized.libraries.getValue("l").name)
        assertEquals(emptyList<Artifact>(), sanitized.libraries.getValue("l").sources)
        assertNull(sanitized.jdk)
    }

    fun testHashChangesWithModel() {
        val a = model(emptyList(), emptyMap())
        assertEquals(JvmProjectModels.hash(a), JvmProjectModels.hash(a.copy()))
        assertFalse(JvmProjectModels.hash(a) == JvmProjectModels.hash(a.copy(jdk = JdkInfo("17", null))))
    }
}
