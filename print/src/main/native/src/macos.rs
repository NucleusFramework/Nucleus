//! PDFKit's print operation in AppKit's own dialog, a sheet of the parent window: the preview,
//! page ranges, paper and scale all come with it.

use std::path::Path;
use std::sync::mpsc::{self, Sender};

use dispatch2::DispatchQueue;
use objc2::rc::Retained;
use objc2::runtime::{AnyObject, Bool};
use objc2::{define_class, msg_send, sel, AnyThread, DefinedClass, MainThreadMarker};
use objc2_app_kit::{
    NSApplication, NSPrintCancelJob, NSPrintInfo, NSPrintOperation, NSPrintPanelOptions, NSWindow,
};
use objc2_foundation::{NSObject, NSObjectProtocol, NSString, NSURL};
use objc2_pdf_kit::{PDFDocument, PDFPrintScalingMode};

use crate::{Error, Parent, Result, Sheet};

pub(crate) struct Job;

pub(crate) fn is_available() -> bool {
    true
}

pub(crate) fn show_dialog(_title: &str, _parent: &Parent) -> Result<Option<(Job, Sheet)>> {
    Err(Error::Unsupported("macOS prints a finished PDF".to_owned()))
}

pub(crate) fn send(_job: Job, _path: &Path) -> Result<()> {
    Err(Error::Unsupported("macOS prints a finished PDF".to_owned()))
}

/// Waits for the dialog to end, and for the pages to be handed to the print system. Not for the
/// main thread, which draws both.
pub(crate) fn print_pdf(title: String, path: String, window: i64, scaling: i32) -> Result<bool> {
    if MainThreadMarker::new().is_some() {
        return Err(Error::Platform("the main thread cannot wait for the print dialog".to_owned()));
    }
    let (sender, receiver) = mpsc::channel();
    DispatchQueue::main().exec_async(move || {
        // SAFETY: blocks submitted to the main queue run on the main thread.
        let mtm = unsafe { MainThreadMarker::new_unchecked() };
        if let Err(error) = start(mtm, &title, &path, window, scaling, sender.clone()) {
            let _ = sender.send(Err(error));
        }
    });
    receiver.recv().map_err(|_| Error::Platform("the print dialog ended without an answer".to_owned()))?
}

fn start(
    mtm: MainThreadMarker,
    title: &str,
    path: &str,
    window: i64,
    scaling: i32,
    done: Sender<Result<bool>>,
) -> Result<()> {
    let operation = operation(mtm, title, path, scaling)?;
    match resolve_window(mtm, window)? {
        Some(window) => {
            let delegate = Delegate::new(done);
            // SAFETY: the selector is the delegate's, with the signature AppKit documents. AppKit does
            // not retain the delegate: the reference given up here is taken back when it is called.
            unsafe {
                operation.runOperationModalForWindow_delegate_didRunSelector_contextInfo(
                    &window,
                    Some(&*(Retained::into_raw(delegate) as *const AnyObject)),
                    Some(sel!(printOperationDidRun:success:contextInfo:)),
                    std::ptr::null_mut(),
                )
            };
        }
        None => {
            let success = operation.runOperation();
            let _ = done.send(outcome(&operation, success));
        }
    }
    Ok(())
}

fn operation(mtm: MainThreadMarker, title: &str, path: &str, scaling: i32) -> Result<Retained<NSPrintOperation>> {
    let url = NSURL::fileURLWithPath(&NSString::from_str(path));
    let document = unsafe { PDFDocument::initWithURL(PDFDocument::alloc(), &url) }
        .ok_or_else(|| Error::Platform("PDFKit cannot read the document".to_owned()))?;

    // The user's last choices, without the margins of a text: the pages have their own
    let info = NSPrintInfo::sharedPrintInfo();
    let info: Retained<NSPrintInfo> = unsafe { msg_send![&*info, copy] };
    info.setTopMargin(0.0);
    info.setBottomMargin(0.0);
    info.setLeftMargin(0.0);
    info.setRightMargin(0.0);
    let scaling = match scaling {
        0 => PDFPrintScalingMode::PageScaleDownToFit,
        1 => PDFPrintScalingMode::PageScaleToFit,
        _ => PDFPrintScalingMode::PageScaleNone,
    };
    let operation =
        unsafe { document.printOperationForPrintInfo_scalingMode_autoRotate(Some(&info), scaling, true, mtm) }
            .ok_or_else(|| Error::Platform("PDFKit cannot print the document".to_owned()))?;
    operation.setJobTitle(Some(&NSString::from_str(title)));
    let panel = operation.printPanel();
    panel.setOptions(
        panel.options()
            | NSPrintPanelOptions::ShowsCopies
            | NSPrintPanelOptions::ShowsPageRange
            | NSPrintPanelOptions::ShowsPaperSize
            | NSPrintPanelOptions::ShowsOrientation
            | NSPrintPanelOptions::ShowsPreview,
    );
    Ok(operation)
}

/// AppKit tells a refusal and a failure alike; the job says which.
fn outcome(operation: &NSPrintOperation, success: bool) -> Result<bool> {
    if success {
        return Ok(true);
    }
    let disposition = operation.printInfo().jobDisposition();
    // SAFETY: a constant string of AppKit.
    if *disposition == *unsafe { NSPrintCancelJob } {
        Ok(false)
    } else {
        Err(Error::Platform("the document could not be printed".to_owned()))
    }
}

fn resolve_window(mtm: MainThreadMarker, handle: i64) -> Result<Option<Retained<NSWindow>>> {
    if handle != 0 {
        // SAFETY: the caller hands over a live `NSWindow*` (Tao's `nsWindowHandle`).
        return unsafe { Retained::retain(handle as *mut NSWindow) }.map(Some).ok_or(Error::NoWindow);
    }
    let application = NSApplication::sharedApplication(mtm);
    Ok(application.keyWindow().or_else(|| application.mainWindow()))
}

struct Ivars {
    done: Sender<Result<bool>>,
}

define_class!(
    // SAFETY: NSObject has no subclassing requirements, and Delegate does not implement Drop.
    #[unsafe(super(NSObject))]
    #[name = "NucleusPrintDelegate"]
    #[ivars = Ivars]
    struct Delegate;

    unsafe impl NSObjectProtocol for Delegate {}

    impl Delegate {
        #[unsafe(method(printOperationDidRun:success:contextInfo:))]
        fn did_run(&self, operation: &NSPrintOperation, success: Bool, _context: *mut std::ffi::c_void) {
            let _ = self.ivars().done.send(outcome(operation, success.as_bool()));
            // SAFETY: balances the reference `start` gave up. Autoreleased: this method still runs on it.
            let _ = unsafe { Retained::from_raw(self as *const Self as *mut Self) }.map(Retained::autorelease_ptr);
        }
    }
);

impl Delegate {
    fn new(done: Sender<Result<bool>>) -> Retained<Self> {
        let this = Self::alloc().set_ivars(Ivars { done });
        // SAFETY: NSObject's init has this signature.
        unsafe { msg_send![super(this), init] }
    }
}
