# `nucleus-packaging` — Build-System-Agnostic Packaging API

`dev.nucleusframework:nucleus-packaging` (`plugin-build/nucleus-packaging`) is the public,
build-system-agnostic desktop packaging API of Nucleus. It plays the same role for Nucleus
packaging that the Kotlin Build Tools API plays for the Kotlin compiler: a single implementation
shared by every build-tool adapter, with no duplicated packaging logic.

```text
Gradle plugin (nucleus { } DSL)       ──┐
Nucleus CLI (nucleus.toml/.yaml/.json)──┼──▶ dev.nucleusframework:nucleus-packaging
External adapter (e.g. Kotlin Toolchain)┘    (zero Gradle, zero reflection, explicit API)
```

## Design Constraints & Packaging Contract

- **Coordinates:** `dev.nucleusframework:nucleus-packaging:<version>` (published alongside the
  other Nucleus artifacts; embedded directly inside the Gradle Plugin Portal JAR of `:plugin` so
  `:plugin` stays self-contained).
- **Zero Gradle dependency:** the module only depends on Kotlin stdlib, `kotlinx-serialization-core`
  (no JSON/TOML/YAML runtime), ASM, Thumbnailator, and the lightweight JDK-`HttpURLConnection`
  AWS S3 client.
- **GraalVM native-image safe:** no runtime reflection and no direct stdout/stderr `println` calls.
  The standalone Nucleus CLI compiles this module directly into a native binary via `native-image`.
- **Explicit public API & BCV:** compiled with Kotlin `explicitApi()`, guarded by Binary
  Compatibility Validator (`plugin-build/nucleus-packaging/api/nucleus-packaging.api`), and
  annotated with `@ExperimentalNucleusPackagingApi` (`RequiresOptIn.Level.ERROR`) until v1 freezes.
- **Self-contained resources:** the JAR bundles all default packaging assets (platform icons,
  ProGuard rules, macOS entitlements, `electron-builder` lockfile, GraalVM L1/L3 reachability
  metadata, AppX widgets manifest) and the compiled sandbox runtime shim
  (`nucleus/sandbox/nucleus-sandbox-shim.jar`, built from the isolated `sandboxShim` Java source set
  so `NucleusSandboxLoader` never leaks onto the API classpath).

## Core Types (`dev.nucleusframework.packaging`)

| Type | Role |
|---|---|
| `PackagingConfig` | `@Serializable` typed configuration root mirroring `nucleus.application` (`mainClass`, `jvmArgs`, `nucleusOptimization`, `buildTypes`, `nativeDistributions`, `graalvm`). Consumed directly by CLI parsers and mapped from Gradle's DSL via `PackagingConfigAdapter`. |
| `PackagingInputs` | Already-resolved filesystem inputs supplied by the calling build system (`mainClass`, `mainJar`, `runtimeJars`, `outputDir`, `projectDir`, optional `appResourcesDir`, `projectResourceDirs`, `projectClassDirs`, and toolchain homes). |
| `PackagingServices` | Host-injected `NucleusLogger` (default `NoopNucleusLogger`) and `ProcessExecutor` (default `ProcessBuilderExecutor`). Keeps every stage free of hidden global console or process I/O. |
| `TargetOs` / `TargetArch` | Explicit target platform selectors (`Linux`, `MacOS`, `Windows` × `X64`, `Arm64`), defaulting to `TargetOs.current()` / `TargetArch.current()`. |

## Granular Packaging Stages (`NucleusPackaging`)

Every stage on `NucleusPackaging` takes explicit inputs, writes into an explicit output directory,
and returns a typed result. Build tools with incremental task caching (Gradle, Kotlin Toolchain,
Bazel) wire each stage into its own cacheable task/step; simpler callers can invoke `packageAll`.

