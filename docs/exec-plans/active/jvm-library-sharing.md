# Share the JVM project model and libraries with guests

Status: in progress (implemented, step 0 measurements and manual tests open) · Started: 2026-12-04

## Problem

A guest joins a session in a temporary project (`OCTSessionService`, `createTempDirectory`). The
shared folders become content roots of one synthetic module with `EmptyModuleType`
(`CollaborationInstance.mountSharedFolders`). That module has no source roots, no JDK and no
libraries. In a Java or Kotlin project every import of a third-party class is red, and completion,
navigation and inspections that need types do not work.

A community proof of concept (branch `ErfinderLabyrinth:java-library-support`, commit `371edfd`)
copies `pom.xml` or `build.gradle(.kts)` from the session to the guest's temporary project and runs
a Maven or Gradle import on the guest. We don't take that approach:

- **It runs the host's code on the guest.** Gradle build scripts are arbitrary code, and Maven
  extensions and plugins can also run code during import. Joining a session must not run code that
  the host controls.
- **The imported libraries belong to a module rooted in the temporary directory.** The module with
  the shared `oct://` sources does not depend on them, so the shared files most likely still don't
  resolve them.
- **It only copies the root build file.** Multi-module projects, `settings.gradle`, version
  catalogs, `buildSrc`, parent POMs and `.mvn/` are missing.
- **The guest may resolve the build differently from the host.** Private repositories,
  credentials and `mavenLocal()` artifacts may not be available on the guest's machine.
- **Guests see no changes to the build.** The local copy of the build file is never updated.

Parts of it carry over: optional dependencies on the Java plugin, a Java module type on the guest,
and choosing a JDK for the guest.

## Goal

A guest IntelliJ sees the host's project like the host does: the same modules, source and test
roots, module dependencies, libraries and JDK version. Code in the shared files resolves against
real library jars, without the guest running a build tool.

How it works:

- The host sends its **resolved project model** as custom OCT messages.
- The guest rebuilds it as non-persistent modules whose source roots are `oct://` folders.
- The guest gets each jar from the cheapest place that has it: its own Maven or Gradle cache, a
  public repository, or (as a last resort) the host over OCT.
- Each jar is identified by its checksum, and the guest checks every jar against it.

Non-goals:

- **Changes to the OCT protocol or the service process.** The service process forwards unknown
  methods, so the feature only uses custom messages
  ([message-handler.ts](../../../../open-collaboration-tools/packages/open-collaboration-service-process/src/message-handler.ts),
  catch-all handlers; [collaboration-instance.ts](../../../../open-collaboration-tools/packages/open-collaboration-service-process/src/collaboration-instance.ts),
  `octConnection.onRequest`/`onNotification`/`onBroadcast`).
- **VS Code or Theia hosts.** Only IntelliJ hosts send the model for now; Eclipse may follow with
  the same messages. Guests of other hosts get no answer and keep today's behaviour.
- **Running or building the project on the guest.** No run configurations, compiler output or
  build tool integration.
- **Sharing a language server.**

## Design

### Messages

All of them use the `jvm/` prefix. The service process forwards them as follows:

- **Outgoing:** the last parameter is the target peer id, or `"broadcast"` for notifications.
- **Incoming:** the origin peer id is appended as the last parameter, as for
  `FileSystemMessageHandler`.

