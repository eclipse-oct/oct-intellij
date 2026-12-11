# oct-intellij
Integration of Open Collaboration Tools with the IntelliJ Platform

available on the JetBrains marketplace at https://plugins.jetbrains.com/plugin/32650-open-collaboration-tools

# Extension Build 
To build the extension, you need to have 
[open-collaboration-tools](https://github.com/eclipse-oct/open-collaboration-tools) available on your system.
The path to the project can be configured in the `gradle.properties` file using the `org.typefox.oct-project-path` property. 
`npm install` has to have been run in the `open-collaboration-tools` project before building the extension.
This allows the service process to be built and packaged together with the IntelliJ extension.


# Java and Kotlin projects

When an IntelliJ host shares a Java or Kotlin project, guests get the host's project model: the same
modules, source and test roots, module dependencies, libraries and JDK version. Code in the shared
files resolves against the real library jars, and the guest never runs Maven, Gradle or any other
code of the host.

Each library jar is identified by its SHA-256 checksum and checked against it. The guest takes it
from the cheapest place that has it: its own cache, its local Maven repository or Gradle cache,
Maven Central, Google Maven or the Gradle Plugin Portal, and only as a last resort from the host.
If more than 50 MB would have to come from the host, the guest is asked first.

Settings, on two pages under *Settings | Tools | Open Collaboration Tools*:

- *Java Project Model*:
  - **Share Java project model with guests** (host): turns the feature off. Guests then see the
    shared folders as plain folders.
  - **Use host project model when joining** (guest).
- *Libraries*:
  - **Serve libraries to guests** (host): whether guests may fetch jars that are only on the
    host's machine, e.g. company libraries: *Ask once per session*, *Always* or *Never*.
  - **Download libraries from public repositories** and the size above which to ask before
    fetching from the host (guest).

Only one OCT session at a time is supported per IDE.

The feature needs the Java plugin; in other IDEs OCT works as before. Thanks to ErfinderLabyrinth,
whose proof of concept started it. Design: [docs/exec-plans/active/java-library-sharing.md](docs/exec-plans/active/java-library-sharing.md).

# known issues

- if the eol does not align (like having crlf in vscode while intellJ always has lf) 
  it can happen that changes are duplicated