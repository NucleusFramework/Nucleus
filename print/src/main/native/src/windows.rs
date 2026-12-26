//! The Win32 print dialog, then the XPS print path: the document is an XPS package, opened by the
//! system's own object model and written page by page to the print job, with the print ticket made
//! from the dialog's `DEVMODE` (copies, sides, trays, quality…).

use std::os::windows::ffi::OsStrExt;
use std::path::Path;

use windows::core::{w, PCWSTR};
use windows::Win32::Foundation::{GlobalFree, HGLOBAL, HWND};
use windows::Win32::Graphics::Gdi::{
    CreateICW, DeleteDC, GetDeviceCaps, DEVMODEA, DEVMODEW, LOGPIXELSX, LOGPIXELSY, PHYSICALHEIGHT, PHYSICALWIDTH,
};
use windows::Win32::Graphics::Printing::PrintTicket::{
    kPTJobScope, PTCloseProvider, PTConvertDevModeToPrintTicket, PTOpenProvider,
};
use windows::Win32::Storage::Xps::Printing::{
    IPrintDocumentPackageTargetFactory, PrintDocumentPackageTargetFactory, ID_DOCUMENTPACKAGETARGET_MSXPS,
};
use windows::Win32::Storage::Xps::{IXpsOMObjectFactory, IXpsOMPackageTarget, XpsOMObjectFactory};
use windows::Win32::System::Com::StructuredStorage::CreateStreamOnHGlobal;
use windows::Win32::System::Com::{
    CoCreateInstance, CoInitializeEx, CoUninitialize, IStream, CLSCTX_INPROC_SERVER, COINIT, COINIT_APARTMENTTHREADED,
    COINIT_MULTITHREADED, STREAM_SEEK_SET,
};
use windows::Win32::System::Memory::{GlobalLock, GlobalSize, GlobalUnlock};
use windows::Win32::System::Threading::GetCurrentProcessId;
use windows::Win32::UI::Controls::Dialogs::{
    PrintDlgExW, DEVNAMES, PD_HIDEPRINTTOFILE, PD_NOCURRENTPAGE, PD_NOSELECTION, PD_PAGENUMS, PD_RESULT_PRINT,
    PD_USEDEVMODECOPIESANDCOLLATE, PRINTDLGEXW, PRINTPAGERANGE, START_PAGE_GENERAL,
};
use windows::Win32::UI::WindowsAndMessaging::{
    GetAncestor, GetForegroundWindow, GetWindowThreadProcessId, IsWindow, GA_ROOT,
};

use crate::{Error, Parent, Parity, Result, Sheet};

const POINTS_PER_INCH: f64 = 72.0;
const MAX_RANGES: usize = 32;
/// `PDERR_NODEFAULTPRN` and `PDERR_NODEVICES`, as the dialog's `HRESULT`s carry them.
const NO_PRINTER: [i32; 2] = [0x1008, 0x1007];

/// A dialog that was accepted: the printer, and its settings as its driver keeps them.
pub(crate) struct Job {
    title: String,
    printer: Vec<u16>,
    /// A `DEVMODEW` and what the driver adds after it, aligned.
    mode: Vec<u64>,
    mode_size: usize,
}

impl Job {
    fn mode(&self) -> *const DEVMODEW {
        self.mode.as_ptr().cast()
    }
}

pub(crate) fn is_available() -> bool {
    true
}

pub(crate) fn print_pdf(_title: String, _path: String, _window: i64, _scaling: i32) -> Result<bool> {
    Err(Error::Unsupported("Windows shows its dialog first".to_owned()))
}

/// On a thread of its own: the dialog wants a single-threaded apartment, whatever the caller's is.
pub(crate) fn show_dialog(title: &str, parent: &Parent) -> Result<Option<(Job, Sheet)>> {
    let owner = owner(parent.handle)?.0 as isize;
    let title = title.to_owned();
    std::thread::Builder::new()
        .name("nucleus-print-dialog".to_owned())
        .spawn(move || {
            let _com = Com::start(COINIT_APARTMENTTHREADED)?;
            ask(title, HWND(owner as *mut _))
        })?
        .join()
        .unwrap_or_else(|_| Err(Error::Platform("the print dialog failed".to_owned())))
}

