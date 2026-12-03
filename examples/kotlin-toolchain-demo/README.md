# Nucleus × Kotlin Toolchain Demo

Minimal **Compose Desktop** application using **`nucleusApplication`** and **`MaterialDecoratedWindow`** (`MaterialTitleBar` + reactive system dark mode), built entirely with **JetBrains Kotlin Toolchain** (`module.yaml`, zero Gradle) and packaged into native installers with the standalone **Nucleus CLI** (`nucleus`).

## Quick Start

1. Build the GraalVM native `nucleus` binary (from repository root):
   ```bash
   ./gradlew -p plugin-build :cli:nativeBinary
   ```
   Output: `plugin-build/cli/build/native/nucleus`

2. Run the app in dev mode with Kotlin Toolchain (with Compose Hot Reload):
   ```bash
   cd examples/kotlin-toolchain-demo
   ./kotlin run
   ```

3. Build a native app-image and installers with the GraalVM `nucleus` binary:
   ```bash
   cd examples/kotlin-toolchain-demo
   ../../plugin-build/cli/build/native/nucleus app-image
   ../../plugin-build/cli/build/native/nucleus package --format deb,tar.gz,AppImage
   ```

## How It Works

- `module.yaml` declares `dev.nucleusframework:nucleus.nucleus-application:3.0.1` and `dev.nucleusframework:nucleus.window-material3:3.0.1` alongside Compose Desktop Material 3.
- `nucleus.toml` configures `build.command = "./kotlin package"` and points `build.uberJar` at Kotlin Toolchain's executable JAR (`build/tasks/_kotlin-toolchain-demo_executableJarJvm/kotlin-toolchain-demo-jvm-executable.jar`).
- Nucleus CLI automatically detects Kotlin Toolchain's nested executable JAR (`BOOT-INF/classes/` + `BOOT-INF/lib/*.jar`), unpacks it into a flat classpath, runs Compose bytecode transforms, unpacks Nucleus & Skiko native libraries for the target platform, builds a minimized `jlink` runtime, packages with `jpackage` (+ Project Leyden AOT cache), and generates native installers via `electron-builder`.