| Domain | Entry Points on `NucleusPackaging` | Purpose |
|---|---|---|
| **App metadata** | `resolveAppProperties`, `writeAppProperties`, `generateAppProperties` | Resolves and writes `nucleus/nucleus-app.properties` (and optional `nucleus-app-metadata.jar`). Split into resolve + write so build tools can fingerprint scalar inputs cleanly. |
| **Dev run** | `effectiveJvmArgs`, `runJvmArgs` | Computes GC, optimization, `nucleus.executable.type=dev`, `nucleus.app.id`, macOS Dock name/icon, debug flags, resources dir, and `-splash` arguments for a build tool's `run` command. |
| **JAR preparation** | `transformComposeBytecode`, `cleanNativeLibs`, `prepareSandboxedJars`, `runProguard`, `flattenJars`, `prepareJars` | Compose bytecode patches (LCD text, partial redraw), foreign native library stripping, store sandbox rewriting + shim injection, ProGuard (including JDK 25+ JEP 493 `jimage` extraction), and uber-JAR flattening. |
| **Runtime image** | `probeRuntime`, `checkRuntime`, `suggestRuntimeModules`, `createRuntimeImage`, `patchCaCertificates` | JDK inspection & validation, `jdeps` module suggestion, `jlink` custom runtime creation (with optional JRE font stripping), and `cacerts` CA certificate import. |
| **App image** | `stageAppResources`, `unpackNucleusNatives`, `createAppImage` | Layered `common/`/`<os>`/`<os>-<arch>` resource staging, Nucleus JNI & Skiko native extraction, `jpackage --type app-image`, Windows MSVC CRT bundling, and macOS bundle post-processing. |
| **Leyden AOT** | `generateAotCache` | JDK 25+ Project Leyden AOT training (`app.aot`) and `.cfg` injection. |
| **Installers & signing** | `packageInstaller`, `notarize` | `electron-builder` packaging (DEB/RPM/AppImage/Snap/Flatpak/Pacman/tar.gz/DMG/PKG/ZIP/MSI/NSIS/AppX/7z), DEB XZ recompression, GPG signing, update manifest emission, and macOS `notarytool` submission + stapling. |
| **GraalVM native** | `prepareGraalvmMetadata`, `buildGraalvmNativeImage`, `runGraalvmTracingAgent`, `runGraalvmPgo` | L1/L2/L3 + static ASM reachability metadata stack, `native-image` compilation and distributable staging, `native-image-agent` capture, and Oracle GraalVM PGO workflow. |
| **Distribution feeds** | `mergeUpdateYml`, `serveUpdateFeed`, `generateFlathubRepository` | Multi-format `<channel>*.yml` manifest merging + S3 upload, local loopback update feed server, and Flathub repository generation. |
| **End-to-end JVM** | `packageAll` | High-level convenience pipeline composing `checkRuntime` → `createRuntimeImage` → `prepareJars` → `createAppImage` → optional `generateAotCache` → `packageInstaller` → optional `mergeUpdateYml` → optional `notarize`. |

## Optional Toolchain Resolution (`NucleusToolchains`)

All `NucleusPackaging` stages take tool paths (`javaHome`, `graalvmHome`, `nodeExecutable`,
`npmExecutable`, `proguardClasspath`, `oracleMetadataRepoZip`) as plain inputs. Build tools that
manage toolchains themselves never have to touch `NucleusToolchains`.

Adapters that want Nucleus's built-in discovery and auto-provisioning (the Gradle plugin, the CLI,
or external plugins) can call `NucleusToolchains`:

- `resolveJdk(JdkResolveRequest, services)` — validates explicit `javaHome`, provisions pinned
  OpenJDK 27 (or BellSoft Liberica fallback on macOS x64 / Windows arm64, honoring
  `NUCLEUS_JDK_HOME`), or probes `JAVA_HOME` / `java.home` / `PATH`.
- `resolveGraalvm(GraalvmResolveRequest, services)` / `inspectGraalvm(home)` — resolves explicit
  `home`, `GRAALVM_HOME`, local cache directories (with optional `additionalSearchRoots` such as
  `NucleusToolchains.gradleCacheRoot().resolve("graalvm")`), or downloads GraalVM CE / Oracle
  GraalVM / Liberica NIK.
- `resolveNode(NodeResolveRequest, services)` — resolves `customPath`, `NUCLEUS_NODE_HOME`, system
  `PATH` (Node 18+), or downloads a pinned Node.js archive with optional offline fallback to `PATH`.
