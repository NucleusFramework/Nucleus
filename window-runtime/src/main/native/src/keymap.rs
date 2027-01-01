// Maps Tao W3C-style `KeyCode` to AWT's `java.awt.event.KeyEvent.VK_*` integer
// codes plus `KEY_LOCATION_*`. Compose Multiplatform's `Key` constructor
// (cf. `compose-multiplatform-core/.../input/key/Key.desktop.kt`) wraps the
// AWT VK code 1:1, so producing AWT-shaped values here lets the Kotlin side
// build a `Key(nativeKeyCode, nativeKeyLocation)` that matches Compose Desktop
// exactly.

use std::collections::HashMap;

use tao::keyboard::{Key, KeyCode};

// AWT KEY_LOCATION_*
pub const LOC_STANDARD: i32 = 1;
pub const LOC_LEFT: i32 = 2;
pub const LOC_RIGHT: i32 = 3;
pub const LOC_NUMPAD: i32 = 4;

// AWT VK_F13..VK_F24 are in the high range (extended virtual keys).
const VK_F13: i32 = 0xF000;
const VK_F14: i32 = 0xF001;
const VK_F15: i32 = 0xF002;
const VK_F16: i32 = 0xF003;
const VK_F17: i32 = 0xF004;
const VK_F18: i32 = 0xF005;
const VK_F19: i32 = 0xF006;
const VK_F20: i32 = 0xF007;
const VK_F21: i32 = 0xF008;
const VK_F22: i32 = 0xF009;
const VK_F23: i32 = 0xF00A;
const VK_F24: i32 = 0xF00B;

// Keypad navigation codes. Home/End/PageUp/PageDown/Insert/Delete are the same
// VK on every AWT toolkit; the arrows and the keypad "5" (Begin) are not.
const VK_CLEAR: i32 = 0x0C;
const VK_PAGE_UP: i32 = 0x21;
const VK_PAGE_DOWN: i32 = 0x22;
const VK_END: i32 = 0x23;
const VK_HOME: i32 = 0x24;
const VK_LEFT: i32 = 0x25;
const VK_UP: i32 = 0x26;
const VK_RIGHT: i32 = 0x27;
const VK_DOWN: i32 = 0x28;
const VK_DELETE: i32 = 0x7F;
const VK_INSERT: i32 = 0x9B;
const VK_KP_UP: i32 = 0xE0;
const VK_KP_DOWN: i32 = 0xE1;
const VK_KP_LEFT: i32 = 0xE2;
const VK_KP_RIGHT: i32 = 0xE3;
const VK_BEGIN: i32 = 0xFF58;

/// Which keypad-navigation codes to produce. AWT disagrees with
/// itself across platforms for the keypad arrows and the keypad 5 with Num Lock
/// off, and Compose Desktop inherits whatever the host toolkit delivers:
///
/// - XToolkit (`sun.awt.X11.XKeysym`): `XK_KP_Up` → `VK_KP_UP`, `XK_KP_Begin` →
///   `VK_BEGIN`.
/// - Windows (`awt_Component.cpp`): the keypad arrows are the plain `VK_UP`… with
///   `KEY_LOCATION_NUMPAD`, keypad 5 is `VK_CLEAR`. macOS has no Num Lock; its
///   keypad Clear key is `VK_CLEAR` too.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum KeypadNavCodes {
    X11,
    Win32,
    /// Use the same key identity as the dedicated navigation keys.
    Standard,
}

/// The flavor matching what Compose Desktop on a JVM gets on this OS.
pub const HOST_KEYPAD_NAV_CODES: KeypadNavCodes =
    if cfg!(any(target_os = "windows", target_os = "macos")) {
        KeypadNavCodes::Win32
    } else {
        KeypadNavCodes::X11
    };

pub fn keypad_nav_codes(setting: Option<&str>) -> KeypadNavCodes {
    match setting {
        Some("standard") => KeypadNavCodes::Standard,
        _ => HOST_KEYPAD_NAV_CODES,
    }
}

