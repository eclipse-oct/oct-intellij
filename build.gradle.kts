import org.apache.tools.ant.taskdefs.condition.Os
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.net.URI
import java.util.Base64

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.3.0"
    id("org.jetbrains.intellij.platform") version "2.17.0"
}

group = "org.typefox"
version = "0.3.1"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    implementation("org.eclipse.lsp4j:org.eclipse.lsp4j.jsonrpc:0.24.0")
    implementation("org.msgpack:jackson-dataformat-msgpack:0.9.12")
    implementation("org.msgpack:msgpack-core:0.9.9")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.18.3") {
        // The IDE provides the Kotlin standard library (see kotlin.stdlib.default.dependency in
        // gradle.properties). A bundled older one breaks the IDE's coroutines, e.g. in tests.
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
    }

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.opentest4j:opentest4j:1.3.0")

    intellijPlatform {
        intellijIdea("2026.1.4")
        // Optional at runtime (see oct-java.xml): the Java project model is only shared in IDEs with Java support.
        bundledPlugin("com.intellij.java")
        pluginVerifier()
        zipSigner()
        testFramework(TestFrameworkType.Platform)
        testFramework(TestFrameworkType.Plugin.Java)
    }
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "252.28539.54"
        }
    }
}

intellijPlatformTesting {
    runIde {
        register("runIde2") {
            task {
                // Debug port for `runIde2 --debug-jvm`, so it can run alongside runIde on 5005
                debugOptions {
                    port.set(5006)
                }
            }
            prepareSandboxTask {
                // Set the custom sandbox path
                sandboxDirectory.set(layout.buildDirectory.dir("idea-sandbox-2"))
            }
        }
    }
}

tasks {
    // Set the JVM compatibility versions
    withType<JavaCompile> {
        sourceCompatibility = "17"
        targetCompatibility = "17"
    }
    withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }

    signPlugin {
        certificateChain.set(System.getenv("CERTIFICATE_CHAIN")?.let {
            String(Base64.getDecoder().decode(it))
        })
        privateKey.set(System.getenv("PRIVATE_KEY")?.let {
            String(Base64.getDecoder().decode(it))
        })
    }

    publishPlugin {
        token.set(System.getenv("PUBLISH_TOKEN"))
    }

    prepareSandbox {
        dependsOn("copyExecutableToResources")
    }

    processResources {
        dependsOn("copyExecutableToResources")
    }
}

val octProjectPath = (project.findProperty("org.typefox.oct-project-path") as String?)?.takeIf { it.isNotBlank() }

// oct-service-process can't be built per-OS by a JetBrains plugin release, so when no local
// open-collaboration-tools checkout is configured, download the prebuilt executable for every
// supported OS from the open-collaboration-tools GitHub release instead.
val octServiceProcessVersion = "0.4.0"
val octServiceProcessReleaseUrl =
    "https://github.com/eclipse-oct/open-collaboration-tools/releases/download/service-process-v$octServiceProcessVersion"

data class ServiceProcessTarget(val os: String, val assetSuffix: String, val executableSuffix: String)

val serviceProcessTargets = listOf(
    ServiceProcessTarget("win", "windows-x64.exe", ".exe"),
    ServiceProcessTarget("linux", "linux-x64", ""),
    ServiceProcessTarget("mac", "macos-x64", ""),
)

// Records which release the executables in src/main/resources/bin come from, so that changing
// octServiceProcessVersion downloads them again. Deleted when a local build is copied there.
val serviceProcessVersionMarker = file("$projectDir/src/main/resources/bin/service-process-version")

tasks.register("downloadServiceProcessExecutables") {
    val outputDir = file("$projectDir/src/main/resources/bin")
    val version = octServiceProcessVersion
    val versionMarker = serviceProcessVersionMarker
    val downloads = serviceProcessTargets.map { target ->
        val assetName = "oct-service-process-$version-${target.assetSuffix}"
        val url = "$octServiceProcessReleaseUrl/$assetName"
        val destFile = File(outputDir, "${target.os}/oct-service-process${target.executableSuffix}")
        url to destFile
    }
    inputs.property("octServiceProcessVersion", version)
    outputs.files(downloads.map { it.second } + versionMarker)
    outputs.upToDateWhen {
        versionMarker.exists() && versionMarker.readText() == version && downloads.all { (_, destFile) -> destFile.exists() }
    }
    doLast {
        val current = versionMarker.exists() && versionMarker.readText() == version
        downloads.forEach { (url, destFile) ->
            if (current && destFile.exists()) return@forEach
            destFile.parentFile.mkdirs()
            URI(url).toURL().openStream().use { input ->
                destFile.outputStream().use { output -> input.copyTo(output) }
            }
            destFile.setExecutable(true)
        }
        versionMarker.writeText(version)
    }
}

tasks.register<Copy>("copyLocalExecutableToResources") {
    dependsOn("createServiceProcessExecutable")
    var executableName = "oct-service-process"
    val currentOs = when {
        Os.isFamily(Os.FAMILY_WINDOWS) -> "win"
        Os.isFamily(Os.FAMILY_MAC) -> "mac"
        else -> "linux"
    }
    if (currentOs == "win") {
        executableName = "$executableName.exe"
    }
    from("${octProjectPath}/packages/open-collaboration-service-process/bin/$executableName")
    into("$projectDir/src/main/resources/bin/$currentOs")
    val versionMarker = serviceProcessVersionMarker
    doLast { versionMarker.delete() }
}

tasks.register("copyExecutableToResources") {
    if (octProjectPath == null) {
        dependsOn("downloadServiceProcessExecutables")
    } else {
        dependsOn("copyLocalExecutableToResources")
    }
}

tasks.register<Exec>("createServiceProcessExecutable") {
    workingDir = file("${octProjectPath}/packages/open-collaboration-service-process")
    if (Os.isFamily(Os.FAMILY_WINDOWS)) {
        commandLine("npm", "run", "create:executable")
    } else {
        commandLine("bash", "-il", "-c", "npm run create:executable")
    }
}
