# Stored JARs in the app image

`nucleusOptimization { storedJars = true }` (opt-in, also on under `nucleusOptimization = true`)
rewrites every JAR the jpackage task copies into the app image so that all its entries are `STORED`
(no compression). It is opt-in because it changes what gets installed: the JARs about double on disk.
Nothing else changes: same entries, same order, same bytes, timestamps, extra fields and comments.

## Why

A JAR deflates each entry on its own. Every installer format then compresses the whole app image
again (xz for deb / rpm / AppImage, LZMA for NSIS, …), and a second compressor finds almost nothing
left in deflated data. Stored, the class files reach that compressor in the clear, and its window
spans many of them.

Measured on the Lab (Linux x64, release build with ProGuard, one 24 683-entry `app.jar`):

| | Deflated JAR | Stored JAR | Δ |
| --- | --- | --- | --- |
| `app.jar` on disk | 42 MB | 91.6 MB | +49.6 MB |
| `app.jar` alone, xz -6 | 37.5 MB | 15.4 MB | −22.1 MB |
| `.deb` | 70 148 940 B | 45 619 960 B | −35 % |
| `.rpm` | 70 222 644 B | 45 882 452 B | −35 % |
| `.AppImage` | 83 465 055 B | 70 967 339 B | −15 % |
| `.zip` | 83 648 759 B | 71 575 956 B | −14 % |

The same on `examples/cmp-demo` (a Material 3 hello world, 63 lines):

| | Deflated JARs | Stored JARs | Δ |
| --- | --- | --- | --- |
| `.deb`, release (ProGuard) | 41 443 240 B | 33 494 520 B | −19 % |
| `.rpm`, release (ProGuard) | 41 515 545 B | 33 610 645 B | −19 % |
| `.deb`, no ProGuard | 63 395 888 B | 42 355 544 B | −33 % |
| `.rpm`, no ProGuard | 63 458 971 B | 42 590 615 B | −33 % |

What is left in the hello world's release `.deb` is mostly the jlink runtime (~20 MB in xz) and the
native libraries (Skiko, ANGLE).

The price is disk space once installed. It costs no startup time: the JVM reads only the entries
it loads and no longer inflates them. Measured from launch to the first window (release builds,
Linux, NVMe, nested GNOME Shell on Wayland, 8 interleaved runs each, median). Cold means every file
of the app image was evicted from the page cache first with `posix_fadvise(DONTNEED)`, which needs
no root. It must run on a real disk: on tmpfs (`/tmp` here) nothing is evicted, and "cold" silently
measures warm:

| | Deflated JARs | Stored JARs |
| --- | --- | --- |
| Lab, cold | 1457 ms | 1400 ms |
| Lab, warm | 1232 ms | 1128 ms |
| hello world, cold | 951 ms | 922 ms |
| hello world, warm | 814 ms | 778 ms |

With every Nucleus optimization and the AOT cache (`nucleusOptimization = true` +
`enableAotCache = true`, release, the hello world with `aotTraining(10 s)`, trained under Xvfb).
The JVM accepts the cache with stored JARs: `-Xlog:aot` reports `Opened AOT cache` and
`Using AOT-linked classes: true` in all four builds:

| | Deflated JARs | Stored JARs | Δ |
| --- | --- | --- | --- |
| Lab `.deb` | 79 443 140 B | 54 980 248 B | −31 % |
| Lab `.rpm` | 79 586 160 B | 55 326 384 B | −30 % |
| hello world `.deb` | 47 694 040 B | 39 266 816 B | −18 % |
| hello world `.rpm` | 47 812 368 B | 39 402 632 B | −18 % |
| Lab, cold start | 702 ms | 694 ms | |
| Lab, warm start | 597 ms | 593 ms | |
| hello world, cold start | 541 ms | 538 ms | |
| hello world, warm start | 466 ms | 462 ms | |

With the cache, classes come from `app.aot` and the JARs are barely read, so startup is the same
either way. The packages are larger than without AOT because the cache itself ships in them
(Lab ~57 MB, hello world ~35 MB before compression).

Not measured: a spinning disk, where reading about twice the bytes of the classes loaded at
startup could cost something on a first launch. Not worth it for a `Zip` or a DMG whose own
compression is no stronger than deflate.

## Where

- `StoredJarFileCopyingProcessor` (`internal/files/StoredJars.kt`) wraps the jpackage task's JAR
  copying processor (the plain copy, or the macOS one that signs dylibs inside JARs), so the JAR is
  stored after the signing and native-library unpacking steps, and before jpackage and the AOT
  training run (the AOT cache pins JAR sizes and mtimes: nothing may rewrite a JAR after training,
  see [aot-cache-installers.md](aot-cache-installers.md)).
- Two later steps rewrite JARs and keep them stored: the AOT task's unsealing of `jbr-api`
  (`writeUnsealedJar` keeps each entry's method) and the Windows signer's write-back of signed DLLs
  (zipfs opened with `compressionMethod=STORED` when the JAR is stored; zipfs deflates otherwise).

## Rules

- **Deterministic.** The output depends on the source JAR's bytes alone (entry times are carried
  over, never taken from the clock), so the same build input yields the same JAR and a differential
  update keeps reusing its blocks. A JAR already fully stored is not rewritten.
- **Signed JARs stay valid**: a JAR signature covers entry contents, not their compression.

## Pitfalls and rejected attempts

- A unit test that compared a whole-file deflate of a stored JAR against the deflated JAR failed:
  on small, highly repetitive fixtures, per-entry deflate is already near optimal. The gain only
  shows on real class files and a real installer compressor, so it is measured on the Lab's
  packages (table above), not asserted in a unit test.
- Not measured yet: Windows (NSIS / MSI) and macOS (DMG, PKG) packages, and the AOT cache path
  (the Lab only enables it on CI).
