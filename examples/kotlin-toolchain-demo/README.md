# Nucleus × Kotlin Toolchain Demo

Compose Desktop application using **`nucleusApplication`**, **`MaterialDecoratedWindow`** (`MaterialTitleBar` + reactive system dark mode), and Nucleus modules powered by Nucleus argument & metadata injection (**`NucleusApp`**, **`ExecutableRuntime`**, **`AutoLaunch`**, **`DesktopTaskScheduler`**, **`UpdaterConfig`**, and **`nucleusOptimization`**), built with **JetBrains Kotlin Toolchain** (`module.yaml`, zero Gradle) and packaged into both JVM and **GraalVM Native Image** installers with the standalone **Nucleus CLI** (`nucleus`).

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

3. Build & package the **JVM** distribution (`jlink` + `jpackage` + Leyden AOT + `electron-builder`):
   ```bash
   cd examples/kotlin-toolchain-demo
   ../../plugin-build/cli/build/native/nucleus app-image
   ../../plugin-build/cli/build/native/nucleus package --format deb,tar.gz,AppImage
   ```

4. Build & package a **GraalVM Native Image** executable & installers (zero JVM at runtime):
   ```bash
   cd examples/kotlin-toolchain-demo
   ../../plugin-build/cli/build/native/nucleus graalvm build
   ../../plugin-build/cli/build/native/nucleus graalvm package --format deb,tar.gz,AppImage
   ```

## How It Works

- `module.yaml` declares `nucleus.core-runtime`, `nucleus.nucleus-application`, `nucleus.window-material3`, `nucleus.autolaunch`, `nucleus.scheduler`, and `nucleus.updater-runtime` (`3.0.1`) alongside Compose Desktop Material 3.
- `nucleus.toml` configures `build.command = "./kotlin package"`, `nucleusOptimization = true`, `[application.graalvm]`, and points `build.uberJar` at Kotlin Toolchain's executable JAR (`build/tasks/_kotlin-toolchain-demo_executableJarJvm/kotlin-toolchain-demo-jvm-executable.jar`).
- Nucleus CLI automatically unpacks Kotlin Toolchain's nested executable JAR (`BOOT-INF/classes/` + `BOOT-INF/lib/*.jar`), injects `nucleus/nucleus-app.properties` & JVM optimization flags (`idleGc`, `partialRedraw`, `mallocArenas`), runs Compose bytecode transforms, unpacks Nucleus & Skiko native libraries for the target platform, and drives both the JVM (`jlink` / `jpackage` / AOT) and GraalVM (`native-image` + L1/L2/L3 + ASM static metadata analysis) pipelines plus `electron-builder` (`.nucleus-executable-type` marker & installers).
