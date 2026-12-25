//! The XDG Print portal: `PreparePrint` shows the desktop's own dialog, `Print` hands the file
//! over with the token of its answer.
//!
//! Who does what, in the portals of GNOME, GTK and KDE: copies, sides, order and odd or even pages
//! are asked of the printer by the portal. Page ranges and scale are left to the app. When the user
//! prints to a file there is no printer to ask: the portal copies what it is given, so order and
//! parity are the app's too.

use std::collections::HashMap;
use std::fs::File;
use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};

use zbus::blocking::{fdo::DBusProxy, Connection, MessageIterator, Proxy};
use zbus::message::Type;
use zbus::zvariant::{Fd, OwnedObjectPath, OwnedValue, Value};
use zbus::MatchRule;

use crate::{Error, Parent, Parity, Result, Sheet};

const DESTINATION: &str = "org.freedesktop.portal.Desktop";
const PATH: &str = "/org/freedesktop/portal/desktop";
const PRINT: &str = "org.freedesktop.portal.Print";
const REQUEST: &str = "org.freedesktop.portal.Request";
const DBUS: &str = "org.freedesktop.DBus";
const POINTS_PER_MILLIMETER: f64 = 72.0 / 25.4;

static NEXT_TOKEN: AtomicU64 = AtomicU64::new(1);

type Options<'a> = HashMap<&'a str, Value<'a>>;
type Answer = HashMap<String, OwnedValue>;

/// A dialog that was accepted: what `Print` needs to go on without another one.
pub(crate) struct Job {
    title: String,
    parent: String,
    token: u32,
}

pub(crate) fn is_available() -> bool {
    Connection::session().map_err(platform).and_then(|connection| check_portal(&connection)).is_ok()
}

pub(crate) fn print_pdf(_title: String, _path: String, _window: i64, _scaling: i32) -> Result<bool> {
    Err(Error::Unsupported("the portal shows its dialog first".to_owned()))
}

pub(crate) fn show_dialog(title: &str, parent: &Parent) -> Result<Option<(Job, Sheet)>> {
    let portal = Portal::connect()?;
    let settings: Options = HashMap::from([("output-basename", Value::from(file_name(title)))]);
    let page_setup: Options = HashMap::new();
    let answer = portal.request("PreparePrint", |options| {
        portal.proxy()?.call("PreparePrint", &(&parent.portal, title, settings, page_setup, options)).map_err(platform)
    })?;
    let Some(answer) = answer else { return Ok(None) };
    let token = answer
        .get("token")
        .and_then(|value| u32::try_from(value).ok())
        .ok_or_else(|| Error::Platform("the print portal gave no token".to_owned()))?;
    let sheet = sheet(&vardict(&answer, "settings"), &vardict(&answer, "page-setup"));
    Ok(Some((Job { title: title.to_owned(), parent: parent.portal.clone(), token }, sheet)))
}

pub(crate) fn send(job: Job, path: &Path) -> Result<()> {
    let file = File::open(path)?;
    let portal = Portal::connect()?;
    let answer = portal.request("Print", |mut options| {
        options.insert("token", Value::from(job.token));
        portal.proxy()?.call("Print", &(&job.parent, &job.title, Fd::from(&file), options)).map_err(platform)
    })?;
    // Without a dialog there is nothing to give up
    answer.map(|_| ()).ok_or_else(|| Error::Platform("the print portal did not print".to_owned()))
}

// ---------------------------------------------------------------------------------------------
// Requests
// ---------------------------------------------------------------------------------------------

struct Portal {
    connection: Connection,
}

impl Portal {
    fn connect() -> Result<Self> {
        let connection = Connection::session()
            .map_err(|error| Error::Unsupported(format!("there is no session bus: {error}")))?;
        check_portal(&connection)?;
        Ok(Self { connection })
    }

    fn proxy(&self) -> Result<Proxy<'_>> {
        Proxy::new(&self.connection, DESTINATION, PATH, PRINT).map_err(platform)
    }

    /// Makes a `call` that the portal answers later, and waits as long as the user takes. `None`
    /// when they gave up.
    fn request(
        &self,
        name: &str,
        call: impl FnOnce(Options<'static>) -> Result<OwnedObjectPath>,
    ) -> Result<Option<Answer>> {
        // Listened to before the call, so that no answer is missed; and to the portal's end, which
        // would leave its dialogs without one.
        let bus = DBusProxy::new(&self.connection).map_err(platform)?;
        let answers = MatchRule::builder()
            .msg_type(Type::Signal)
            .sender(DESTINATION)
            .and_then(|rule| rule.interface(REQUEST))
            .and_then(|rule| rule.member("Response"))
            .map_err(platform)?
            .build();
        let ends = MatchRule::builder()
            .msg_type(Type::Signal)
            .sender(DBUS)
            .and_then(|rule| rule.interface(DBUS))
            .and_then(|rule| rule.member("NameOwnerChanged"))
            .and_then(|rule| rule.add_arg(DESTINATION))
            .map_err(platform)?
            .build();
        let messages = MessageIterator::from(&self.connection);
        bus.add_match_rule(answers).map_err(|error| platform(error.into()))?;
        bus.add_match_rule(ends).map_err(|error| platform(error.into()))?;

        let token = format!("nucleus_print_{}_{}", std::process::id(), NEXT_TOKEN.fetch_add(1, Ordering::Relaxed));
        let options: Options = HashMap::from([
            ("handle_token", Value::from(token)),
            ("modal", Value::from(true)),
            ("supported_output_file_formats", Value::from(vec!["pdf"])),
        ]);
        let request = call(options)?;
        for message in messages {
            let message = message.map_err(platform)?;
            let header = message.header();
            if message.message_type() != Type::Signal {
                continue;
            }
            match header.member().map(|member| member.as_str()) {
                Some("NameOwnerChanged") => {
                    return Err(Error::Platform(format!("the desktop portal ended during {name}")));
                }
                Some("Response") if header.path().map(|path| path.as_str()) == Some(request.as_str()) => {
                    let (code, answer): (u32, Answer) = message.body().deserialize().map_err(platform)?;
                    return match code {
                        0 => Ok(Some(answer)),
                        1 => Ok(None),
                        _ => Err(Error::Platform(format!("the desktop portal could not answer {name}"))),
                    };
                }
                _ => {}
            }
        }
        Err(Error::Platform("the session bus was closed".to_owned()))
    }
}

