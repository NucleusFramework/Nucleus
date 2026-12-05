//! The Secret portal (`org.freedesktop.portal.Secret`), as seen from inside a Flatpak.
//!
//! `RetrieveSecret` writes a secret that belongs to the app (the same bytes on every call,
//! kept by the desktop's keyring) into a file descriptor we pass, then answers on a Request
//! object. The Kotlin side derives its encryption key from it: this is how libsecret stores
//! secrets of sandboxed apps, and what Flathub expects instead of `--talk-name=org.freedesktop.secrets`.

use std::collections::HashMap;
use std::io::Read;
use std::os::fd::AsFd;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc;
use std::thread;
use std::time::Duration;

use zbus::blocking::{Connection, MessageIterator, Proxy};
use zbus::message::Type as MessageType;
use zbus::zvariant::{Fd, OwnedObjectPath, OwnedValue, Value};
use zbus::MatchRule;

use crate::{Error, Failure};

const DESTINATION: &str = "org.freedesktop.portal.Desktop";
const PATH: &str = "/org/freedesktop/portal/desktop";
const SECRET_INTERFACE: &str = "org.freedesktop.portal.Secret";
const REQUEST_INTERFACE: &str = "org.freedesktop.portal.Request";

static NEXT_TOKEN: AtomicU64 = AtomicU64::new(1);

/// What `RetrieveSecret` gave: the app's secret, and the `token` to pass to the next call when
/// the portal returned one.
pub(crate) struct PortalSecret {
    pub(crate) secret: Vec<u8>,
    pub(crate) token: Option<String>,
}

/// Asks for the app's secret. [timeout] bounds the wait for the Response: the backend may first
/// have to unlock the user's keyring, which can show a password prompt (Chromium waits without
/// any limit), so the caller gives it a generous one. [token] is the one a previous Response
/// returned, which the specification says to pass back.
pub(crate) fn retrieve_secret(timeout: Duration, token: Option<String>) -> Result<PortalSecret, Failure> {
    let connection = Connection::session().map_err(|e| unavailable(format!("session bus: {e}")))?;
    let unique = connection
        .unique_name()
        .ok_or_else(|| unavailable("the session bus gave no unique name"))?
        .to_string();
    let handle_token =
        format!("nucleus_secure_storage_{}_{}", std::process::id(), NEXT_TOKEN.fetch_add(1, Ordering::Relaxed));
    // The path the portal will use, known in advance so the Response cannot be missed.
    let request_path = format!(
        "{PATH}/request/{}/{handle_token}",
        unique.trim_start_matches(':').replace('.', "_")
    );
    let mut messages = responses(&connection, &request_path)?;

    let (mut reader, writer) = std::io::pipe().map_err(|e| platform(format!("pipe: {e}")))?;
    let proxy = Proxy::new(&connection, DESTINATION, PATH, SECRET_INTERFACE).map_err(platform)?;
    let mut options: HashMap<&str, Value> = HashMap::new();
    options.insert("handle_token", Value::from(handle_token.as_str()));
    if let Some(token) = token.as_deref() {
        options.insert("token", Value::from(token));
    }
    let call: zbus::Result<OwnedObjectPath> = proxy.call("RetrieveSecret", &(Fd::from(writer.as_fd()), options));
    // Our copy of the write end: the read below ends once the portal closed its own.
    drop(writer);
    drop(proxy);
    let handle = call.map_err(|error| match error {
        zbus::Error::MethodError(name, message, _) => unavailable(format!(
            "Secret portal: {name}{}",
            message.map(|m| format!(": {m}")).unwrap_or_default()
        )),
        other => platform(other),
    })?;
    if handle.as_str() != request_path {
        // What the Request specification asks of a portal that ignored handle_token (older than
        // 0.9): listen on the path it returned. A Response sent in between would be missed,
        // which the timeout below turns into an error rather than a hang.
        messages = responses(&connection, handle.as_str())?;
    }

    let (sender, receiver) = mpsc::channel();
    thread::Builder::new()
        .name("nucleus-secure-storage-portal".into())
        .spawn(move || {
            for message in messages {
                let Ok(message) = message else { break };
                if let Ok((code, results)) = message.body().deserialize::<(u32, HashMap<String, OwnedValue>)>() {
                    let token = results
                        .get("token")
                        .and_then(|value| value.downcast_ref::<&str>().ok().map(str::to_string));
                    let _ = sender.send((code, token));
                    break;
                }
            }
        })
        .map_err(|e| platform(format!("thread: {e}")))?;
    let (code, next_token) = receiver.recv_timeout(timeout).map_err(|_| {
        // Ends the reader thread, which is blocked on this connection.
        let _ = connection.close();
        unavailable(format!("the Secret portal did not answer within {} s", timeout.as_secs()))
    })?;
    match code {
        0 => {}
        1 => return Err(Failure::new(Error::UserCanceled, "the Secret portal request was cancelled")),
        _ => return Err(unavailable("the Secret portal could not provide a secret")),
    }

    let mut secret = Vec::new();
    reader.read_to_end(&mut secret).map_err(|e| platform(format!("read: {e}")))?;
    if secret.is_empty() {
        return Err(unavailable("the Secret portal returned an empty secret"));
    }
    Ok(PortalSecret { secret, token: next_token })
}

/// The `Response` signals of the Request object at [path].
fn responses(connection: &Connection, path: &str) -> Result<MessageIterator, Failure> {
    let rule = MatchRule::builder()
        .msg_type(MessageType::Signal)
        .interface(REQUEST_INTERFACE)
        .and_then(|b| b.member("Response"))
        .and_then(|b| b.path(path))
        .map(|b| b.build())
        .map_err(platform)?;
    MessageIterator::for_match_rule(rule, connection, Some(4)).map_err(platform)
}

fn unavailable(message: impl Into<String>) -> Failure {
    Failure::new(Error::Unavailable, message)
}

fn platform(error: impl std::fmt::Display) -> Failure {
    Failure::new(Error::Platform, error.to_string())
}
