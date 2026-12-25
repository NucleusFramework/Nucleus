# print internals

`PrintDialog.print(title, parent, scaling) { … }` shows the system's print dialog and prints what the block
draws with `document-writer`. The app never sees the format. `NucleusWindow.print` (`nucleus-application`,
`compileOnly` like `share`) attaches the dialog to the window.

| | Dialog | Document |
|---|---|---|
| macOS | `NSPrintOperation` of a `PDFDocument`, a sheet of the window | PDF, written **before** the dialog: it has a preview |
| Linux | `org.freedesktop.portal.Print` `PreparePrint` | PDF, written after it, sent by `Print` with its token |
| Windows | `PrintDlgExW`, on an STA thread of its own | XPS, written after it, through the XPS object model |

Why not one PDF everywhere: Windows prints no PDF by itself. PDFium renders one through GDI (Chromium does), but
that ships ~7 MB and turns text into GDI calls; an XPS is what the spooler takes.

## Who does what

The dialog's answer is a `Sheet`: paper, scale, page ranges, order, parity. The rest stays with the system.

- **macOS**: everything is AppKit's. `ShrinkToFit` and `Fit` keep inside the printer's margins there, so an A4
  page on A4 paper is a little smaller. A failure and a refusal both answer `success: NO`:
  `NSPrintInfo.jobDisposition` tells them apart.
- **Linux**: read in the portals' code (GNOME, GTK, KDE). Ranges and scale are the app's. Copies, sides, order,
  odd / even pages are asked of the printer by the portal, so applying them here would do them twice; but when
  the user prints **to a file** (`output-uri`) nobody else does them, and order and parity become ours. Pages per
  sheet: done by CUPS under GNOME, left to apps by KDE and not done here. `page-ranges` count from 0. The job is
  called "Document from <app>" by GNOME, whatever the title.
- **Windows**: `DEVMODE` becomes a print ticket (`PTConvertDevModeToPrintTicket`), so copies, sides, trays and
  quality follow. The paper is read from the driver (`CreateIC` + `GetDeviceCaps`), turned as asked.

A page across its paper gets a sheet turned like it on Linux (CUPS turns it, a file reads upright), and is
turned on the sheet on Windows, where a sheet's orientation is the ticket's.

The document goes through a temporary file only its owner can read, deleted when `print` returns or the app
quits.

## Tests

- `ChosenSheetsTest`: placement, scaling, selection. `cargo test`: reading the portals' answers.
- Linux E2E, `scripts/linux-print-e2e.py`: a headless GNOME Shell with the real portal and a private cupsd;
  the dialog is filled in through AT-SPI and a virtual keyboard. Local only, as the CI image has no GNOME 50.
  Traps it works around: the shell with Xwayland hangs at start (PulseAudio's client waits for X, which waits
  for the shell), the system's `cupsd` is confined by AppArmor to its own directories, and a new session opens
  its overview, which takes the keyboard.
- Windows, in `build-natives.yaml`: `print/src/main/native/fixtures/sample.xps` through the object model and a
  ticket to "Microsoft Print to PDF". The dialog itself is not driven. The fixture is
  `examples/print-demo` run with `xps <file>`.
- macOS: by hand with `examples/print-demo` (`./gradlew :examples:print-demo:run`).
