use std::fmt;

pub(crate) type Result<T> = std::result::Result<T, Error>;

/// Failures reported back to Kotlin. The numeric codes are the `PrintError` ordinals plus one
/// (see `NativePrintBridge.kt`): keep both sides in sync.
#[derive(Debug)]
pub(crate) enum Error {
    Unsupported(String),
    NoWindow,
    NoPrinter,
    Io(std::io::Error),
    Platform(String),
}

impl Error {
    pub(crate) fn code(&self) -> i32 {
        match self {
            Error::Unsupported(_) => 1,
            Error::NoWindow => 2,
            Error::NoPrinter => 3,
            Error::Io(_) => 5,
            Error::Platform(_) => 6,
        }
    }
}

impl From<std::io::Error> for Error {
    fn from(value: std::io::Error) -> Self {
        Error::Io(value)
    }
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Error::Unsupported(message) | Error::Platform(message) => f.write_str(message),
            Error::NoWindow => f.write_str("no window to attach the print dialog to"),
            Error::NoPrinter => f.write_str("no printer is installed"),
            Error::Io(error) => write!(f, "I/O error: {error}"),
        }
    }
}