fn ask(title: String, owner: HWND) -> Result<Option<(Job, Sheet)>> {
    let mut ranges = [PRINTPAGERANGE::default(); MAX_RANGES];
    let mut dialog = PRINTDLGEXW {
        lStructSize: size_of::<PRINTDLGEXW>() as u32,
        hwndOwner: owner,
        Flags: PD_USEDEVMODECOPIESANDCOLLATE | PD_NOSELECTION | PD_NOCURRENTPAGE | PD_HIDEPRINTTOFILE,
        nMaxPageRanges: MAX_RANGES as u32,
        lpPageRanges: ranges.as_mut_ptr(),
        nMinPage: 1,
        // The document is written after the answer: its length is not known yet
        nMaxPage: 99_999,
        nCopies: 1,
        nStartPage: START_PAGE_GENERAL,
        ..Default::default()
    };
    // SAFETY: the structure and the ranges outlive the call, which waits for the dialog.
    let shown = unsafe { PrintDlgExW(&mut dialog) };
    let mode = Global(dialog.hDevMode);
    let names = Global(dialog.hDevNames);
    if let Err(error) = shown {
        return if NO_PRINTER.contains(&(error.code().0 & 0xFFFF)) { Err(Error::NoPrinter) } else { Err(error.into()) };
    }
    if dialog.dwResultAction != PD_RESULT_PRINT {
        return Ok(None);
    }
    let mode_bytes = mode.bytes();
    let mut mode = vec![0u64; mode_bytes.len().div_ceil(8)];
    // SAFETY: `mode` is at least as long, and u64 has no invalid value.
    unsafe { std::ptr::copy_nonoverlapping(mode_bytes.as_ptr(), mode.as_mut_ptr().cast(), mode_bytes.len()) };
    let job = Job { title, printer: device(&names.bytes())?, mode, mode_size: mode_bytes.len() };
    let mut sheet = sheet(&job)?;
    if dialog.Flags.contains(PD_PAGENUMS) {
        sheet.ranges = ranges[..dialog.nPageRanges as usize]
            .iter()
            .map(|range| (range.nFromPage.saturating_sub(1), range.nToPage.saturating_sub(1)))
            .collect();
    }
    Ok(Some((job, sheet)))
}

/// The name of the printer, with its zero.
fn device(names: &[u8]) -> Result<Vec<u16>> {
    let missing = || Error::Platform("the print dialog gave no printer".to_owned());
    if names.len() < size_of::<DEVNAMES>() {
        return Err(missing());
    }
    // SAFETY: long enough, and read without alignment.
    let offset = unsafe { names.as_ptr().cast::<DEVNAMES>().read_unaligned() }.wDeviceOffset as usize;
    let characters = names.chunks_exact(2).map(|pair| u16::from_le_bytes([pair[0], pair[1]])).skip(offset);
    let mut name = characters.take_while(|&c| c != 0).collect::<Vec<_>>();
    if name.is_empty() {
        return Err(missing());
    }
    name.push(0);
    Ok(name)
}

/// The paper, turned as the user asked, from the driver itself: `DEVMODE` may only name it.
fn sheet(job: &Job) -> Result<Sheet> {
    // SAFETY: the name ends with a zero, and the mode is the driver's own.
    let context = unsafe { CreateICW(w!("WINSPOOL"), PCWSTR(job.printer.as_ptr()), None, Some(job.mode())) };
    if context.is_invalid() {
        return Err(windows::core::Error::from_thread().into());
    }
    // SAFETY: a live context, deleted once.
    let inches = |length, density| unsafe {
        f64::from(GetDeviceCaps(Some(context), length)) / f64::from(GetDeviceCaps(Some(context), density).max(1))
    };
    let width = inches(PHYSICALWIDTH, LOGPIXELSX) * POINTS_PER_INCH;
    let height = inches(PHYSICALHEIGHT, LOGPIXELSY) * POINTS_PER_INCH;
    let _ = unsafe { DeleteDC(context) };
    if width <= 0.0 || height <= 0.0 {
        return Err(Error::Platform("the printer tells no paper size".to_owned()));
    }
    Ok(Sheet { width, height, scale: 1.0, reversed: false, parity: Parity::All, ranges: Vec::new() })
}

pub(crate) fn send(job: Job, path: &Path) -> Result<()> {
    let _com = Com::start(COINIT_MULTITHREADED)?;
    write(&job, path, None)
}