- `resolveProguard(ProguardResolveRequest, services)` — resolves an explicit `proguardJar` or
  fetches `proguard-base` + `proguard-core` + `org.json` from local cache / `~/.m2/repository` /
  Maven Central.
- `resolveOracleMetadataRepo(OracleMetadataRepoRequest, services)` — resolves a local zip or
  caches the Oracle GraalVM Reachability Metadata Repository archive from GitHub Releases.
- `defaultCacheRoot()`, `gradleCacheRoot()`, `defaultElectronBuilderCacheDir()` — standard cache
  directory conventions (`$NUCLEUS_HOME` or `~/.nucleus`).

## Writing an External Build-Tool Adapter (Example)

An out-of-repo adapter (such as a Kotlin Toolchain / Amper plugin) depends only on
`dev.nucleusframework:nucleus-packaging:<version>` and maps its own project model into
`PackagingConfig`:

```kotlin
@OptIn(ExperimentalNucleusPackagingApi::class)
fun packageDesktopApp(
    config: PackagingConfig,
    mainClass: String,
    mainJar: File,
    runtimeJars: List<File>,
    projectDir: File,
    outputDir: File,
    workDir: File,
    services: PackagingServices,
): PackageAllResult {
    val javaHome =
        NucleusToolchains.resolveJdk(
            JdkResolveRequest(autoDownloadLatest = config.nucleusOptimization),
            services = services,
        )
    val node =
        NucleusToolchains.resolveNode(
            NodeResolveRequest(config = config.nativeDistributions.nodeJs),
            services = services,
        )

    return NucleusPackaging.packageAll(
        config = config,
        request =
            PackageAllRequest(
                inputs =
                    PackagingInputs(
                        mainClass = mainClass,
                        mainJar = mainJar,
                        runtimeJars = runtimeJars,
                        outputDir = outputDir,
                        projectDir = projectDir,
                    ),
                javaHome = javaHome,
                outputDir = outputDir,
                workDir = workDir,
                fallbackAppName = projectDir.name,
                projectDir = projectDir,
                nodeExecutable = node.node,
                npmExecutable = node.npm,
                electronBuilderCacheDir = NucleusToolchains.defaultElectronBuilderCacheDir(),
            ),
        services = services,
    )
}
```

For a development `run` command, the adapter calls `NucleusPackaging.generateAppProperties(...)`
(placing `outputDir` on the runtime classpath) and passes the flags returned by
`NucleusPackaging.runJvmArgs(config, RunJvmArgsRequest(...), services)` to its JVM launcher.

For incremental build systems, replace `packageAll` with individual cached tasks calling
`generateAppProperties` → `prepareJars` → `createRuntimeImage` → `createAppImage` →
`generateAotCache` → `packageInstaller`.

## Maintenance & Verification

```bash
# Update BCV public API signature file after any public API change (run separately from check):
./gradlew -p plugin-build :nucleus-packaging:apiDump

# Full verification (:nucleus-packaging, :plugin, :cli tests + detekt + ktlint + apiCheck + validatePlugins):
./gradlew -p plugin-build check

# Publish dev artifacts locally (~/.m2/repository/dev/nucleusframework/nucleus-packaging/dev/):
GITHUB_REF=refs/tags/vdev ./gradlew -p plugin-build \
    :nucleus-packaging:publishToMavenLocal :plugin:publishToMavenLocal --no-configuration-cache

# Build standalone GraalVM native CLI binary:
./gradlew -p plugin-build :cli:nativeBinary --no-configuration-cache
```

A green `check` is not enough: package the Lab through the plugin (`:examples:lab:app:packageDistributionForCurrentOS`
and `packageGraalvmNativeDistributionForCurrentOS`) and `examples/kotlin-toolchain-demo` through the CLI
(`nucleus package`, `nucleus graalvm build`, `nucleus graalvm package`), then launch every result. Run the
staged native binary (`build/nucleus/graalvm/dist/<name>/<name>`), not the raw `graalvm/compile/` output, which has
no JNI libraries beside it and fails with `nucleus_tao native library is not available`.

## Pitfalls & Abandoned Approaches

