use jni::sys::jint;

/// Why a call failed, mirrored from `SecureStorageError` (code = ordinal + 1, `0` is success).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Error {
    Unsupported,
    Unavailable,
    AccessDenied,
    UserCanceled,
    Ambiguous,
    TooLarge,
    InvalidArgument,
    Corrupted,
    KeyChanged,
    Platform,
}

impl Error {
    pub(crate) fn code(self) -> jint {
        self as jint + 1
    }
}

/// A failed call: its kind and a message for humans.
#[derive(Debug)]
pub(crate) struct Failure {
    pub(crate) kind: Error,
    pub(crate) message: String,
}

impl Failure {
    pub(crate) fn new(kind: Error, message: impl Into<String>) -> Self {
        Failure { kind, message: message.into() }
    }
}