/// Maps a key event to `(vk_code, key_location)`, honoring Num Lock on the
/// keypad: with Num Lock off the keypad digit keys produce navigation keys
/// (`logical_key` is `Home`, `PageUp`, `ArrowUp`, `Clear`…), and AWT reports
/// those as the navigation VK at `KEY_LOCATION_NUMPAD` rather than as
/// `VK_NUMPAD7`. With Num Lock on (`logical_key` is a digit) this is [`map`].
///
/// Letters follow the active layout, as in AWT: shortcuts are written for the
/// letter printed on the key, so Ctrl+A on AZERTY is the key a QWERTY keyboard
/// has at Q. `unmodified` is tao's `key_without_modifiers`: with Ctrl held
/// `logical` may be a control character, and it must name a release like its press.
pub fn map_event(
    physical: KeyCode,
    logical: &Key<'_>,
    unmodified: &Key<'_>,
    flavor: KeypadNavCodes,
) -> (i32, i32) {
    if is_keypad_digit_key(physical) {
        if let Some(vk) = keypad_navigation_vk(logical, flavor) {
            let location = match flavor {
                KeypadNavCodes::Standard => LOC_STANDARD,
                _ => LOC_NUMPAD,
            };
            return (vk, location);
        }
    }
    let (vk, location) = map(physical);
    if location != LOC_STANDARD {
        return (vk, location);
    }
    (layout_letter_vk(vk, unmodified).unwrap_or(vk), location)
}

/// The VK and location each held key was pressed with. The layout can change while
/// a key is down, and its release has to name the key its press named.
#[derive(Default)]
pub struct HeldKeys(HashMap<KeyCode, (i32, i32)>);

impl HeldKeys {
    /// `mapped` (from [`map_event`]) for a new press, the press's own for its
    /// repeats and its release. A release whose press went elsewhere keeps `mapped`.
    pub fn press(&mut self, physical: KeyCode, repeat: bool, mapped: (i32, i32)) -> (i32, i32) {
        if !repeat {
            self.0.insert(physical, mapped);
            return mapped;
        }
        *self.0.entry(physical).or_insert(mapped)
    }

    pub fn release(&mut self, physical: KeyCode, mapped: (i32, i32)) -> (i32, i32) {
        self.0.remove(&physical).unwrap_or(mapped)
    }
}

/// The VK of the letter `unmodified` puts on a key whose position is `vk`, or of
/// the punctuation that took a letter's place. `None` keeps the position: digits
/// and other punctuation keep their name whatever is printed on them, and so do
/// non-Latin layouts, where Ctrl+C has to stay on the C key.
fn layout_letter_vk(vk: i32, unmodified: &Key<'_>) -> Option<i32> {
    const LETTERS: std::ops::RangeInclusive<i32> = 65..=90;
    // Where a layout may put a letter: the letters, and the punctuation around them.
    let beside_letters = matches!(vk, 44 | 45 | 46 | 47 | 59 | 61 | 91 | 92 | 93 | 222);
    if !LETTERS.contains(&vk) && !beside_letters {
        return None;
    }
    let Key::Character(text) = unmodified else {
        return None;
    };
    let mut chars = text.chars();
    let (Some(c), None) = (chars.next(), chars.next()) else {
        return None;
    };
    if c.is_ascii_alphabetic() {
        return Some(c.to_ascii_uppercase() as i32);
    }
    if !LETTERS.contains(&vk) {
        return None;
    }
    Some(match c {
        ',' => 44,
        '-' => 45,
        '.' => 46,
        '/' => 47,
        ';' => 59,
        '=' => 61,
        '\'' => 222,
        _ => return None,
    })
}

/// The physical keypad keys that double as navigation keys when Num Lock is
/// off: 0..9 and the decimal point (Insert / End / Down / … / Delete).
fn is_keypad_digit_key(code: KeyCode) -> bool {
    use KeyCode::*;
    matches!(
        code,
        Numpad0
            | Numpad1
            | Numpad2
            | Numpad3
            | Numpad4
            | Numpad5
            | Numpad6
            | Numpad7
            | Numpad8
            | Numpad9
            | NumpadDecimal
    )
}