fn check_portal(connection: &Connection) -> Result<()> {
    Proxy::new(connection, DESTINATION, PATH, PRINT)
        .and_then(|proxy| proxy.get_property::<u32>("version"))
        .map(|_| ())
        .map_err(|error| Error::Unsupported(format!("this desktop has no print portal: {error}")))
}

fn platform(error: zbus::Error) -> Error {
    Error::Platform(format!("D-Bus: {error}"))
}

// ---------------------------------------------------------------------------------------------
// The answer
// ---------------------------------------------------------------------------------------------

fn vardict(answer: &Answer, key: &str) -> Answer {
    answer.get(key).and_then(|value| Answer::try_from(value.try_clone().ok()?).ok()).unwrap_or_default()
}

fn sheet(settings: &Answer, page_setup: &Answer) -> Sheet {
    let text = |key: &str| settings.get(key).and_then(|value| <&str>::try_from(value).ok()).unwrap_or_default();
    let length = |key: &str| {
        let millimeters = page_setup.get(key).and_then(|value| f64::try_from(value).ok()).unwrap_or_default();
        (millimeters > 0.0 && millimeters.is_finite()).then_some(millimeters * POINTS_PER_MILLIMETER)
    };
    // A dialog without paper would be a broken one: A4
    let (width, height) = length("Width").zip(length("Height")).unwrap_or((595.276, 841.89));
    let orientation = page_setup.get("Orientation").and_then(|value| <&str>::try_from(value).ok()).unwrap_or_default();
    let is_landscape = orientation.contains("landscape");
    let is_file = settings.contains_key("output-uri");
    Sheet {
        width: if is_landscape { height } else { width },
        height: if is_landscape { width } else { height },
        scale: text("scale").parse().ok().filter(|percent| *percent > 0.0).map_or(1.0, |percent: f64| percent / 100.0),
        // GTK says "true", KDE "yes"
        reversed: is_file && matches!(text("reverse"), "true" | "yes"),
        parity: match text("page-set") {
            "odd" if is_file => Parity::Odd,
            "even" if is_file => Parity::Even,
            _ => Parity::All,
        },
        ranges: if text("print-pages") == "ranges" { ranges(text("page-ranges")) } else { Vec::new() },
    }
}

/// `0-2,4,9-11`, from 0.
fn ranges(text: &str) -> Vec<(u32, u32)> {
    text.split(',')
        .filter_map(|range| {
            let (from, to) = range.split_once('-').unwrap_or((range, range));
            Some((from.trim().parse().ok()?, to.trim().parse().ok()?))
        })
        .collect()
}

/// `title` as a file could be named.
fn file_name(title: &str) -> String {
    title.chars().map(|c| if c == '/' || c.is_control() { ' ' } else { c }).collect::<String>().trim().to_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn dictionary(entries: &[(&str, Value<'static>)]) -> Answer {
        entries.iter().map(|(key, value)| ((*key).to_owned(), value.try_to_owned().unwrap())).collect()
    }

    #[test]
    fn a_printer_does_the_order_itself() {
        let settings = dictionary(&[
            ("print-pages", "ranges".into()),
            ("page-ranges", "0-2,4".into()),
            ("scale", "50".into()),
            ("reverse", "true".into()),
            ("page-set", "odd".into()),
        ]);
        let setup = dictionary(&[("Width", 210.0.into()), ("Height", 297.0.into()), ("Orientation", "landscape".into())]);
        let sheet = sheet(&settings, &setup);
        assert_eq!((sheet.width.round(), sheet.height.round()), (842.0, 595.0));
        assert_eq!((sheet.scale, sheet.reversed, sheet.parity), (0.5, false, Parity::All));
        assert_eq!(sheet.ranges, [(0, 2), (4, 4)]);
    }

    #[test]
    fn a_file_is_written_as_asked() {
        let settings = dictionary(&[
            ("print-pages", "all".into()),
            ("page-ranges", "1".into()),
            ("output-uri", "file:///tmp/a.pdf".into()),
            ("reverse", "yes".into()),
            ("page-set", "even".into()),
        ]);
        let sheet = sheet(&settings, &Answer::new());
        assert_eq!((sheet.width.round(), sheet.height.round()), (595.0, 842.0));
        assert_eq!((sheet.scale, sheet.reversed, sheet.parity), (1.0, true, Parity::Even));
        assert_eq!(sheet.ranges, []);
    }

    #[test]
    fn a_title_names_a_file() {
        assert_eq!(file_name("ברכות / ב\n"), "ברכות   ב");
    }
}