/// `output` takes what a printer that makes files makes, in place of the question it asks.
fn write(job: &Job, path: &Path, output: Option<&IStream>) -> Result<()> {
    let path = wide(path.as_os_str());
    let title = wide(job.title.as_ref());
    // SAFETY: every string ends with a zero and outlives its call; the rest are COM references.
    unsafe {
        let factory: IXpsOMObjectFactory = CoCreateInstance(&XpsOMObjectFactory, None, CLSCTX_INPROC_SERVER)?;
        let package = factory.CreatePackageFromFile(PCWSTR(path.as_ptr()), false)?;
        let sequence = package.GetDocumentSequence()?;

        let targets: IPrintDocumentPackageTargetFactory =
            CoCreateInstance(&PrintDocumentPackageTargetFactory, None, CLSCTX_INPROC_SERVER)?;
        let ticket = ticket(job)?;
        let target = targets.CreateDocumentPackageTargetForPrintJob(
            PCWSTR(job.printer.as_ptr()),
            PCWSTR(title.as_ptr()),
            output,
            &ticket,
        )?;
        let pages: IXpsOMPackageTarget = target.GetPackageTarget(&ID_DOCUMENTPACKAGETARGET_MSXPS)?;
        let writer = pages.CreateXpsOMPackageWriter(&sequence.GetPartName()?, None, None)?;
        let documents = sequence.GetDocuments()?;
        for i in 0..documents.GetCount()? {
            let document = documents.GetAt(i)?;
            writer.StartNewDocument(&document.GetPartName()?, None, None, None, None)?;
            let references = document.GetPageReferences()?;
            for j in 0..references.GetCount()? {
                let reference = references.GetAt(j)?;
                let size = reference.GetAdvisoryPageDimensions()?;
                writer.AddPage(&reference.GetPage()?, &size, None, None, None, None)?;
                // Written: the next pages need its memory
                reference.DiscardPage()?;
            }
        }
        writer.Close()?;
    }
    Ok(())
}

/// The print ticket that says what the dialog's settings do.
unsafe fn ticket(job: &Job) -> Result<IStream> {
    let stream = CreateStreamOnHGlobal(HGLOBAL::default(), true)?;
    let provider = PTOpenProvider(PCWSTR(job.printer.as_ptr()), 1)?;
    let converted = PTConvertDevModeToPrintTicket(
        provider,
        job.mode_size as u32,
        job.mode().cast::<DEVMODEA>(),
        kPTJobScope,
        &stream,
    );
    let _ = PTCloseProvider(provider);
    converted?;
    stream.Seek(0, STREAM_SEEK_SET, None)?;
    Ok(stream)
}

// ---------------------------------------------------------------------------------------------
// Windows, memory, COM
// ---------------------------------------------------------------------------------------------

/// The top-level window of `handle`, or the app's own in front: the dialog must have an owner.
fn owner(handle: i64) -> Result<HWND> {
    // SAFETY: these calls accept any handle.
    unsafe {
        if handle != 0 {
            let window = HWND(handle as *mut _);
            return if IsWindow(Some(window)).as_bool() { Ok(GetAncestor(window, GA_ROOT)) } else { Err(Error::NoWindow) };
        }
        let front = GetForegroundWindow();
        let mut process = 0;
        GetWindowThreadProcessId(front, Some(&mut process));
        if process == GetCurrentProcessId() { Ok(front) } else { Err(Error::NoWindow) }
    }
}

fn wide(text: &std::ffi::OsStr) -> Vec<u16> {
    text.encode_wide().chain([0]).collect()
}

/// Global memory the dialog leaves to its caller.
struct Global(HGLOBAL);

impl Global {
    fn bytes(&self) -> Vec<u8> {
        if self.0.is_invalid() {
            return Vec::new();
        }
        // SAFETY: a live handle, read while locked, within its size.
        unsafe {
            let data = GlobalLock(self.0).cast::<u8>();
            if data.is_null() {
                return Vec::new();
            }
            let bytes = std::slice::from_raw_parts(data, GlobalSize(self.0)).to_vec();
            let _ = GlobalUnlock(self.0);
            bytes
        }
    }
}

impl Drop for Global {
    fn drop(&mut self) {
        if !self.0.is_invalid() {
            // SAFETY: owned by this value alone.
            let _ = unsafe { GlobalFree(Some(self.0)) };
        }
    }
}

/// COM on this thread, for as long as the value lives. A thread already in another apartment keeps
/// it: every object used here works in both.
struct Com(bool);