fn keypad_navigation_vk(logical: &Key<'_>, flavor: KeypadNavCodes) -> Option<i32> {
    use KeypadNavCodes::{Standard, Win32, X11};
    Some(match (logical, flavor) {
        (Key::Home, _) => VK_HOME,
        (Key::End, _) => VK_END,
        (Key::PageUp, _) => VK_PAGE_UP,
        (Key::PageDown, _) => VK_PAGE_DOWN,
        (Key::Insert, _) => VK_INSERT,
        (Key::Delete, _) => VK_DELETE,
        (Key::ArrowUp, X11) => VK_KP_UP,
        (Key::ArrowDown, X11) => VK_KP_DOWN,
        (Key::ArrowLeft, X11) => VK_KP_LEFT,
        (Key::ArrowRight, X11) => VK_KP_RIGHT,
        (Key::ArrowUp, Win32 | Standard) => VK_UP,
        (Key::ArrowDown, Win32 | Standard) => VK_DOWN,
        (Key::ArrowLeft, Win32 | Standard) => VK_LEFT,
        (Key::ArrowRight, Win32 | Standard) => VK_RIGHT,
        // Tao reports both XK_KP_Begin (Linux) and VK_CLEAR (Windows) as Clear.
        (Key::Clear, X11) => VK_BEGIN,
        (Key::Clear, Win32 | Standard) => VK_CLEAR,
        _ => return None,
    })
}

