# PDF internals: pdfium, pdf, pdf-compose

Three published modules, `dev.nucleusframework.*`, all Kotlin Multiplatform (`jvm`, `android`,
`iosArm64`, `iosSimulatorArm64`, `js`; `pdf` and `pdf-compose` add `wasmJs`):

| Module | Artifact | What it is |
|--------|----------|------------|
| `pdfium` | `nucleus.pdfium` | PDFium's whole C API as generated Kotlin bindings, plus `PdfiumMemory`. Ships the natives (JVM JAR, iOS klib; Android through `pdfium-android`) |
| `pdf` | `nucleus.pdf` | The document API, no UI: `openPdfDocument`, `PdfDocument` (pages, `renderPage` → `PdfBitmap`, text, text layout, links, metadata), typed open errors |
| `pdf-compose` | `nucleus.pdf-compose` | The reader UI imported from ComposePdfReader (MIT, same author): `PdfReader`, `PdfReaderState`, pages, thumbnails, selection, links |

`pdfium-android` (`nucleus.pdfium-android`) is `pdfium`'s Android runtime (`.so` files only), and
`pdf-worker` (not published) is the Kotlin/JS Web Worker `pdf` embeds.

## pdfium: generated bindings

`pdfium/generator/generate.py` reads PDFium's public headers with `clang -ast-dump=json` and
writes, committed under `src/*/generated/` and `src/main/native/shared/pdfium_jni_generated.c`:

- `commonMain`: one `public expect fun` per exported function, its KDoc the header's comment,
  and `PdfiumConstants.kt` (the integer `#define`s);
- `directMain` (JVM, Android, iOS): `@ExternalSymbolName("FPDF_X") public actual external fun`.
  JVM and Android reach C through a JNI forwarder per function (`Java_…_PdfiumJni_<name>`, a
  plain cast per argument: no Java object touched, nothing to look up), iOS binds the symbol
  itself (`@ExternalSymbolName` is an `@OptionalExpectation` whose iOS `actual` is a typealias of
  `kotlin.native.SymbolName`; `SymbolNameIsInternal` is opted into everywhere, as skiko does);
- `jsMain`: the same functions over the emscripten module (`PdfiumWasm.module._FPDF_X`).

Types crossing the boundary: pointers, `unsigned long` and `size_t` are `Long`, `int` and enums
`Int`, `float` / `double` as is. Functions taking a struct by value are skipped (listed in
`generator/bindings-report.md` with the platform-only ones); three `FSDK_*` hooks are missing
from bblanchon's wasm build and throw there. Memory is `PdfiumMemory` (alloc / free / read /
write / typed get / set): `NucleusPdfium` C helpers on JNI, posix on iOS, the wasm heap on js.
Regenerate after a `pdfium.version` bump with `./gradlew :pdfium:generatePdfiumBindings`
(downloads the Linux headers + library and the wasm build; needs `clang` and `nm`).

Rejected: a hand-written C API (`nucleus_pdf.c`, the first version) meant one C function and one
Kotlin `external` per feature, and exposed a fraction of PDFium (see the report for the
coverage). A generator keeps the whole API one regeneration away.

## pdf: one engine everywhere

`PdfiumEngine` (`pdf/src/engine`) is the document logic, written once over the bindings: page
cache, rendering, text, layout, links. It is compiled twice:

- into `pdf`'s `directMain` (JVM, Android, iOS), called on `PdfiumDispatcher`;
- into `pdf-worker`, a Kotlin/JS executable (`-Xir-per-module=false`, one `.mjs`), which `pdf`
  ships as `pdfium_worker.mjs` beside `pdfium.wasm`: the web runs the same engine in a Web
  Worker, so parsing and rendering never block the page's only thread. `pdf`'s `webMain` talks
  to it through `pdfium_glue.mjs` (ops `open`, `close`, `pageSize`, `render`, `text`, `layout`,
  `links`; answers `{id, ok, result}`, `{__ready: true}` at start, `(err=N)` on open errors).
  The worker loads its runtime with `new Function('u', 'return import(u)')`, so no consumer
  bundler tries to resolve it.

Rejected: the worker as `pdf`'s own js executable. `pdf`'s resources would contain its own
link output, and Gradle refuses the cycle (`compileProductionExecutableKotlinJs` →
`jsMainClasses` → `jsProcessResources` → stage → link). Hence the separate `pdf-worker`, which
compiles `pdf/src/engine` and `pdf/src/commonMain` (minus `PdfDocument.kt`) as sources.

