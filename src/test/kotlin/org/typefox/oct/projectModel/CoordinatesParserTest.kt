package org.typefox.oct.projectModel

import junit.framework.TestCase
import java.nio.file.Files
import java.nio.file.Paths
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CoordinatesParserTest : TestCase() {

    fun testMavenLibraryName() {
        assertEquals(Coordinates("com.google.guava", "guava", "33.0.0-jre", null, "jar"),
            CoordinatesParser.fromLibraryName("Maven: com.google.guava:guava:33.0.0-jre", "guava-33.0.0-jre.jar"))
    }

    fun testMavenLibraryNameWithTypeAndClassifier() {
        assertEquals(Coordinates("org.example", "lib", "1.0", "tests", "jar"),
            CoordinatesParser.fromLibraryName("Maven: org.example:lib:test-jar:tests:1.0", "lib-1.0-tests.jar"))
    }

    fun testSourcesJarOfLibraryGetsClassifierFromFileName() {
        assertEquals(Coordinates("junit", "junit", "4.13.2", "sources", "jar"),
            CoordinatesParser.fromLibraryName("Gradle: junit:junit:4.13.2", "junit-4.13.2-sources.jar"))
    }

    fun testGradleLibraryNameWithExtension() {
        assertEquals(Coordinates("org.jetbrains", "annotations", "24.0.0", null, "jar"),
            CoordinatesParser.fromLibraryName("Gradle: org.jetbrains:annotations:24.0.0@jar", "annotations-24.0.0.jar"))
    }

    fun testLibraryNameThatDoesNotFitTheFile() {
        assertNull(CoordinatesParser.fromLibraryName("Maven: org.example:lib:1.0", "other-1.0.jar"))
        assertNull(CoordinatesParser.fromLibraryName("my-libs", "lib-1.0.jar"))
        assertNull(CoordinatesParser.fromLibraryName(null, "lib-1.0.jar"))
    }

    fun testMavenRepositoryPath() {
        val path = Paths.get("/home/user/.m2/repository/org/apache/commons/commons-lang3/3.14.0/commons-lang3-3.14.0.jar")
        assertEquals(Coordinates("org.apache.commons", "commons-lang3", "3.14.0", null, "jar"), CoordinatesParser.fromPath(path))
    }

    fun testGradleCachePath() {
        val path = Paths.get("/home/user/.gradle/caches/modules-2/files-2.1/org.slf4j/slf4j-api/2.0.9/7cf2726fdcfbc8610f9a71fb3ed639871f315340/slf4j-api-2.0.9-sources.jar")
        assertEquals(Coordinates("org.slf4j", "slf4j-api", "2.0.9", "sources", "jar"), CoordinatesParser.fromPath(path))
    }

    fun testPathOutsideRepositories() {
        assertNull(CoordinatesParser.fromPath(Paths.get("/home/user/project/lib/foo-1.0.jar")))
    }

    fun testPomProperties() {
        val dir = Files.createTempDirectory("oct-test")
        try {
            val jar = dir.resolve("demo-2.1.jar")
            ZipOutputStream(Files.newOutputStream(jar)).use { zip ->
                zip.putNextEntry(ZipEntry("META-INF/maven/com.example/demo/pom.properties"))
                zip.write("groupId=com.example\nartifactId=demo\nversion=2.1\n".toByteArray())
                zip.closeEntry()
            }
            assertEquals(Coordinates("com.example", "demo", "2.1", null, "jar"), CoordinatesParser.fromPomProperties(jar))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    fun testRepositoryHint() {
        val dir = Files.createTempDirectory("oct-test")
        try {
            val jar = dir.resolve("lib-1.0.jar")
            Files.write(jar, byteArrayOf(1))
            Files.writeString(dir.resolve("_remote.repositories"), "#NOTE\nlib-1.0.jar>central=\nlib-1.0.pom>central=\n")
            assertEquals("central", CoordinatesParser.repositoryHint(jar))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
