# PDF internals: pdfium, pdf, pdf-compose

Three published modules, `dev.nucleusframework.*`, all Kotlin Multiplatform (`jvm`, `android`,
`iosArm64`, `iosSimulatorArm64`, `js`; `pdf` and `pdf-compose` add `wasmJs`):

| Module | Artifact | What it is |
|--------|----------|------------|
| `pdfium` | `nucleus.pdfium` | PDFium's whole C API as generated Kotlin bindings, plus `PdfiumMemory`. Ships the natives (JVM JAR, iOS klib; Android through `pdfium-android`) |
| `pdf` | `nucleus.pdf` | The document API, no UI: `openPdfDocument`, `PdfDocument` (pages, `renderPage` → `PdfBitmap`, text, text layout, links, metadata), typed open errors |
| `pdf-compose` | `nucleus.pdf-compose` | The reader UI imported from ComposePdfReader (MIT, same author): `PdfReader`, `PdfReaderState`, pages, thumbnails, selection, links |

`pdfium-android` (`nucleus.pdfium-android-natives`; `nucleus.pdfium-android` is `pdfium`'s own Android target) is `pdfium`'s Android runtime (`.so` files only), and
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

### Structs and callbacks

Every struct of the headers is generated too (`PdfiumStructs.kt`, 21 of them): a value class over
a pointer with a property per field, its layout computed at run time by `PdfiumStructLayout` from
`PdfiumMemory.pointerSize` / `cLongSize` (wasm32 has 4-byte pointers and `unsigned long`, LP64
8, Windows' `long` is 4). `PdfiumCallbacksTest` checks the sizes against the C compiler's
`sizeof` (`FPDF_FORMFILLINFO` 280 on LP64, ...).

A struct with function-pointer fields (`FPDF_FORMFILLINFO`, `IPDF_JSPLATFORM`, `FPDF_SYSFONTINFO`,
`FPDF_FILEACCESS`, `FPDF_FILEWRITE`, `UNSUPPORT_INFO`, `IFSDK_PAUSE`, `FX_FILEAVAIL`,
`FX_DOWNLOADHINTS`, ...) gets `create(handler)`: the handler is a class of nullable Kotlin
lambdas, the struct is filled with trampolines, and `PdfiumCallbacks` keys the handler on the
struct's address. The trampolines find it back through the callback's first argument (PDFium
passes the struct itself, or its `m_Param` / `clientData`, which `create` points at the struct)
and run it under `PdfiumCallbacks.guard`: an exception never crosses into C, it goes to
`PdfiumCallbacks.onError` and the callback returns 0. `release()` frees the struct and the entry.

- JVM / Android: `pdfium_callbacks_generated.c`, one C trampoline per callback signature (61)
  calling a static method of `PdfiumCallbackJni` (method ids cached in `nInit`; a PDFium thread
  is attached as a daemon), and `invokeX` to call a function pointer from Kotlin (a struct the
  caller got from PDFium, or `invokeTimerCallback`).
- iOS: `staticCFunction`.
- js: `Module.addFunction(fn, signature)`, `invokeX` through `getWasmTableEntry`, which
  `pdfium_runtime.mjs` exposes.

Signatures returning a struct by value (`FFI_GetLocalTime`) are left null. Keep rules
(`META-INF/proguard/nucleus-pdfium.pro`, copied to `pdfium-android/consumer-rules.pro`) and the
reachability metadata keep `PdfiumCallbackJni`, whose methods only C calls.

On the web, `PdfiumWasm.load()` brings pdfium.wasm up in the page (or a worker of the app's own)
for raw calls: a second PDFium instance, not the one `pdf`'s documents live in (theirs is in
`pdf`'s worker), so handles never cross between them.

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
  to it through `pdfium_glue.mjs` (ops `open`, `create`, `close`, `pageSize`, `render`, `text`,
  `layout`, `links`, and `call` / `callBytes` for the rest; answers `{id, ok, result}`,
  `{__ready: true}` at start, `(err=N)` on open errors).
  The worker loads its runtime with `new Function('u', 'return import(u)')`, so no consumer
  bundler tries to resolve it.

Rejected: the worker as `pdf`'s own js executable. `pdf`'s resources would contain its own
link output, and Gradle refuses the cycle (`compileProductionExecutableKotlinJs` →
`jsMainClasses` → `jsProcessResources` → stage → link). Hence the separate `pdf-worker`, which
compiles `pdf/src/engine` and `pdf/src/commonMain` (minus `PdfDocument.kt`) as sources.

### The document API

`PdfDocument` is one common class over an internal `PdfBackend`: `DirectPdfBackend` runs the
engine on `PdfiumDispatcher`, `WebPdfBackend` posts to the worker. Everything past the reader
basics (info and permissions, outline, page labels, search, attachments, signatures,
annotations, form fields and form input, page edits, text and images, save) is one
`@Serializable` `PdfRequest` that `PdfiumEngine.execute` dispatches (`PdfiumDispatch.kt`) and
answers in JSON, on every platform: the web adds no code per feature, `call` carries the
request's JSON to the worker and its answer back; `callBytes` answers bytes (attachments, save),
transferred. The public model (`PdfModel.kt`) is `@Serializable` for that reason. An edit
answers `Edited(ok, pageCount)`, which keeps `PdfDocument.pageCount` current.

Each document opens its form environment (`PdfiumForms`, a version-2 `FPDF_FORMFILLINFO` with
the generated callbacks): `FFI_Invalidate` collects the pages to redraw, `FFI_OnChange` marks
the document modified, URI and GoTo actions are collected for the caller. `formEvent` drains
them into its `PdfFormEventResult`. Save goes through an `FPDF_FILEWRITE` callback.

Native code reaches PDFium itself through `withPdfiumHandles { document, form -> }` on JVM,
Android and iOS (on the dispatcher; `refreshAfterRawEdit()` after changing pages behind the
API's back); on the web, through `PdfiumWasm.load()` (above).

PDFium behaviours the API works around, each found by a test:

- A check box reads as unchecked (`FPDFAnnot_IsChecked`) until the form layer has loaded its
  page: `annotations` calls `FORM_OnAfterLoadPage` first.
- `FORM_OnLButtonDown` is dropped unless the pointer entered the widget first
  (`FORM_OnMouseMove` creates the interactive field), and the release then goes to the field
  that has the focus (it toggled the check box instead of focusing the text field). `formEvent`
  sends a move before every press and double click: touch has no hover.
- `FPDFAnnot_GetColor` fails once the annotation has an appearance stream (PDFium makes one
  when it draws it): the color is read from the appearance's first object instead.
- The standard security handler up to R4 compares Latin-1 bytes: PDFium narrows each password
  character to its low byte, so `U+xx74` opens a document whose password ends in `t`. The
  torture test skips those candidates rather than expect a failure.

Rendering never copies on JVM, Android and iOS: `@InternalNucleusPdfApi renderPageInto` hands
the caller a `draw(pixels, stride, rgba)` that PDFium runs into memory the caller owns.
`pdf-compose` gives it the Skia `Bitmap`'s pixels (JVM, iOS) or the locked
`android.graphics.Bitmap` (`AndroidBitmapPixels`, `R,G,B,A` via `FPDF_REVERSE_BYTE_ORDER`). On
the web `renderPageBuffer` returns the worker's transferred BGRA buffer, which `pdf-compose`
copies straight into Skia's wasm memory. The public `renderPage` returns a `PdfBitmap` (RGBA).

The PDF bytes are copied into a fresh `ArrayBuffer` before they are transferred to the worker,
on js too: there a `ByteArray` *is* an `Int8Array`, and transferring its own buffer detached the
caller's array, so opening the same bytes again (a retry with the password) failed.

## pdf-compose: an interactive reader

`PdfReaderState` keeps what the composables draw beyond pages: `outline`, `searchResults` and
`currentSearchResult` (`search`, `nextSearchResult`, ...), `requestedPage` (`goToPage`, which
`PdfReader` scrolls to), `focusedFormField`, `isModified`, and a revision per page
(`pageRevision`) plus `documentRevision`: an edit through the state (`formEvent`, `edit { }`,
`markText`) drops the page's renders from the caches and bumps its revision, which restarts
`PdfPage`'s render effect; an edit that changes the pages (`edit` with no page list) reloads
every page. `pdfDocument` is the document itself, for the rest of the API.

`PdfPage` stacks, over the bitmap: search highlights, the text selection layer, links, then the
form layer (topmost, so a widget under a link still takes the press). The form layer is one box
per editable widget; a press goes to PDFium as move + down, its release as up, the keyboard as
`KeyDown` / `Char` / `KeyUp` with Windows virtual-key codes, Ctrl/Cmd+A, Z, Y and C as select
all, undo, redo and copy. While a field of the page has the focus, a press elsewhere on it ends
the editing (only then: a full-page layer would take the presses of links and text). Touch
keyboards are not raised: on a phone, fill fields with `setFormFieldText`. `PdfOutline` lists
the outline and calls `goToPage`.

Found by `PdfReaderUiTest` (the reader in an `ImageComposeScene`, real presses and keys,
`PDF_UI_SNAPSHOTS=<dir>` keeps the frames):

- One coroutine per form event let a release reach PDFium before its press: the events go
  through one channel, drained in order.
- The page is read again after a press (its value changed); a gesture keyed on the widget
  object, or on a `PageMapping` rebuilt at each recomposition, restarted there and lost the
  release. The gesture is keyed on the widget's index and rect and on the mapping (a data
  class).
- PDFium does not invalidate a check box toggled on release: the state redraws the event's
  page after every handled event.

## Performance

The target is no time spent outside PDFium. Two benchmarks measure each layer, off by default and
asserting nothing: `PdfBenchmarkTest` (`:pdf:jvmTest -PpdfBench=<file.pdf>`, `-PpdfBenchJfr=<file.jfr>`
for a JFR profile) times every operation raw (PDFium called directly), through the engine and
through the public API; `PdfReaderBenchmarkTest` (`:pdf-compose:jvmTest -PpdfBench=<file.pdf>`)
opens `PdfReader` in an `ImageComposeScene`, jumps through 30 pages and reports the time to the
first inked page and the CPU of the render workers. Once the work below was done, the reader's
JFR profile holds only PDFium frames.

What was found and changed (median of 12 pages, a text book and a scanned document):

| | before | after |
|---|---|---|
| `pageSize` | 680 µs | 19 µs: `FPDF_GetPageSizeByIndexF`, no page load |
| `pageTextLayout` | 12 ms | 1.7 ms: see below |
| `annotations` | 1.1 ms | 0.7 ms |
| reader, first page (book / scan) | 136 / 165 ms | 19 / 51 ms |
| reader, worker CPU over 30 jumps (book / scan) | 185 / 1650 ms | 158 / 1285 ms |
| wasmJs render of 1240 × 1754 | 44 ms | 16.6 ms (js: 9.8 ms) |
| wasmJs open of a small PDF | 1.5 ms | 0.3 ms |

- **No JSON off the web.** Requests ran through a JSON round trip on every platform; JVM,
  Android and iOS now call the engine and get typed results (`PdfiumEngine.run`). Only the web
  worker serializes (`execute`, written straight to a string, no `JsonElement` tree).
- **Text layout.** `FPDFText_GetBoundedText` once per rect scans every character of the page
  (O(rects × chars)). `PdfiumRectText` reads the characters' boxes once and answers each rect
  from a grid, emulating `CPDF_TextPage::GetTextByPredicate` (spaces, line feeds, `\r\n` on a
  y change); `PdfiumEngineTextTest` checks it against `GetBoundedText` on the fixtures, 300
  fuzzed documents and, with `-PpdfBench`, a real book.
- **No allocation per read.** `readDoubles` reads typed values (it allocated a `ByteArray` per
  call); js caches its `DataView` until the wasm memory grows (one per field read before).
- **Pixel buffer.** Renders reuse one PDFium buffer (kept up to 32 MiB, freed with the last
  document). The `ByteArray` copy into `PdfBitmap` (+1.5 ms for 1240 × 1754) is the floor of an
  API that hands out bytes; `renderPageInto` skips it.
- **wasmJs copies.** The stdlib's `Int8Array.toByteArray()` crosses into JS once per byte; the
  bridge copies in one block into Kotlin's linear memory and reads it there.
- **Reader.** A FULL render is shared between the page and the prefetch (one in-flight render per
  key, cached only if the page was not invalidated meanwhile); the first render of a page is not
  debounced; the page shows the widest cached render (or its thumbnail) while the right size
  renders; page size, layout, links and widgets reload only when the content changes, not on
  every revision; search highlights are indexed per page.
- **Search** runs in batches of 16 pages, so renders get PDFium's thread in between (one request
  for a whole book held it for half a second); pages outside the 4 kept open are loaded for the
  search only, so it does not push out the pages on screen.

Tried and rejected:

- **A preview render before the full one.** The scan: preview 31 ms, preview + full 57 ms, full
  alone 44 ms; the book: 1.7, 4.5 and 3.4 ms. The preview delays the real page by its own cost;
  even with `FPDF_RENDER_NO_SMOOTHIMAGE` / `NO_SMOOTHPATH` a scan preview still costs 21 ms
  (image decoding is the floor). Removed: the full render comes first.
- **8-byte loads in the wasmJs copy** (`loadLong` and shifts): 22 ms against 16.6 ms for a load
  per byte.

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
the fixtures are copied in both modules (KMP has no test fixtures). `PdfFeaturesTest` (`pdf`)
covers the rest of the API on `FeaturesPdf` (an outline, page labels, an AcroForm with a text
field, a check box and a combo box, an embedded file, text on two pages), and
`PdfReaderStateFeaturesTest` (`pdf-compose`) the state around it; `PdfReaderUiTest` (JVM only)
drives the reader itself. `pdfium`'s `jvmTest` opens a document through the raw bindings and
`PdfiumCallbacksTest` checks the generated structs and callbacks (sizes, save, file access,
exceptions); `pdf`'s `PdfiumRawWebTest` does the same on the page's own pdfium.wasm. The web tests need a Chrome, so `preMerge` skips them: run
them with `-PpdfWebE2e=true` (`karma.config.d/pdfium.js` serves the worker, its runtime and
`pdfium.wasm` at the page root, where the glue looks for them). Kotlin/JS copies no dependency's
resources into a test bundle, so `pdf-compose`'s web tests take them from `pdf`'s build. The
Android path has no instrumented test in the build: it was run on an emulator by adding
`withDeviceTest` and a copy of `readerTest` locally (`pdf` 21 tests, `pdf-compose` 8).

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
