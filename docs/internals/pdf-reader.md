# pdf-reader internals

`pdf-reader` (`nucleus.pdf-reader`) is a Compose Multiplatform PDF reader over PDFium, imported
from ComposePdfReader (MIT, same author) under `dev.nucleusframework.pdf`. Targets: `jvm`,
`android`, `iosArm64`, `iosSimulatorArm64`, `js`, `wasmJs`. `pdf-reader-android`
(`nucleus.pdf-reader-android`) is its Android runtime: the `.so` files only.

## One implementation over a C API (JVM, Android, iOS)

The UI (`PdfReader`, `PdfPage`, `PdfThumbnail`, selection, links, caches, `PdfReaderState`) is
common. Below it sits `internal expect class PdfDocument`, with two `actual`s:

- **`pdfiumMain`** (JVM, Android, iOS): one Kotlin implementation over the NucleusPdf C API
  (`src/main/native/shared/nucleus_pdf.h`), the model of filament-kmp and skiko. Every C function
  is declared once as an `external fun` in `PdfiumNative.kt`:
  - JVM and Android reach it through a JNI forwarder (`nucleus_pdf_jni.c`, a plain cast per
    function: no Java object is touched, so there is no `FindClass` / method id to keep alive);
  - iOS binds the C symbol directly: `@ExternalSymbolName` is an `@OptionalExpectation`
    annotation whose iOS `actual` is a typealias of `kotlin.native.SymbolName`
    (`SymbolNameIsInternal` is opted into on every source set, as skiko does).

  The boundary only uses fixed-width C types and pointers as `Long`: no struct by value, no
  8/16-bit parameter, and strings come back as raw UTF-16 (the old JNI layer's `NewStringUTF`
  mangled non-BMP characters). Arrays cross through `InteropScope`: pinned on Kotlin/Native,
  copied through a direct `ByteBuffer` over `NucleusPdf_alloc`ed memory on JNI.
  Rendering has no intermediate copy: PDFium draws into the Skia `Bitmap`'s pixels (JVM, iOS) or
  the locked `android.graphics.Bitmap` (Android, `R,G,B,A` via `FPDF_REVERSE_BYTE_ORDER`).
- **`webMain`** (js, wasmJs): kept as imported. PDFium runs in a Web Worker
  (`pdfium_worker.mjs` + bblanchon's `pdfium.wasm`) so parsing and rendering never block the UI
  thread, which a single-threaded browser main thread cannot afford. Rejections carry
  `FPDF_GetLastError` as `(err=N)`, mapped to the same typed errors as the native path (any
  other code is an `IllegalStateException`, as in `PdfDocument.pdfium.kt`; error 5, an
  unsupported security handler, came out as a raw JS `Error`). The PDF bytes are copied into a
  fresh `ArrayBuffer` before they are transferred to the worker, on js too: there a `ByteArray`
  *is* an `Int8Array`, and transferring its own buffer detached the caller's array, so opening
  the same bytes again (a retry with the password) failed with "already detached".

## Threading

PDFium is not thread-safe, and the FreeType instance it shares between documents is global: two
documents rendering at once on different threads corrupt FreeType's heap (the imported code ran
one thread per document). Every PDFium call of the process goes through one
`Dispatchers.Default.limitedParallelism(1)`; `close()` is posted to it too.

The flip side: one slow page stalls every document. The fuzzer found a 6.5 KB page (character
spacing 2^31, offsets of 1e308) whose text page takes PDFium ~5 s to build. Each document
keeps its last 4 pages loaded (`openPages`, with the text page and links NucleusPdf caches on
them), so layout, links and text of a page pay that once, not three times. Nothing more is
possible while PDFium is process-global.

## Lifecycle rules (each one a torture finding)

