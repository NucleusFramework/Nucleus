# document-writer internals

`document-writer` writes documents in common Kotlin alone (JVM, Android, iOS, JS): no native code, no
dependency, no reading nor rendering (that is `pdf`). It came from Zayit, where it exports books. Two
formats share one drawing API:

- `DocumentWriter<out C : PageCanvas>`: fonts, images, drawings, pages. `PdfWriter` is a
  `DocumentWriter<PdfCanvas>`, `XpsWriter` a `DocumentWriter<PageCanvas>`; code for both takes
  `DocumentWriter<PageCanvas>`.
- `PageCanvas` is what paper can show: glyphs, paths, images, clips, transformations, opacity, gradients.
  `PdfCanvas` adds what only a PDF holds (links, fields, tagged content, blend modes, groups, masks, tiles).
  Keep it so: a feature goes in `PageCanvas` only when both formats have it.

`state { }` is an extension on `C : PageCanvas`, so its block has the type of the canvas it is called on.

## XPS

The format of the Windows print path, there for `nucleus.print`; for a document to keep, write a PDF.

- **Coordinates.** Pages go up in points, XPS goes down in 96ths of an inch. One `Canvas` scales the page to
  points; everything else is written where it ends up, already transformed. Strokes and glyphs keep a
  `RenderTransform` (a pen and a letter are not points).
- **Fonts keep their glyph numbers** (`FontFile.keeping`): unused outlines are emptied, `Indices` are the
  shaper's. Windows wants `name`, `OS/2` and `cmap`, so a font without them is refused. Fonts are scrambled
  with their GUID (ECMA-388, 9.1.7.3); "print and preview" ones are declared restricted.
- **Text is glyphs only**, without `UnicodeString`: a printed page needs none, and right-to-left runs would
  need their glyphs in another order.
- **The pen never goes back.** `Indices` advances cannot be negative: a glyph left of the pen (a vowel point)
  has a null advance before it and a negative offset.
- **Images are at 96 dpi.** An `ImageBrush` counts in the size the file claims, so JPEGs have their JFIF
  density rewritten and their Exif and Photoshop segments dropped, without decoding; PNGs are written again.
- **Gradients that stop** (`extend = false`) end with clear colors 1/10000 further: MuPDF sorts the stops, and
  equal offsets came out in any order.
- **Drawings are repeated on each page.** The format shares only brushes, which printers may turn into pixels.

## Sheets

`PageSheets` (`@InternalNucleusDocumentApi`, for `nucleus.print`) puts pages on a printer's paper: `place`
gives the sheet and the transformation, `keeps` and `isReversed` the pages, asked at `finish()`, when their
number and order (`isFront`) are known. Pages left out stay in the file, out of its page list.

## Tests

- The same calls write the same bytes on every platform (`everyPlatformWritesTheSameFile`); after a wanted
  change, copy the new hash.
- PDF: read back with PDFium, with PDFKit on a Mac, and by the structure checker of the fuzzers.
- XPS: the package is read with the JDK's ZIP and XML (`XpsPackageTest`), and `XpsOracleTest` draws random
  pages in both formats, the PDF seen by PDFium, the XPS by MuPDF. It needs `mutool` (`mupdf-tools`) and skips
  without it. Left out of the comparison: opacity on radial gradients, which MuPDF ignores (libgxps does not).
- `-PdocumentSeed` replays a run, `-PdocumentIterations` multiplies it.