impl Com {
    fn start(kind: COINIT) -> Result<Self> {
        // SAFETY: balanced by drop, when it succeeded.
        Ok(Self(unsafe { CoInitializeEx(None, kind) }.is_ok()))
    }
}

impl Drop for Com {
    fn drop(&mut self) {
        if self.0 {
            unsafe { CoUninitialize() };
        }
    }
}

impl From<windows::core::Error> for Error {
    fn from(value: windows::core::Error) -> Self {
        Error::Platform(format!("Windows: {value}"))
    }
}

#[cfg(test)]
mod tests {
    use std::path::PathBuf;
    use std::time::{Duration, Instant};

    use windows::Win32::Graphics::Printing::{ClosePrinter, DocumentPropertiesW, OpenPrinterW};
    use windows::Win32::System::Com::{STGC_DEFAULT, STGM_CREATE, STGM_READWRITE, STGM_SHARE_DENY_WRITE};
    use windows::Win32::UI::Shell::SHCreateStreamOnFileEx;

    use super::*;

    const DM_OUT_BUFFER: u32 = 2;

    /// What the dialog gives when the user changes nothing.
    fn job(printer: &str) -> Job {
        let printer = wide(printer.as_ref());
        unsafe {
            let mut handle = Default::default();
            OpenPrinterW(PCWSTR(printer.as_ptr()), &mut handle, None).expect("the printer");
            let size = DocumentPropertiesW(None, handle, PCWSTR(printer.as_ptr()), None, None, 0) as usize;
            let mut mode = vec![0u64; size.div_ceil(8)];
            let mode_pointer = mode.as_mut_ptr().cast::<DEVMODEW>();
            let done = DocumentPropertiesW(None, handle, PCWSTR(printer.as_ptr()), Some(mode_pointer), None, DM_OUT_BUFFER);
            assert!(done > 0, "no settings");
            let _ = ClosePrinter(handle);
            Job { title: "Nucleus E2E".to_owned(), printer, mode, mode_size: size }
        }
    }

    /// The whole path but the dialog, through the printer every Windows has. Its answer is a PDF,
    /// left at `NUCLEUS_PRINT_E2E`: without it the test is skipped.
    #[test]
    fn an_xps_document_is_printed() {
        let Some(output) = std::env::var_os("NUCLEUS_PRINT_E2E").map(PathBuf::from) else {
            return println!("skipped: NUCLEUS_PRINT_E2E names no file");
        };
        let _com = Com::start(COINIT_MULTITHREADED).unwrap();
        let job = job("Microsoft Print to PDF");
        let sheet = sheet(&job).unwrap();
        println!("sheet {sheet:?}");
        assert!((500.0..700.0).contains(&sheet.width) && (700.0..900.0).contains(&sheet.height), "{sheet:?}");

        let path = wide(output.as_os_str());
        let stream = unsafe {
            let mode = STGM_CREATE | STGM_READWRITE | STGM_SHARE_DENY_WRITE;
            SHCreateStreamOnFileEx(PCWSTR(path.as_ptr()), mode.0, 0x80, true, None).unwrap()
        };
        let sample = Path::new(env!("CARGO_MANIFEST_DIR")).join("fixtures/sample.xps");
        write(&job, &sample, Some(&stream)).unwrap();

        // The printer goes on after the job is given
        let start = Instant::now();
        loop {
            let _ = unsafe { stream.Commit(STGC_DEFAULT) };
            let pdf = std::fs::read(&output).unwrap_or_default();
            if pdf.windows(5).any(|bytes| bytes == b"%%EOF") {
                assert!(pdf.starts_with(b"%PDF"));
                println!("{} bytes in {:?}", pdf.len(), start.elapsed());
                return;
            }
            assert!(start.elapsed() < Duration::from_secs(60), "no PDF after a minute, {} bytes", pdf.len());
            std::thread::sleep(Duration::from_millis(200));
        }
    }

    #[test]
    fn a_printer_is_named_after_its_offset() {
        // Offsets of 4, 5 and 6 characters, then the names
        let names = [4u16, 5, 7, 0].into_iter().chain("\0P1\0x\0".encode_utf16()).flat_map(u16::to_le_bytes);
        let name = device(&names.collect::<Vec<_>>()).unwrap();
        assert_eq!(String::from_utf16_lossy(&name), "P1\0");
        assert!(device(&[0, 0]).is_err());
    }
}
