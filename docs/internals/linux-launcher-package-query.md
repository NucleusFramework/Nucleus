# Linux launcher: no package-manager lookup

Before it starts the JVM, the jpackage Linux launcher asks the package manager which package owns
it: `rpm --queryformat %{NAME} -qf <launcher>`, then `dpkg -S <launcher>`, and `rpm -ql` /
`dpkg -L <package>` when one answers (`LinuxPackage.c`, and again on the C++ side of
`libapplauncher.so` on some builds). It does so to find `libapplauncher.so` and the `.cfg` when a
package splits the app image across the file system (jpackage's own `--install-dir /usr` layout).
Nucleus never splits it: every Linux format installs `bin/` and `lib/` side by side, and the
launcher's fallback when no package owns it, the app-image layout, is always the right answer.

`dpkg -S` has no index: it reads every `/var/lib/dpkg/info/*.list`. On a desktop with ~3000 packages
it takes about 90 ms, the same whether the app is installed or not, on every launch. jpackage offers
no switch to skip it.

`AbstractJPackageTask.checkResult` calls `LinuxLauncherPackageQuery.disableInLinuxAppImage` after
the Linux app image is built (beside `PathingJarClasspath`). It patches each launcher in `bin/`
that has a `lib/app/<name>.cfg`, and `lib/libapplauncher.so`, in place. The command names are
string literals in `.rodata`, in one of three shapes:

| Shape | Seen in | Patch |
| --- | --- | --- |
| `execvp` argument vectors: `"rpm"`, `"dpkg"` | JDK 17.0.21, 25, 27, 28 (launcher and library) | first byte set to NUL: `execvp("")` fails with `ENOENT`, nothing runs |
| `popen` command lines: `rpm --queryformat '%{NAME}' -qf '%s' 2>/dev/null`, `dpkg -S '%s' 2>/dev/null` | Zulu 21.0.11 launcher | overwritten, same length, with `false` and spaces |
| C++ prefixes the path is appended to: `rpm --queryformat '%{NAME}' -qf`, `dpkg -S` | Zulu 21.0.11 `libapplauncher.so` | same: `false   '<path>'` ignores its argument |

Either way the lookup reports no owner. Only the first shape whose literals each occur exactly once
(NUL-delimited) is patched; a file with none, or already patched, is left as is and logged at info
level (`[launcher] … no package-manager lookup to disable`). The `rpm -ql` / `dpkg -L` follow-ups
are left alone: they only run once an owner was found, which can no longer happen.

What stays the same: the process name (`comm`) is the launcher's, `jpackage.app-path` and
`jpackage.app-version` are set, `java.library.path` gets the app dir, the AOT cache is accepted.
Checked with `strace -f -e trace=execve`: the JDK 28 launcher runs no child process at all, the
Zulu 21 one four `sh -c false`.

This also removes the failure mode of #251 (on Fedora, `rpm -qf` found the package and `rpm -ql`
listed no directory entries, so the launcher could not find its `.cfg`): the launcher no longer
looks the package up.

## Measured

Linux x64 (Ubuntu, ~3000 packages), release builds with every Nucleus optimization, JDK 28 EA
build 29 + AOT cache, nested headless GNOME Shell on Wayland, time from `exec` to the first window,
cold (app files evicted from the page cache) and warm, PSS 5 s after the window, median of 6
interleaved runs:

| | Cold | Warm | PSS |
| --- | --- | --- | --- |
| Hello world (`examples/cmp-demo`), jpackage launcher | 455 ms | 363 ms | 129 MB |
| Hello world, patched launcher | 357 ms | 269 ms | 129 MB |
| Hello world, GraalVM native image | 288 ms | 210 ms | 82 MB |
| Lab, jpackage launcher | 643 ms | 524 ms | 210 MB |
| Lab, patched launcher | 546 ms | 418 ms | 211 MB |
| Lab, GraalVM native image | 407 ms | 247 ms | 158 MB |

A prototype C launcher that calls `JLI_Launch` directly measured the same as the patched one
(within 5 ms), so nothing else in the jpackage launcher costs time.

## What did not close the rest of the gap to native image

Tried on the same JDK 28 images, all within noise (±10 ms) unless noted, so not adopted:

- `-XX:ArchiveRelocationMode=0` (map the AOT cache at its requested address): −4 ms of VM init,
  the relocation already runs on parallel worker threads.
- `-XX:-UsePerfData`, `-Xms64m` / `-Xmn32m` (the Lab runs two young GCs, ~11 ms, before its
  window), `-XX:+AOTEagerlyLoadObjects`, `-XX:-UseAOTCodeCounters`.
- More AOT code: training with compile thresholds at 1 (`-XX:Tier3InvocationThreshold=1` …) stores
  ~9 000–10 000 methods instead of ~1 900 (hello world), but the time to window does not move and
  PSS grows by 30–45 MB. AOT code is installed as each method is first reached, not up front, so
  run-once startup code still starts interpreted; installing thousands of methods costs as much as
  it saves. `-XX:+AOTCompileEagerly` (training or run time) adds ~6 % of entries, no gain.
- `-XX:AOTPreloadBlocking=true`: the app never shows a window (hangs).
- Adapter caching on (`aotCache { compatibility = NATIVE }`, safe on JDK 27+ which checks CPU
  features): adds ~1 000 entries, no gain.
- `-XX:TieredStopAtLevel=1`: Lab PSS −24 MB but +44 ms to the window.
- `-XX:CICompilerCount=3 -XX:TrimNativeHeapInterval=500 -Xss512k -XX:ReservedCodeCacheSize=64m`:
  Lab PSS −12 MB at no time cost, hello world unchanged. Not made a default: fewer compiler
  threads can cost peak throughput in heavy apps.

What the remaining gap is made of (Lab, warm, ~170 ms): VM creation (~45 ms, of which ~20 ms
loading the ~8 500 AOT-linked classes in bulk), interpreted startup code (the largest item in a
`perf` profile of the main thread), JIT work, and a 73 MB AOT cache of which ~65 MB is resident.
Native image has none of these. The GTK / fontconfig / EGL / Skia native phases take the same time
in both.