- **The CLI as a second packaging pipeline (first version of #1016).** The CLI first reimplemented the whole
  orchestration (`cli/pipeline/*Engine`, ~4k lines) next to the Gradle tasks, sharing only low-level helpers.
  Abandoned: two implementations drift, and a third adapter (Kotlin Toolchain) would have needed a third copy.
  Every packaging behaviour lives in `nucleus-packaging`; adapters only map their model to `PackagingConfig`,
  resolve inputs and call stages.
- **Stages written for one adapter only.** The first extraction moved the CLI's engines into the API while the
  plugin kept its own jlink / jpackage / electron-builder / GraalVM tasks, so the heaviest stages existed twice
  and Lab packaging did not exercise the API at all. Check that both adapters call the same stage
  (`grep NucleusPackaging.` in `:plugin` and `:cli`), and treat the plugin's implementation as the reference when
  merging: it is the one in production (Windows app-image signing, `Info.plist`, widgets, app links, DMG, …).
- **`ignoredPackages` hides, it does not seal.** Excluding the `internal` packages from BCV kept ~250 declarations
  public in the published JAR, usable by an external adapter without `apiCheck` noticing. Implementation code is
  Kotlin `internal`; what `:plugin` / `:cli` genuinely need carries `@InternalNucleusPackagingApi`, declared in
  BCV's `nonPublicMarkers`.
- **L2 metadata from GitHub releases.** `NucleusToolchains.resolveOracleMetadataRepo` first downloaded
  `github.com/oracle/graalvm-reachability-metadata/releases/download/<v>/…zip`, which does not exist (404). The
  failure is only a warning, so the CLI silently built native images without L2. The repository ships on Maven
  Central as `org.graalvm.buildtools:graalvm-reachability-metadata:<v>:repository@zip`, the artifact the Gradle
  plugin resolves; both adapters must use it.
- **L2 needs coordinates the flattened JAR has lost.** L2 matches libraries by Maven coordinates, read from Gradle /
  Maven cache paths or embedded `pom.properties`. The CLI hands the metadata step one flattened JAR, and
  Gradle-built libraries ship no `pom.properties`, so it matched nothing (0 on the Kotlin Toolchain demo, 6 once
  fixed). Adapters pass `artifactCoordinates` (`group:artifact:version`) on the GraalVM requests; a build tool that
  knows them passes the real ones, the CLI calls `NucleusPackaging.inferGraalvmArtifactCoordinates` on the unflattened
  runtime JARs, which falls back to `<artifact>-<version>.jar` names whose artifact exists under a single group of the
  repository (several groups: skipped, never guessed).
- **`nucleus-packaging` never reached Maven Central.** `publish-maven.yaml` runs the root build's
  `publishAndReleaseToMavenCentral`, which does not reach the included `plugin-build`, and `publish-plugin.yaml` only
  publishes the plugin (with the API embedded) to the Plugin Portal. The root build registers a
  `publishAndReleaseToMavenCentral` that depends on `:nucleus-packaging:publishAndReleaseToMavenCentral`.
- **Fixes landing on `main` in a moved file.** #1019 (flatten multi-release JARs before ProGuard) landed in
  `AbstractProguardTask` while this branch had moved ProGuard into the API: taking `main`'s task would have
  reintroduced a second ProGuard pipeline. The fix went into the API (`ProguardMultiRelease`, used by `runProguard`),
  the task stayed a thin adapter. When merging `main`, port plugin fixes into `nucleus-packaging`.
- **A pinned Gradle daemon JVM breaks `checkRuntime`.** A `gradle/gradle-daemon-jvm.properties` asking for a
  JetBrains 25 JVM (written by `:updateDaemonJvm` or the IDE) runs the daemon on Android Studio's JBR, which has no
  `jpackage`. The Lab's 25 toolchain then resolves to that JBR and packaging fails with "'jpackage' is missing".
  `-Dorg.gradle.java.home` does not override the file. Do not commit it.
- **Moving and editing in the same commit.** Files moved from `:plugin` to `nucleus-packaging` and edited in the
  same commit lose git's rename detection: ~17k moved lines showed up as deleted and re-added, and the PR could not
  be reviewed. Move with `git mv` in a commit of its own, edit in the next one.