Rendering never copies on JVM, Android and iOS: `@InternalNucleusPdfApi renderPageInto` hands
the caller a `draw(pixels, stride, rgba)` that PDFium runs into memory the caller owns.
`pdf-compose` gives it the Skia `Bitmap`'s pixels (JVM, iOS) or the locked
`android.graphics.Bitmap` (`AndroidBitmapPixels`, `R,G,B,A` via `FPDF_REVERSE_BYTE_ORDER`). On
the web `renderPageBuffer` returns the worker's transferred BGRA buffer, which `pdf-compose`
copies straight into Skia's wasm memory. The public `renderPage` returns a `PdfBitmap` (RGBA).

The PDF bytes are copied into a fresh `ArrayBuffer` before they are transferred to the worker,
on js too: there a `ByteArray` *is* an `Int8Array`, and transferring its own buffer detached the
caller's array, so opening the same bytes again (a retry with the password) failed.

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
  The web worker checks the document is alive before each operation (the JS worker it
  replaced ran PDFium on a freed document, and freed it twice on a double close).
- `openPdfDocument` captures the document inside `withContext`: when the caller is cancelled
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
- A damaged document can link past its last page: such a GoTo target becomes -1 (the browser
  fuzz found the old JS worker passing page 7 of 3 on).
- Sizes whose buffer cannot be allocated are refused (`_malloc` returned 0 in the old JS
  worker, and the fill that followed overwrote the start of the wasm heap).

## Errors

`openPdfDocument` throws `PdfPasswordException` (missing or wrong password, PDFium error 4) or
`PdfFormatException` (error 3); any other code is an `IllegalStateException`. `pdf-compose`'s
`PdfReaderState.open` never throws (except cancellation): they become
`PdfError.PasswordRequired`, `PdfError.InvalidFormat` and `PdfError.NativeFailure`.

## PDFium binaries

Pinned in `src/main/native/shared/pdfium.version` (a `chromium/<build>` tag of
bblanchon/pdfium-binaries). Nothing is committed: build scripts and Gradle tasks download the
archives into `pdfium/build/pdfium/<build>/` (`pdf/build/…` for the wasm build) (`fetch_pdfium.sh`, `FetchArchiveTask`;
`PDFIUM_BASE_URL` overrides the host for the shell scripts).

| Platform | Built by | Ships |
|----------|----------|-------|
| macOS | `pdfium/…/macos/build.sh` (arm64 + x64) | `libnucleus_pdfium.dylib` + `libpdfium.dylib` |
| Linux | `pdfium/…/linux/build.sh` (host arch) | `libnucleus_pdfium.so` + `libpdfium.so` |
| Windows | `pdfium/…/windows/build.bat` (x64 + ARM64) | `nucleus_pdfium.dll` + `pdfium.dll` |
| Android | `pdfium-android` (NDK clang task, 4 ABIs) | `libnucleus_pdfium.so` + `libpdfium.so` |
| iOS | `pdfium/…/ios/build.sh` via `buildNativeIos` (macOS hosts) | `libpdfium.a` in the klib |
| web | `:pdf:generatePdfiumWeb` + `:pdf:stagePdfWorker` | `pdfium.wasm`, `pdfium_runtime.mjs`, `pdfium_worker.mjs`, glue as a Kotlin string |

### Desktop loading

`NativeLibraryLoader.load("nucleus_pdfium", sidecarFiles = [the PDFium library])`: both ship loose
next to each other, and `nucleus_pdfium` finds PDFium in its own directory:

- macOS: bblanchon's dylib has the install name `./libpdfium.dylib` (relative to the process's
  working directory). `build.sh` rewrites it to `@loader_path/libpdfium.dylib` in both libraries
  and re-signs ad hoc.
- Linux: `-Wl,-rpath,'$ORIGIN'`.
- Windows never looks in the directory of the DLL that needs a dependency: `nucleus_pdfium.dll` is
  linked with `/DELAYLOAD:pdfium.dll`, and its `JNI_OnLoad` loads `pdfium.dll` from its own
  directory first, so the delay-load helper finds it already in the process.

### Android