| Method | Kind | Direction | Params → Result |
| --- | --- | --- | --- |
| `jvm/getProjectModel` | request | guest → host | `(GetProjectModelParams)` → `JvmProjectModel?` (`null`: host has no JVM model or doesn't share it) |
| `jvm/projectModelChanged` | broadcast | host → guests | `(JvmProjectModel)` |
| `jvm/readArtifact` | request | guest → host | `(ReadArtifactParams)` → `ArtifactChunk` |

`GetProjectModelParams` is `{ schemaVersion }`, the newest model version the guest understands. A
parameter object is needed anyway: lsp4j sends a request with a single parameter (here: only the
target) as unstructured `params`, which the service process rejects.

Why the guest pulls the model instead of getting it in `InitData` or by push on join:

- The service process builds `InitData`, so extending it would need protocol and service-process
  changes.
- Building the model can take seconds, and init should not wait for it.
- A push on `peerJoined` can arrive before the guest has set up its session, and would be lost.

The guest asks once its `CollaborationInstance` is ready. `jvm/projectModelChanged` carries the
complete new model, so no follow-up request is needed.

If the host doesn't support the messages (VS Code, older plugin), the request fails with
`MethodNotFound` or runs into a timeout (15 s). The guest then logs it and stays as it is today.
A VS Code host has no handler at all: its protocol layer only logs "No handler registered", and the
request would wait for the protocol's 60 s timeout without the guest's own one.

The guest only accepts `jvm/projectModelChanged` from the host's peer id: other guests can broadcast
as well.

### Model

```kotlin
data class JvmProjectModel(
    val schemaVersion: Int,               // 1; guests ignore models with an unknown major version
    val jdk: JdkInfo?,
    val modules: List<JvmModule>,
    val libraries: Map<String, JvmLibrary>, // key: library id, referenced from module dependencies
)

data class JdkInfo(val version: String /* feature version, e.g. "21" */, val vendor: String?)

data class JvmModule(
    val name: String,
    val languageLevel: String?,           // e.g. "JDK_21"
    val contentRoots: List<String>,       // protocol paths (shared folder relative)
    val sourceRoots: List<SourceRoot>,
    val excludedRoots: List<String>,
    val dependencies: List<JvmDependency>,
)

data class SourceRoot(val path: String, val kind: String /* source|test|resource|testResource */,
                      val generated: Boolean, val packagePrefix: String?)

data class JvmDependency(val module: String?, val library: String?,
                         val scope: String /* compile|test|runtime|provided */, val exported: Boolean)

data class JvmLibrary(val name: String, val classes: List<Artifact>, val sources: List<Artifact>)

data class Artifact(
    val sha256: String,                   // identity of the artifact, key of the guest cache
    val sha1: String,                     // lookup in Gradle caches and public repositories
    val size: Long,
    val fileName: String,
    val coordinates: Coordinates?,
    val repositoryHint: String?,          // e.g. "central", from Maven's _remote.repositories
)

data class Coordinates(val group: String, val artifact: String, val version: String,
                       val classifier: String?, val extension: String)
```

Rules:

- **No absolute host paths.** They reveal the host's user name and directory layout, and the guest
  can't use them. Roots are protocol paths; jars are referenced by checksum and file name.
- **Roots outside the shared folders are left out.**
- **Module dependencies between modules stay module dependencies.** Their sources are shared, so
  no jars are needed.
- **The model is sent as JSON.** OCT messages are gzip-compressed, so even large models should stay
  far below the relay's ~1 MB message limit. Phase 0 measures this (see open questions).

### Plugin structure

The Java plugin is optional: OCT must keep working in IDEs without it (e.g. WebStorm). Everything
that uses Java plugin classes lives in an optional descriptor:

```xml
<!-- plugin.xml -->
<depends optional="true" config-file="oct-jvm.xml">com.intellij.java</depends>
<extensionPoints>
  <extensionPoint qualifiedName="org.typefox.oct.projectModelSupport"
                  interface="org.typefox.oct.projectModel.ProjectModelSupport" dynamic="true"/>
</extensionPoints>
```

- `ProjectModelSupport` (main module, no Java plugin classes) has these functions:
  - `collect(project, pathMapper, hashes, indicator): CollectedProjectModel?`: the model, and the
    local file of every artifact in it (the host serves these, see `ArtifactIndex` below).
  - `apply(project, model, context): AppliedProjectModel`: the context has the guest's path mapper,
    the shared folders, the fallback module and the resolved artifacts. `AppliedProjectModel` has
    `update(model, context)` for model changes and removes its modules when disposed.
  - `onModelChanged(project, listener): Disposable`
- `JavaProjectModelSupport` implements it and is registered in `oct-jvm.xml`. It contains all code
  that touches `JavaSdk`, `LanguageLevel` and `JavaModuleType`.
- `JvmMessageHandler` (main module) is added to the `messageHandlers` array in `OCTSessionService`.
  It has the `jvm/*` bindings and delegates to `ProjectModelHost` and `ProjectModelGuest`, which
  `CollaborationInstance` creates if the extension is registered. Without the extension it answers
  `null` and never asks for a model.
- Kotlin facet support can be added later as a second optional descriptor on `org.jetbrains.kotlin`.
- Maven and Gradle plugins aren't needed on either side. The host reads IntelliJ's project model,
  not the build.

New code goes to `src/main/kotlin/org/typefox/oct/projectModel/`.

### Host: collecting the model

`JavaProjectModelSupport.collect` runs in a background read action:

1. For each Java module (`JavaModuleType`, which Maven and Gradle imports also create for Kotlin)
   from `ModuleManager.getInstance(project).modules`:
   - `ModuleRootManager` gives content roots, source roots (`JavaSourceRootType`,
     `JavaResourceRootType`, and Kotlin's own source root types, which the guest turns into the Java
     ones; `JavaSourceRootProperties.isForGeneratedSources`) and excluded roots.
   - `LanguageLevelUtil.getEffectiveLanguageLevel(module)` gives the language level.
   - Paths become protocol paths through the host's `SessionPathMapper`. Roots outside the shared
     folders are left out, and a module with no shared content root is left out entirely.
2. `OrderEnumerator.orderEntries(module)` gives the dependencies: module dependencies and library
   dependencies with their scope.
3. For each library:
   - `library.getFiles(OrderRootType.CLASSES)` and `OrderRootType.SOURCES` give the jars, resolved
     to local files.
   - Directory roots (e.g. `classes/` folders of other builds) are skipped in version 1.
4. For each jar:
   - SHA-256 and SHA-1, cached per `(path, size, mtime)` in a host-side `ArtifactIndex`, so later
     models don't hash again.
   - Coordinates, in this order:
     1. The library name IntelliJ gives imported libraries: `Maven: g:a[:ext[:classifier]]:v`,
        `Gradle: g:a:v`.
     2. The jar's location in a Maven repository or the Gradle cache (`files-2.1/g/a/v/<sha1>/`).
     3. `META-INF/maven/<g>/<a>/pom.properties` inside the jar.
   - `repositoryHint` comes from `_remote.repositories` next to the jar in a Maven repository.
5. `ProjectRootManager.getInstance(project).projectSdk` gives the JDK version
   (`JavaSdk.getInstance().getVersion(sdk)`). The JDK itself is never sent.

The hashes are cached in the application service `ArtifactHashes`. The `sha256 → local path` map
of the last collected model (`CollectedProjectModel.artifactFiles`, kept by `ProjectModelHost`) is
the "artifact index": the host serves only these files (see security). The host collects the model
when the session starts, so that the first guest doesn't wait for hashing.

**Changes:** the host listens to `ModuleRootListener.TOPIC` (fired after Maven/Gradle syncs and
manual changes) and `WorkspaceModelTopics.CHANGED`:

- After 2 s without further events, it collects the model again.
- It broadcasts `jvm/projectModelChanged` only if the model's hash changed.
- Edits that a guest makes to `pom.xml` reach the host's disk. Whether they trigger a reimport
  depends on the host's auto-reload setting, so guests get the result the host would get.

### Guest: applying the model

When the guest's `CollaborationInstance` has mounted the shared folders, and a
`ProjectModelSupport` is registered, the guest sends `jvm/getProjectModel` to the host.

1. **Resolve artifacts** (`ArtifactResolver`, background). For each class artifact, the first source
   with a matching SHA-256 wins:
   1. The guest cache: `PathManager.getSystemDir()/oct/artifacts/<sha256>/<fileName>`.
   2. The local Maven repository: `~/.m2/repository/<g>/<a>/<v>/<file>`, or
      `localRepository` from `~/.m2/settings.xml` if set.
   3. The Gradle cache: `$GRADLE_USER_HOME/caches/modules-2/files-2.1/<g>/<a>/<v>/<sha1>/<file>`.
   4. Public repositories (`HttpRequests`, uses the IDE's proxy settings): Maven Central, Google
      Maven, Gradle Plugin Portal. The jar is downloaded to a temporary file, its hash checked, and
      the file moved into the guest cache.
   5. The host, via `jvm/readArtifact` (see transfer).

   Jars found in local Maven or Gradle caches are referenced where they are, not copied. Their
   checksum is still checked, and the result cached per `(path, size, mtime)`. Source jars are not
   fetched automatically (see later steps).

2. **Build the modules** (one write action, after resolving):
   - One non-persistent module per `JvmModule`, created with
     `ModuleManager.newNonPersistentModule(name, JavaModuleType.getModuleType().id)`, instead of
     today's single `EmptyModuleType` module.
   - Content, source and excluded roots are resolved to `oct://<rootSegment>/<path>`. This uses
     `GuestPathMapper` (`toVirtualFile`) instead of hand-built URLs.
   - Each library becomes a module-level library whose class roots point to the resolved jars
     (`jar://…!/`). Module-level libraries keep everything owned by the session's modules, and
     disposing them cleans up. Libraries used by several modules are created once per module;
     that's acceptable for non-persistent modules.
   - Module dependencies keep their scope.
   - Shared folders that no `JvmModule` has as content root stay as content roots of a fallback
     module, like today, so all files stay visible. Folders that only *contain* module roots stay
     there as well: a nested content root belongs to the inner module.
   - The applied model takes over the fallback module that the guest creates when it joins. If the
     modules cover every shared folder, it removes the fallback module (this also frees its name,
     the workspace name, which is usually the name of the host's root module), and creates it again
     when a later model leaves folders uncovered. Non-persistent modules can't be renamed (the
     platform fails with a `ClassCastException` on their storage), so a module whose name is still
     taken on the guest gets a suffix (`name (2)`); modules are matched by their host name.
   - The language level is set per module.

3. **JDK:**
   - The guest uses an installed JDK with the same feature version from `ProjectJdkTable`, or
     else the lowest installed version that is newer.
   - With no suitable JDK, it shows a notification with an action that opens the project structure,
     where IntelliJ offers to download a JDK (`JdkDownloader` has no public API), and keeps the
     language level from the model.
   - If the host sent no JDK, the guest takes the newest installed JDK.

4. **Model change:** `jvm/projectModelChanged` runs the same steps. Modules are updated in place
   (matched by name), new ones created, and removed ones disposed. The guest cache keeps old jars.

5. **Artifacts that couldn't be resolved:** the library keeps its other jars. A notification lists
   what is missing, with "Retry" and "Fetch from host" actions.

While resolving, a background progress shows "Fetching libraries (n/m)". Indexing starts once the
model is applied. Applying everything in one step avoids indexing several times.

### Artifact transfer from the host

```kotlin
data class ReadArtifactParams(val sha256: String, val offset: Long, val length: Int)
data class ArtifactChunk(val data: ByteArray, val totalSize: Long)   // added to binaryDataTypes
```

- **Chunk size:** 256 KiB. Base64 between the IDE and the service process, msgpack and encryption
  add overhead, and the relay drops messages larger than socket.io's default `maxHttpBufferSize`
  of 1 MB
  ([collaboration-server.ts](../../../../open-collaboration-tools/packages/open-collaboration-server/src/collaboration-server.ts),
  `getSocketIoOptions`). Jars barely compress, so the chunk size can't rely on gzip.
- **Rate:** at most 2 requests in flight per guest. The guest asks for the next chunk only when one
  arrives. This limits the load on the relay without needing anything on the server.
- **Storage:** chunks are written to `<sha256>.part`. The guest checks the checksum at the end and
  moves the file into the guest cache. An interrupted transfer continues from the length of the
  `.part` file.
- **Limit:** if the jars that only the host can provide exceed 50 MB (a setting), the guest asks
  before fetching: "12 libraries (48 MB) are only available from the host. Fetch them?"

### Security

- **The guest never runs host code.** It doesn't import builds, and jars are only indexed, not
  run. (Compiling and running the shared project are out of scope.)
- **Every artifact is checked against the SHA-256 in the model**, whatever its source.
- **Only fixed public repositories.** The guest downloads only from the built-in list above. It
  never contacts repository URLs from the host, because a host could otherwise make the guest send
  requests into the guest's internal network. The host sends `repositoryHint` ids, not URLs.
- **The host serves only artifacts from the model it last sent**, by SHA-256. It never serves a
  path a guest asks for, and requests for unknown hashes fail.
- **Private jars can be confidential** (company libraries, licensed SDKs). A host setting "Serve
  libraries to guests" controls this: *Ask once per session* (default), *Always*, *Never*. The model
  (names, coordinates, checksums) is sent unless the host turns off "Share JVM project model with
  guests" (see settings).

### Settings

Added to `OCTSettings`, with a separate group in `OCTSettingsConfigurable`:

| Setting | Side | Default |
| --- | --- | --- |
| Share JVM project model with guests | host | on |
| Serve libraries to guests | host | ask once per session |
| Use host project model when joining | guest | on |
| Download libraries from public repositories | guest | on |
| Ask before fetching more than … MB from the host | guest | 50 |

The POC's "Use Java Module Type" checkbox is no longer needed: the module type comes from the
model.

## Steps

0. **Spike: measure on real projects.**
   - Add an internal action "Dump OCT JVM project model" that writes `collect()` as JSON.
   - Run it on a single-module Maven project, a multi-module Gradle project with a version catalog,
     a Kotlin project, and a large project (e.g. the IntelliJ Community sources or a Spring Boot
     app).
   - Record the model size (raw and gzip), the share of jars with coordinates, the share found on
     Maven Central, and the time to hash.
   - The results decide the open questions on size and on how to get coordinates.
1. **Structure:**
   - The optional descriptor `oct-jvm.xml` and the `ProjectModelSupport` extension point.
   - `JvmMessageHandler` with the bindings, and the model types in `projectModel/types.kt`.
   - `ArtifactChunk` in `binaryDataTypes`.
   - Check that the plugin still loads in an IDE without the Java plugin (`runIde` with
     PyCharm or WebStorm, or a plugin verifier run).
2. **Host:**
   - `collect()`, `ArtifactIndex`, the `jvm/getProjectModel` and `jvm/readArtifact` handlers.
   - Change detection, debounce and `jvm/projectModelChanged`.
   - Unit tests for converting library names, cache paths and `pom.properties` into coordinates,
     and for converting paths into protocol paths.
3. **Guest: applying the model,** with artifacts from the guest cache, local Maven/Gradle caches
   and the host only.
   - Replace `mountSharedFolders` with the model-based modules plus the fallback module.
   - JDK selection.
   - Manual test with two IDE instances.
4. **Guest: public repositories,** behind the guest setting, with the hash check.
5. **Rate limiting, limits, prompts and settings.** Notifications for missing artifacts. Resuming
   transfers.
6. **Tests:**
   - Light tests (`BasePlatformTestCase`) for applying a model to a project (modules, roots,
     libraries, scopes) and for model updates.
   - Tests for `ArtifactResolver` with a fake HTTP source and fake host.
   - An end-to-end manual test: Maven, Gradle and Kotlin projects; a guest without network access
     (everything from the host); a host that refuses to serve libraries.
7. **Docs and release:** README section, release notes. Credit the POC contributor.

Later, not part of this plan:

- Source jars on demand: an "attach sources" action / `AttachSourcesProvider` that fetches through
  the same resolver.
- Kotlin facets (language and API version, compiler plugins), with an optional descriptor on
  `org.jetbrains.kotlin`.
- Generated sources that live outside the shared folders or in excluded build directories (e.g.
  serving them read-only from the host).
- Eclipse support for the same messages.
- A `capabilities` flag in `InitData` (protocol change), so guests know without waiting whether the
  host supports the model.

## Open questions

- **Size:** how large are models of large projects, compressed? If they come near the 1 MB limit,
  libraries could be sent in pages (`jvm/getProjectModel` with a cursor) or the model compressed
  before sending. Decided by step 0.
- **Getting coordinates:** is the library name enough in practice, or is reading `pom.properties`
  from each jar needed? The workspace model (`LibraryEntity`) may hold Maven coordinates for
  libraries that Maven imported; check that before parsing names.
- **Module names:** two shared folders can contain modules with the same name. Should module names
  get the session's `rootSegment` as prefix on the guest, as the shared roots already do?
- ~~**Several sessions**~~: decided, only one session at a time is supported. The message
  handlers of every service process share `OCTSessionService.onSessionCreated`, so a second session
  took over the first one's handlers. Creating or joining a second session (or one while another is
  starting) now shows an error.
- **Guest cache:** when are old jars removed from it? Proposal: by last use, beyond a size limit
  (e.g. 2 GB), checked at IDE start.
- **Annotation processors and Lombok:** these need configuration and IntelliJ plugins on the guest.
  Should the model report that the host uses them, so the guest can suggest the plugin?

## Progress log

- 2026-12-04 — Plan written, based on a review of the POC branch
  `ErfinderLabyrinth:java-library-support` and of how the service process forwards custom messages.
- 2026-12-04 — Steps 1–7 implemented (code in `src/main/kotlin/org/typefox/oct/projectModel/`,
  Java-dependent part in `projectModel/java/`, tests next to it in `src/test/kotlin`).
  - Deviations, described above: `jvm/getProjectModel` takes `GetProjectModelParams`; the
    `ProjectModelSupport` signatures; only Java modules are collected; fallback module handling;
    the JDK notification opens the project structure.
  - Source jars are resolved only from local sources (guest cache, Maven repository, Gradle cache),
    never downloaded, as planned.
  - Checked: a bytecode scan of the main module finds no references to Java plugin classes; only
    `projectModel/java/` has them. `ProjectModelSupport.find()` is registered through `oct-jvm.xml`
    in tests. `verifyPluginStructure` and `buildPlugin` pass. A plugin verifier run against an IDE
    without the Java plugin hasn't been done (`pluginVerification` has no IDEs configured).
  - Added: only one OCT session at a time (see open questions).
  - Open: step 0 measurements (the internal action "Dump OCT JVM Project Model" exists; run it in
    an IDE started with `-Didea.is.internal=true`, it writes `oct-jvm-project-model.json` to the log
    directory and reports sizes, coordinate and Maven Central coverage, and hashing time); manual
    two-IDE tests of step 6; release notes (the repository has no changelog yet).