/// Returns `(vk_code, key_location)` for the given Tao key code, or
/// `(0, LOC_STANDARD)` for unmapped keys (Compose treats VK 0 as `Key.Unknown`).
/// Positional only: use [`map_event`] for key events so Num Lock is honored.
pub fn map(code: KeyCode) -> (i32, i32) {
    use KeyCode::*;
    match code {
        // Letters (VK_A..VK_Z = 65..90)
        KeyA => (65, LOC_STANDARD),
        KeyB => (66, LOC_STANDARD),
        KeyC => (67, LOC_STANDARD),
        KeyD => (68, LOC_STANDARD),
        KeyE => (69, LOC_STANDARD),
        KeyF => (70, LOC_STANDARD),
        KeyG => (71, LOC_STANDARD),
        KeyH => (72, LOC_STANDARD),
        KeyI => (73, LOC_STANDARD),
        KeyJ => (74, LOC_STANDARD),
        KeyK => (75, LOC_STANDARD),
        KeyL => (76, LOC_STANDARD),
        KeyM => (77, LOC_STANDARD),
        KeyN => (78, LOC_STANDARD),
        KeyO => (79, LOC_STANDARD),
        KeyP => (80, LOC_STANDARD),
        KeyQ => (81, LOC_STANDARD),
        KeyR => (82, LOC_STANDARD),
        KeyS => (83, LOC_STANDARD),
        KeyT => (84, LOC_STANDARD),
        KeyU => (85, LOC_STANDARD),
        KeyV => (86, LOC_STANDARD),
        KeyW => (87, LOC_STANDARD),
        KeyX => (88, LOC_STANDARD),
        KeyY => (89, LOC_STANDARD),
        KeyZ => (90, LOC_STANDARD),

        // Digits (VK_0..VK_9 = 48..57)
        Digit0 => (48, LOC_STANDARD),
        Digit1 => (49, LOC_STANDARD),
        Digit2 => (50, LOC_STANDARD),
        Digit3 => (51, LOC_STANDARD),
        Digit4 => (52, LOC_STANDARD),
        Digit5 => (53, LOC_STANDARD),
        Digit6 => (54, LOC_STANDARD),
        Digit7 => (55, LOC_STANDARD),
        Digit8 => (56, LOC_STANDARD),
        Digit9 => (57, LOC_STANDARD),

        // Punctuation
        Backquote => (192, LOC_STANDARD),     // VK_BACK_QUOTE
        Minus => (45, LOC_STANDARD),          // VK_MINUS
        Equal => (61, LOC_STANDARD),          // VK_EQUALS
        BracketLeft => (91, LOC_STANDARD),    // VK_OPEN_BRACKET
        BracketRight => (93, LOC_STANDARD),   // VK_CLOSE_BRACKET
        Backslash => (92, LOC_STANDARD),      // VK_BACK_SLASH
        Semicolon => (59, LOC_STANDARD),      // VK_SEMICOLON
        Quote => (222, LOC_STANDARD),         // VK_QUOTE
        Comma => (44, LOC_STANDARD),          // VK_COMMA
        Period => (46, LOC_STANDARD),         // VK_PERIOD
        Slash => (47, LOC_STANDARD),          // VK_SLASH
        IntlBackslash => (92, LOC_STANDARD),
        Plus => (521, LOC_STANDARD),          // VK_PLUS

        // Whitespace / editing
        Enter => (10, LOC_STANDARD),
        Tab => (9, LOC_STANDARD),
        Space => (32, LOC_STANDARD),
        Backspace => (8, LOC_STANDARD),
        Delete => (127, LOC_STANDARD),
        Escape => (27, LOC_STANDARD),

        // Modifiers (have left/right variants)
        ShiftLeft => (16, LOC_LEFT),          // VK_SHIFT
        ShiftRight => (16, LOC_RIGHT),
        ControlLeft => (17, LOC_LEFT),        // VK_CONTROL
        ControlRight => (17, LOC_RIGHT),
        AltLeft => (18, LOC_LEFT),            // VK_ALT
        AltRight => (18, LOC_RIGHT),
        SuperLeft => (157, LOC_LEFT),         // VK_META
        SuperRight => (157, LOC_RIGHT),
        CapsLock => (20, LOC_STANDARD),

        // Navigation
        ArrowUp => (38, LOC_STANDARD),
        ArrowDown => (40, LOC_STANDARD),
        ArrowLeft => (37, LOC_STANDARD),
        ArrowRight => (39, LOC_STANDARD),
        Home => (36, LOC_STANDARD),
        End => (35, LOC_STANDARD),
        PageUp => (33, LOC_STANDARD),
        PageDown => (34, LOC_STANDARD),
        Insert => (155, LOC_STANDARD),

        // Function row (VK_F1..VK_F12 = 112..123)
        F1 => (112, LOC_STANDARD),
        F2 => (113, LOC_STANDARD),
        F3 => (114, LOC_STANDARD),
        F4 => (115, LOC_STANDARD),
        F5 => (116, LOC_STANDARD),
        F6 => (117, LOC_STANDARD),
        F7 => (118, LOC_STANDARD),
        F8 => (119, LOC_STANDARD),
        F9 => (120, LOC_STANDARD),
        F10 => (121, LOC_STANDARD),
        F11 => (122, LOC_STANDARD),
        F12 => (123, LOC_STANDARD),
        F13 => (VK_F13, LOC_STANDARD),
        F14 => (VK_F14, LOC_STANDARD),
        F15 => (VK_F15, LOC_STANDARD),
        F16 => (VK_F16, LOC_STANDARD),
        F17 => (VK_F17, LOC_STANDARD),
        F18 => (VK_F18, LOC_STANDARD),
        F19 => (VK_F19, LOC_STANDARD),
        F20 => (VK_F20, LOC_STANDARD),
        F21 => (VK_F21, LOC_STANDARD),
        F22 => (VK_F22, LOC_STANDARD),
        F23 => (VK_F23, LOC_STANDARD),
        F24 => (VK_F24, LOC_STANDARD),

        // Numpad (VK_NUMPAD0..VK_NUMPAD9 = 96..105)
        Numpad0 => (96, LOC_NUMPAD),
        Numpad1 => (97, LOC_NUMPAD),
        Numpad2 => (98, LOC_NUMPAD),
        Numpad3 => (99, LOC_NUMPAD),
        Numpad4 => (100, LOC_NUMPAD),
        Numpad5 => (101, LOC_NUMPAD),
        Numpad6 => (102, LOC_NUMPAD),
        Numpad7 => (103, LOC_NUMPAD),
        Numpad8 => (104, LOC_NUMPAD),
        Numpad9 => (105, LOC_NUMPAD),
        NumpadMultiply | NumpadStar => (106, LOC_NUMPAD), // VK_MULTIPLY
        NumpadAdd => (107, LOC_NUMPAD),                   // VK_ADD
        NumpadComma => (108, LOC_NUMPAD),                 // VK_SEPARATOR
        NumpadSubtract => (109, LOC_NUMPAD),              // VK_SUBTRACT
        NumpadDecimal => (110, LOC_NUMPAD),               // VK_DECIMAL
        NumpadDivide => (111, LOC_NUMPAD),                // VK_DIVIDE
        NumpadEnter => (10, LOC_NUMPAD),                  // VK_ENTER (numpad)
        NumpadEqual => (61, LOC_NUMPAD),                  // VK_EQUALS (numpad)
        NumLock => (144, LOC_NUMPAD),                     // VK_NUM_LOCK

        // Misc
        ContextMenu => (525, LOC_STANDARD),    // VK_CONTEXT_MENU
        PrintScreen => (154, LOC_STANDARD),    // VK_PRINTSCREEN
        ScrollLock => (145, LOC_STANDARD),     // VK_SCROLL_LOCK
        Pause => (19, LOC_STANDARD),           // VK_PAUSE
        Help => (156, LOC_STANDARD),           // VK_HELP

        _ => (0, LOC_STANDARD),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tao::keyboard::NativeKeyCode;

    fn ch(s: &'static str) -> Key<'static> {
        Key::Character(s)
    }

    #[test]
    fn num_lock_on_keypad_digits_stay_digits() {
        for flavor in [KeypadNavCodes::X11, KeypadNavCodes::Win32, KeypadNavCodes::Standard] {
            assert_eq!(map_event(KeyCode::Numpad7, &ch("7"), &ch("7"), flavor), (103, LOC_NUMPAD));
            assert_eq!(map_event(KeyCode::Numpad9, &ch("9"), &ch("9"), flavor), (105, LOC_NUMPAD));
            assert_eq!(map_event(KeyCode::Numpad5, &ch("5"), &ch("5"), flavor), (101, LOC_NUMPAD));
            assert_eq!(map_event(KeyCode::Numpad0, &ch("0"), &ch("0"), flavor), (96, LOC_NUMPAD));
            assert_eq!(map_event(KeyCode::NumpadDecimal, &ch("."), &ch("."), flavor), (110, LOC_NUMPAD));
            // Locales whose keypad decimal produces a comma.
            assert_eq!(map_event(KeyCode::NumpadDecimal, &ch(","), &ch(","), flavor), (110, LOC_NUMPAD));
        }
    }

    #[test]
    fn num_lock_off_keypad_produces_navigation_at_numpad_location() {
        for flavor in [KeypadNavCodes::X11, KeypadNavCodes::Win32] {
            assert_eq!(map_event(KeyCode::Numpad7, &Key::Home, &Key::Home, flavor), (VK_HOME, LOC_NUMPAD));
            assert_eq!(map_event(KeyCode::Numpad1, &Key::End, &Key::End, flavor), (VK_END, LOC_NUMPAD));
            assert_eq!(map_event(KeyCode::Numpad9, &Key::PageUp, &Key::PageUp, flavor), (VK_PAGE_UP, LOC_NUMPAD));
            assert_eq!(map_event(KeyCode::Numpad3, &Key::PageDown, &Key::PageDown, flavor), (VK_PAGE_DOWN, LOC_NUMPAD));
            assert_eq!(map_event(KeyCode::Numpad0, &Key::Insert, &Key::Insert, flavor), (VK_INSERT, LOC_NUMPAD));
            assert_eq!(map_event(KeyCode::NumpadDecimal, &Key::Delete, &Key::Delete, flavor), (VK_DELETE, LOC_NUMPAD));
        }
    }

    #[test]
    fn x11_flavor_uses_kp_arrows_and_begin() {
        let f = KeypadNavCodes::X11;
        assert_eq!(map_event(KeyCode::Numpad8, &Key::ArrowUp, &Key::ArrowUp, f), (VK_KP_UP, LOC_NUMPAD));
        assert_eq!(map_event(KeyCode::Numpad2, &Key::ArrowDown, &Key::ArrowDown, f), (VK_KP_DOWN, LOC_NUMPAD));
        assert_eq!(map_event(KeyCode::Numpad4, &Key::ArrowLeft, &Key::ArrowLeft, f), (VK_KP_LEFT, LOC_NUMPAD));
        assert_eq!(map_event(KeyCode::Numpad6, &Key::ArrowRight, &Key::ArrowRight, f), (VK_KP_RIGHT, LOC_NUMPAD));
        assert_eq!(map_event(KeyCode::Numpad5, &Key::Clear, &Key::Clear, f), (VK_BEGIN, LOC_NUMPAD));
    }

    #[test]
    fn win32_flavor_uses_plain_arrows_and_clear() {
        let f = KeypadNavCodes::Win32;
        assert_eq!(map_event(KeyCode::Numpad8, &Key::ArrowUp, &Key::ArrowUp, f), (VK_UP, LOC_NUMPAD));
        assert_eq!(map_event(KeyCode::Numpad2, &Key::ArrowDown, &Key::ArrowDown, f), (VK_DOWN, LOC_NUMPAD));
        assert_eq!(map_event(KeyCode::Numpad4, &Key::ArrowLeft, &Key::ArrowLeft, f), (VK_LEFT, LOC_NUMPAD));
        assert_eq!(map_event(KeyCode::Numpad6, &Key::ArrowRight, &Key::ArrowRight, f), (VK_RIGHT, LOC_NUMPAD));
        assert_eq!(map_event(KeyCode::Numpad5, &Key::Clear, &Key::Clear, f), (VK_CLEAR, LOC_NUMPAD));
    }

    #[test]
    fn host_flavor_matches_awt_on_this_os() {
        let expected = if cfg!(any(target_os = "windows", target_os = "macos")) {
            KeypadNavCodes::Win32
        } else {
            KeypadNavCodes::X11
        };
        assert_eq!(HOST_KEYPAD_NAV_CODES, expected);
    }

    #[test]
    fn standard_keypad_navigation_is_opt_in() {
        assert_eq!(keypad_nav_codes(None), HOST_KEYPAD_NAV_CODES);
        assert_eq!(keypad_nav_codes(Some("unknown")), HOST_KEYPAD_NAV_CODES);
        let mode = keypad_nav_codes(Some("standard"));
        for (physical, logical, vk) in [
            (KeyCode::Numpad0, Key::Insert, VK_INSERT),
            (KeyCode::Numpad1, Key::End, VK_END),
            (KeyCode::Numpad2, Key::ArrowDown, VK_DOWN),
            (KeyCode::Numpad3, Key::PageDown, VK_PAGE_DOWN),
            (KeyCode::Numpad4, Key::ArrowLeft, VK_LEFT),
            (KeyCode::Numpad5, Key::Clear, VK_CLEAR),
            (KeyCode::Numpad6, Key::ArrowRight, VK_RIGHT),
            (KeyCode::Numpad7, Key::Home, VK_HOME),
            (KeyCode::Numpad8, Key::ArrowUp, VK_UP),
            (KeyCode::Numpad9, Key::PageUp, VK_PAGE_UP),
            (KeyCode::NumpadDecimal, Key::Delete, VK_DELETE),
        ] {
            assert_eq!(
                map_event(physical, &logical, &logical, mode),
                (vk, LOC_STANDARD),
                "{physical:?}"
            );
        }
    }

    #[test]
    fn standard_keypad_navigation_survives_num_lock_change_until_release() {
        let mode = KeypadNavCodes::Standard;
        let key = KeyCode::Numpad8;
        let up = map_event(key, &Key::ArrowUp, &Key::ArrowUp, mode);
        let digit = map_event(key, &ch("8"), &ch("8"), mode);
        let mut held = HeldKeys::default();
        assert_eq!(held.press(key, false, up), (VK_UP, LOC_STANDARD));
        assert_eq!(held.press(key, true, digit), up);
        assert_eq!(held.release(key, digit), up);
        assert_eq!(held.press(key, false, digit), (104, LOC_NUMPAD));
    }

    #[test]
    fn dedicated_navigation_keys_keep_standard_location() {
        let f = HOST_KEYPAD_NAV_CODES;
        assert_eq!(map_event(KeyCode::Home, &Key::Home, &Key::Home, f), (VK_HOME, LOC_STANDARD));
        assert_eq!(map_event(KeyCode::PageUp, &Key::PageUp, &Key::PageUp, f), (VK_PAGE_UP, LOC_STANDARD));
        assert_eq!(map_event(KeyCode::ArrowUp, &Key::ArrowUp, &Key::ArrowUp, f), (VK_UP, LOC_STANDARD));
        assert_eq!(map_event(KeyCode::Delete, &Key::Delete, &Key::Delete, f), (VK_DELETE, LOC_STANDARD));
    }

    #[test]
    fn other_keypad_keys_are_positional() {
        for f in [HOST_KEYPAD_NAV_CODES, KeypadNavCodes::Standard] {
            assert_eq!(map_event(KeyCode::NumpadEnter, &Key::Enter, &Key::Enter, f), (10, LOC_NUMPAD));
            assert_eq!(map_event(KeyCode::NumpadAdd, &ch("+"), &ch("+"), f), (107, LOC_NUMPAD));
            assert_eq!(map_event(KeyCode::NumLock, &Key::NumLock, &Key::NumLock, f), (144, LOC_NUMPAD));
        }
    }

    /// A key on a layout, as tao reports it with Ctrl held: no usable logical key.
    fn on_layout(physical: KeyCode, printed: &'static str) -> i32 {
        map_event(physical, &Key::Unidentified(NativeKeyCode::Unidentified), &ch(printed), HOST_KEYPAD_NAV_CODES).0
    }

    #[test]
    fn letters_follow_the_layout() {
        // AZERTY
        assert_eq!(on_layout(KeyCode::KeyQ, "a"), 65);
        assert_eq!(on_layout(KeyCode::KeyA, "q"), 81);
        assert_eq!(on_layout(KeyCode::KeyW, "z"), 90);
        assert_eq!(on_layout(KeyCode::KeyZ, "w"), 87);
        assert_eq!(on_layout(KeyCode::Semicolon, "m"), 77);
        assert_eq!(on_layout(KeyCode::KeyM, ","), 44);
        // QWERTZ
        assert_eq!(on_layout(KeyCode::KeyY, "z"), 90);
        assert_eq!(on_layout(KeyCode::KeyZ, "y"), 89);
        // Dvorak
        assert_eq!(on_layout(KeyCode::KeyQ, "'"), 222);
        assert_eq!(on_layout(KeyCode::Comma, "w"), 87);
        // QWERTY, and Caps Lock
        assert_eq!(on_layout(KeyCode::KeyA, "a"), 65);
        assert_eq!(on_layout(KeyCode::KeyA, "A"), 65);
    }

    #[test]
    fn a_held_key_keeps_the_name_of_its_press() {
        let (q, a) = ((81, LOC_STANDARD), (65, LOC_STANDARD));
        let mut held = HeldKeys::default();
        // Pressed on QWERTY, then the layout becomes AZERTY.
        assert_eq!(held.press(KeyCode::KeyQ, false, q), q);
        assert_eq!(held.press(KeyCode::KeyQ, true, a), q);
        assert_eq!(held.release(KeyCode::KeyQ, a), q);
        // The next press follows the new layout, even after a lost release.
        assert_eq!(held.press(KeyCode::KeyQ, false, a), a);
        assert_eq!(held.press(KeyCode::KeyQ, false, q), q);
        assert_eq!(held.release(KeyCode::KeyQ, q), q);
        // Pressed in another window.
        assert_eq!(held.release(KeyCode::KeyQ, a), a);
    }

    #[test]
    fn non_latin_layouts_and_digits_stay_positional() {
        assert_eq!(on_layout(KeyCode::KeyC, "\u{441}"), 67); // Russian
        assert_eq!(on_layout(KeyCode::KeyT, "\u{5d0}"), 84); // Hebrew
        assert_eq!(on_layout(KeyCode::Digit1, "&"), 49); // AZERTY
        assert_eq!(on_layout(KeyCode::Semicolon, "\u{f6}"), 59); // QWERTZ
    }
}