- A close racing a call is normal (a reader switching documents): every call on a closed
  document answers empty, and `PdfDocument.renderPage` answers null (it threw, and
  `PdfReaderState` let it through to `PdfPage`'s `LaunchedEffect`, crashing the composition).
  The web worker checks the document is alive before each operation (it ran PDFium on a freed
  document, and freed it twice on a double close).
- `PdfDocument.open` captures the document inside `withContext`: when the caller is cancelled
  while PDFium opens, `withContext` drops its result, and the native document with its copy of
  the bytes leaked (+235 MB for 400 cancelled opens of a 2 MB file). It also closes the
  document if reading the metadata throws.
- `PdfReaderState.dispose()` is final: an `open` after it is a no-op (a late `open` left a live
  document nobody would close).
- Strings from PDFium drop only their terminator: a `<00>` glyph is a real character (all
  trailing NULs were trimmed, shifting the text).
- `FPDFText_GetText` encodes UTF-16 *after* taking `count` characters: a character outside the
  BMP takes two units, so its buffer is `2 * count + 1` units, not the documented `count + 1`
  (a heap overflow on such text), and `pageText` asks for the length first.
- `FPDFText_GetText` is not the per-character API concatenated: it drops some characters (C1
  controls, NUL) and writes U+FFFE where `FPDFText_GetUnicode` gives U+0002. Both are passed on
  as PDFium gives them; the fuzzer checks the text is the layout minus those, in order.
- PDFium indexes characters in UTF-16 units: `PageTextLayout.codepoint` gives each surrogate of
  a non-BMP character as its own entry, which keeps layout indices on the text.
- A damaged document can link past its last page: such a GoTo target becomes -1, in C and in
  the web worker (the browser fuzz found the worker passing page 7 of 3 on).
- The web worker refuses sizes whose buffer it cannot allocate (`_malloc` returned 0, and the
  fill that followed overwrote the start of the wasm heap).

## Errors

`PdfReaderState.open` never throws (except cancellation): `PdfPasswordException` →
`PdfError.PasswordRequired`, `PdfFormatException` → `PdfError.InvalidFormat`, anything else →
`PdfError.NativeFailure`. The imported state never produced the first two.

## PDFium binaries

Pinned in `src/main/native/shared/pdfium.version` (a `chromium/<build>` tag of
bblanchon/pdfium-binaries). Nothing is committed: build scripts and Gradle tasks download the
archives into `<module>/build/pdfium/<build>/` (`fetch_pdfium.sh`, `FetchArchiveTask`;
`PDFIUM_BASE_URL` overrides the host for the shell scripts).

| Platform | Built by | Ships |
|----------|----------|-------|
| macOS | `macos/build.sh` (arm64 + x64) | `libnucleus_pdf.dylib` + `libpdfium.dylib` |
| Linux | `linux/build.sh` (host arch) | `libnucleus_pdf.so` + `libpdfium.so` |
| Windows | `windows/build.bat` (x64 + ARM64) | `nucleus_pdf.dll` + `pdfium.dll` |
| Android | `pdf-reader-android` (NDK clang task, 4 ABIs) | `libnucleus_pdf.so` + `libpdfium.so` |
| iOS | `ios/build.sh` via `buildNativeIos` (macOS hosts) | `libnucleus_pdf.a` + `libpdfium.a` in the klib |
| web | `generatePdfiumWeb` | `pdfium.wasm`, `pdfium_runtime.mjs`, glue as a Kotlin string |

### Desktop loading

`NativeLibraryLoader.load("nucleus_pdf", sidecarFiles = [the PDFium library])`: both ship loose
next to each other, and `nucleus_pdf` finds PDFium in its own directory:

- macOS: bblanchon's dylib has the install name `./libpdfium.dylib` (relative to the process's
  working directory). `build.sh` rewrites it to `@loader_path/libpdfium.dylib` in both libraries
  and re-signs ad hoc.
- Linux: `-Wl,-rpath,'$ORIGIN'`.
- Windows never looks in the directory of the DLL that needs a dependency: `nucleus_pdf.dll` is
  linked with `/DELAYLOAD:pdfium.dll`, and its `JNI_OnLoad` loads `pdfium.dll` from its own
  directory first, so the delay-load helper finds it already in the process.

### Android

AGP 9's KMP Android library plugin has no `externalNativeBuild` and no `jniLibs`, hence the
separate `com.android.library` module. A plain task calls the NDK's clang (no CMake, configuring
needs no NDK) and the output goes in through `sources.jniLibs.addGeneratedSourceDirectory`.
`ndkVersion` is GitHub's runner default, overridable with `-Pnucleus.android.ndkVersion=…`.
Libraries are linked with `max-page-size=16384` (16 KB pages).

### iOS

A header-less cinterop (`nucleuspdf`) only carries `staticLibraries` + `libraryPaths` +
`-lc++`, so the two `.a` files travel inside the klib and link into the app; the Kotlin side calls
the symbols through `@SymbolName`. bblanchon publishes no iOS static build, so the archive comes
from NucleusFramework/pdfium-binaries (`ios-static-<build>`).

## Tests

