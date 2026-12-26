// Process-wide state shared by the JNI surface and the Tao event loop.
//
// All globals live here so the rest of the crate can be split into modules
// without circular imports between `events`, `event_loop` and `window_jni`.

use std::collections::HashMap;
use std::sync::{Arc, Mutex};

use jni::objects::GlobalRef;
use jni::JavaVM;
use once_cell::sync::OnceCell;

use tao::event_loop::EventLoopProxy;
use tao::window::Window;

use crate::events::UserEvent;

pub(crate) static JAVA_VM: OnceCell<JavaVM> = OnceCell::new();

// Held in a Mutex (not OnceCell) so we can drop the GlobalRef after the Tao
// event loop exits — invokes DeleteGlobalRef and unpins the Kotlin callback.
pub(crate) static EVENT_CALLBACK: Mutex<Option<GlobalRef>> = Mutex::new(None);

pub(crate) static EVENT_LOOP_PROXY: Mutex<Option<EventLoopProxy<UserEvent>>> = Mutex::new(None);

/// Every live tao window by JVM handle. Held as `Arc` so a caller that calls
/// into tao can do it through [window_for] with the lock released: tao's
/// setters run native callbacks on the caller's stack (`windowDidResize:`, a
/// WndProc, a GTK signal) that may reach the JVM, and the JVM calls back into
/// this map (#1011).
pub(crate) static WINDOWS: Mutex<Option<HashMap<u64, Arc<Window>>>> = Mutex::new(None);

/// The window for [handle], for a call made without holding [WINDOWS].
pub(crate) fn window_for(handle: u64) -> Option<Arc<Window>> {
    WINDOWS.lock().ok()?.as_ref()?.get(&handle).cloned()
}

/// Runs [f] on the window for [handle], for a JNI call from any thread.
///
/// macOS: with [WINDOWS] released. tao answers most calls on the main thread
/// through a `dispatch_sync`, and the main thread takes [WINDOWS] to route
/// every event (`drawRect:` included): holding the lock across the hop
/// deadlocked both threads. Should this caller end up dropping the last
/// reference, tao's `Drop` closes the window on the main thread anyway.
///
/// Elsewhere: with [WINDOWS] held, so the event loop's removal always drops
/// the last reference on its own thread. tao's Linux `Drop` destroys the GTK
/// window on the dropping thread, and no call here hops threads.
pub(crate) fn with_window<R>(handle: u64, f: impl FnOnce(&Window) -> R) -> Option<R> {
    #[cfg(target_os = "macos")]
    {
        let window = window_for(handle)?;
        Some(f(&window))
    }
    #[cfg(not(target_os = "macos"))]
    {
        let guard = WINDOWS.lock().ok()?;
        let window = guard.as_ref()?.get(&handle)?;
        Some(f(window))
    }
}

/// Handles whose GTK toplevel was destroyed by GTK itself rather than through
/// `RequestClose` — a transient window taken down with its owner
/// (`gtk_window_set_destroy_with_parent`). The tao `Window` and its entry in
/// [WINDOWS] both survive that, so nothing else records it; showing such a
/// window re-realizes a disposed `GtkApplicationWindow`, and
/// `gtk_application_window_real_realize` then dereferences the menu sections
/// dispose has already cleared (SIGSEGV inside `g_menu_model_get_n_items`,
/// with no GTK warning first).
#[cfg(target_os = "linux")]
pub(crate) static GTK_DESTROYED: Mutex<Option<std::collections::HashSet<u64>>> = Mutex::new(None);

/// Records that GTK destroyed [handle]'s toplevel behind tao's back.
#[cfg(target_os = "linux")]
pub(crate) fn mark_gtk_destroyed(handle: u64) {
    if let Ok(mut guard) = GTK_DESTROYED.lock() {
        guard.get_or_insert_with(std::collections::HashSet::new).insert(handle);
    }
}

/// Whether GTK has destroyed [handle]'s toplevel — see [GTK_DESTROYED].
#[cfg(target_os = "linux")]
pub(crate) fn is_gtk_destroyed(handle: u64) -> bool {
    GTK_DESTROYED
        .lock()
        .ok()
        .and_then(|guard| guard.as_ref().map(|set| set.contains(&handle)))
        .unwrap_or(false)
}

/// Forgets [handle] once tao itself drops the window.
#[cfg(target_os = "linux")]
pub(crate) fn forget_gtk_destroyed(handle: u64) {
    if let Ok(mut guard) = GTK_DESTROYED.lock() {
        if let Some(set) = guard.as_mut() {
            set.remove(&handle);
        }
    }
}

// Tracked across `WindowEvent::ModifiersChanged`. AWT-style modifier state
// (which Compose `KeyEvent` consumes) carries Shift/Ctrl/Alt/Meta booleans on
// every event, so we need to remember the latest snapshot. Stored as already-
// packed AWT-equivalent bitmask matching `TaoModifierMask` on the JVM side.
pub(crate) static CURRENT_MODIFIERS: Mutex<i32> = Mutex::new(0);

pub(crate) fn set_event_loop_proxy(proxy: EventLoopProxy<UserEvent>) {
    if let Ok(mut guard) = EVENT_LOOP_PROXY.lock() {
        *guard = Some(proxy);
    }
}

pub(crate) fn clear_event_loop_proxy() {
    if let Ok(mut guard) = EVENT_LOOP_PROXY.lock() {
        guard.take();
    }
}

/// `false` when no event loop is running to receive [event].
pub(crate) fn send_user_event(event: UserEvent) -> bool {
    let Ok(guard) = EVENT_LOOP_PROXY.lock() else {
        return false;
    };
    let Some(proxy) = guard.as_ref() else { return false };
    proxy.send_event(event).is_ok()
}