AGP 9's KMP Android library plugin has no `externalNativeBuild` and no `jniLibs`, hence the
separate `com.android.library` module. A plain task calls the NDK's clang (no CMake, configuring
needs no NDK) and the output goes in through `sources.jniLibs.addGeneratedSourceDirectory`.
`ndkVersion` is GitHub's runner default, overridable with `-Pnucleus.android.ndkVersion=…`.
Libraries are linked with `max-page-size=16384` (16 KB pages).

### iOS

A header-less cinterop (`pdfium`) only carries `staticLibraries` + `libraryPaths` +
`-lc++`, so `libpdfium.a` travels inside the klib and link into the app; the Kotlin side calls
the symbols through `@SymbolName`. bblanchon publishes no iOS static build, so the archive comes
from NucleusFramework/pdfium-binaries (`ios-static-<build>`).

## Tests

`pdf/src/readerTest` (`jvmTest`, `iosSimulatorArm64Test`, `jsBrowserTest`, `wasmJsBrowserTest`:
the `reader` group, every target but Android) runs the document suite on every path against
PDFs built in memory (`TestPdfs.kt`: exact xref offsets; `EncryptedPdf.kt`, a real AES-128
document Core Graphics encrypted): metadata (non-BMP title), page sizes, text and geometry,
non-BMP text, annotation / GoTo / web links, rendered pixels, typed open errors, passwords, a
closed document. `pdf-compose/src/readerTest` runs `PdfReaderStateTest` on the same targets
(error mapping, a document replaced under 8 readers, dispose racing open, hostile arguments);
the fixtures are copied in both modules (KMP has no test fixtures). `pdfium`'s `jvmTest` opens a
document through the raw bindings. The web tests need a Chrome, so `preMerge` skips them: run
them with `-PpdfWebE2e=true` (`karma.config.d/pdfium.js` serves the worker, its runtime and
`pdfium.wasm` at the page root, where the glue looks for them). Kotlin/JS copies no dependency's
resources into a test bundle, so `pdf-compose`'s web tests take them from `pdf`'s build. The
Android path is compiled but has no instrumented test.

### Torture

Oracles come from the documents, never from the library: every page of a `ColoredPdf` is filled
with a color derived from (document, page) and says `doc <id> page <p>`, so a rendered pixel or
an extracted string tells which document and page answered.

- `PdfRaceTortureTest` (`pdf`'s `readerTest`: JVM and iOS on real threads, js and wasmJs in the
  browser): 16 workers on 6 documents at once (pixels, text, layout, sizes, links all from the
  right document), close racing every operation, cancellation storms (the serial PDFium thread
  must still answer), hostile arguments (page indices to `Int.MIN_VALUE` /
  `Int.MAX_VALUE`, sizes 0 / negative / 1 x 4096, 100 000-character and random UTF-16
  passwords), and the encrypted document (no / empty / wrong / right password).
- `PdfTortureTest` (JVM) runs `PdfTortureMain` in a child JVM per scenario, so a native crash or
  a PDFium hang fails the test instead of killing the runner; output in
  `pdf/build/torture/<scenario>.log`.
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
    raw bindings, renders, text and links, full cycles, cancelled opens. The renders produce
    `PdfBitmap`s (plain arrays): no Skia bitmap is involved since the split. Before it, phases
    that dropped Skia bitmaps unclosed failed at random on Linux (Skia frees them after a GC
    nothing triggers, and glibc hands the pages back so the next drop climbs again: +150 to
    +454 MB of high-water mark, not a leak); judged phases closed every bitmap.
  - `replay` (`-PpdfReplay=<file>`): times every operation on one input, with the text and
    layout side by side.
- `PdfFuzzIosTest` (iOS): the same fuzzer in process, 300 inputs (a native crash ends the run).
- `PdfFuzzWebTest` (js, wasmJs, `-PpdfWebE2e=true`): the same fuzzer against the worker's PDFium,
  300 inputs. The seed cannot be passed into the page; `kotlin.random` is the same generator
  everywhere, so a printed seed replays on the JVM.

Seeds are printed (`[torture] pdf <scenario> seed=…`); replay with `-PpdfSeed=<seed>`,
scale every scenario with `-PpdfIterations=<n>`, on iOS with `SIMCTL_CHILD_NUCLEUS_PDF_TORTURE_SEED`
/ `…_ITERATIONS`.

## Licenses

THIRD_PARTY_NOTICES §11. `pdfium`'s desktop JAR and the AAR carry `licenses/pdfium/` under
`META-INF/licenses/pdfium/`.