`src/readerTest` (`jvmTest`, `iosSimulatorArm64Test`, `jsBrowserTest`, `wasmJsBrowserTest`: the
`reader` group, every target but Android) runs the same suite on all three paths against
PDFs built in memory (`TestPdfs.kt`: exact xref offsets; `EncryptedPdf.kt`, a real AES-128
document Core Graphics encrypted): metadata (non-BMP title), page sizes, text and geometry,
non-BMP text, annotation / GoTo / web links, rendered pixels, typed open errors, passwords,
`PdfReaderState` error mapping, a closed document. The web tests need a Chrome, so `preMerge`
skips them: run them with `-PpdfWebE2e=true` (`karma.config.d/pdfium.js` serves the worker,
its runtime and `pdfium.wasm` at the page root, where the glue looks for them). The Android path
is compiled but has no instrumented test.

### Torture

Oracles come from the documents, never from the library: every page of a `ColoredPdf` is filled
with a color derived from (document, page) and says `doc <id> page <p>`, so a rendered pixel or
an extracted string tells which document and page answered.

- `PdfRaceTortureTest` (`readerTest`: JVM and iOS on real threads, js and wasmJs in the browser): 16 workers on 6 documents at once
  (pixels, text, layout, sizes, links all from the right document), close racing every
  operation, `PdfReaderState` replacing its document under 8 readers (it must never throw, and
  never return foreign pixels), cancellation storms (the serial PDFium thread must still
  answer), dispose racing open, hostile arguments (page indices to `Int.MIN_VALUE` /
  `Int.MAX_VALUE`, sizes 0 / negative / 1 x 4096, 100 000-character and random UTF-16
  passwords), and the encrypted document (no / empty / wrong / right password).
- `PdfTortureTest` (JVM) runs `PdfTortureMain` in a child JVM per scenario, so a native crash or
  a PDFium hang fails the test instead of killing the runner; output in
  `pdf-reader/build/torture/<scenario>.log`.
  - `fuzz`: `PdfFuzzer` makes 1500 inputs: the corpus mutated 1-4 times (bit flips, bytes
    PDF cares about, truncation, deletion, duplication, splices, number and keyword tokens,
    20 000-deep nesting, garbage, `startxref`), or a valid document whose content stream is a
    random operator soup (so the content parser is reached, not only the xref recovery). Each
    is opened (sometimes with the password) and every page walked: finite sizes, exact bitmap
    sizes, text within the layout, valid boxes, link targets inside the document. An input is
    written to `fuzz/fuzz-current.pdf` before PDFium sees it; contract breaks are kept as
    `fuzz-fail-<n>.pdf`, inputs over 10 s as `fuzz-slow-<n>.pdf`. At least 10 % of the inputs
    must open, or the mutations stopped reaching PDFium (typically ~55 % do).
  - `leak`: resident memory from the OS (`ps`; private bytes on Windows), each phase warmed up
    with its own work first so the allocator's high-water mark is not taken for a leak, then
    judged on growth (< 96 MB): open / close, renders straight into a native buffer through the
    C API, renders (each bitmap closed), text and links, full cycles, cancelled opens, state
    dispose racing open. A first, unjudged phase drops written Skia bitmaps without closing
    them: Skia frees them after a GC, which nothing triggers while the Java heap barely moves,
    so the RSS climbs (+150 MB for 1200 bitmaps of 256 x 256) whatever PDFium does. On macOS
    it stays at that plateau, but not on Linux: glibc hands the pages back and the next drop
    climbs again (+154 MB at 1x, +454 MB at `-PpdfIterations=3`), and judged phases that
    dropped their bitmaps failed at random (`render-preview` +152 MB, `cycles` +170 MB, the
    same +172 MB at 3x: a high-water mark, not a leak). So every judged phase closes its
    bitmaps, and measures what PDFium and nucleus_pdf keep, never when Skia's cleaner runs.
  - `replay` (`-PpdfReplay=<file>`): times every operation on one input, with the text and
    layout side by side.
- `PdfFuzzIosTest` (iOS): the same fuzzer in process, 300 inputs (a native crash ends the run).
- `PdfFuzzWebTest` (js, wasmJs, `-PpdfWebE2e=true`): the same fuzzer against the worker's PDFium,
  300 inputs. The seed cannot be passed into the page; `kotlin.random` is the same generator
  everywhere, so a printed seed replays on the JVM.

Seeds are printed (`[torture] pdf-reader <scenario> seed=…`); replay with `-PpdfSeed=<seed>`,
scale every scenario with `-PpdfIterations=<n>`, on iOS with `SIMCTL_CHILD_NUCLEUS_PDF_TORTURE_SEED`
/ `…_ITERATIONS`.

## Licenses

THIRD_PARTY_NOTICES §11. The desktop JAR and the AAR carry `licenses/pdfium/` under
`META-INF/licenses/pdfium/`.
