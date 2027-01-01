// Takes GTK's own title bar off a maximized window on a phone (#1111).
//
// With system decorations GTK 3 draws its default title bar wherever the
// compositor leaves decorations to the client. Phoc (Phosh's compositor) does,
// and unlike KWin on Plasma Mobile (`server_decoration.rs`, #816) it has no way
// to say "no decorations". Phosh says it through the settings instead: while
// the phone is not docked it empties `button-layout` (`appmenu:`), as every
// window is maximized and closed from the shell's overview. What is left is a
// bar with nothing but a title.
//
// So on Phosh the bar goes when it has no window button *and* the window is
// maximized. Docked to a monitor, Phosh restores the buttons and windows float
// again: the bar comes back, live. Other desktops are left alone: a user who
// empties `button-layout` there still drags and unmaximizes with the bar.
//
// `gtk-decoration-layout` is GTK's reading of that setting (the Settings
// portal's inside a sandbox).

use gtk::prelude::*;

/// Follows the shell for `window`, a toplevel with system decorations.
pub(crate) fn watch(window: &gtk::Window) {
    // XWayland windows are decorated by the window manager: nothing to hide.
    if !window.display().type_().name().contains("Wayland") || !is_phosh() {
        return;
    }
    let Some(settings) = gtk::Settings::default() else {
        return;
    };
    apply(window, &settings);
    let weak = window.downgrade();
    let id = settings.connect_gtk_decoration_layout_notify(move |settings| {
        if let Some(window) = weak.upgrade() {
            apply(&window, settings);
        }
    });
    // The settings outlive every window.
    let id = std::cell::RefCell::new(Some(id));
    window.connect_destroy(move |_| {
        if let Some(id) = id.borrow_mut().take() {
            settings.disconnect(id);
        }
    });
}

fn apply(window: &gtk::Window, settings: &gtk::Settings) {
    let layout = settings.gtk_decoration_layout();
    let hide = !has_window_button(layout.as_deref().unwrap_or_default());
    if window.hides_titlebar_when_maximized() == hide {
        return;
    }
    window.set_hide_titlebar_when_maximized(hide);
    if window.is_maximized() {
        // GTK only reads the property on its next state change. Any write that
        // refreshes the title bar's buttons re-reads it; this one has no other
        // effect on Wayland.
        let deletable = window.is_deletable();
        window.set_deletable(!deletable);
        window.set_deletable(deletable);
        window.queue_resize();
    }
}

fn is_phosh() -> bool {
    std::env::var("XDG_CURRENT_DESKTOP").is_ok_and(|desktops| names_phosh(&desktops))
}

fn names_phosh(desktops: &str) -> bool {
    desktops
        .split(':')
        .any(|desktop| desktop.eq_ignore_ascii_case("phosh"))
}

fn has_window_button(layout: &str) -> bool {
    layout
        .split([':', ','])
        .any(|item| matches!(item.trim(), "close" | "minimize" | "maximize"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn phosh_is_one_of_the_desktop_names() {
        assert!(names_phosh("Phosh:GNOME"));
        assert!(!names_phosh("ubuntu:GNOME"));
        assert!(!names_phosh(""));
    }

    #[test]
    fn only_window_buttons_count() {
        assert!(!has_window_button("menu:"));
        assert!(!has_window_button("icon:menu"));
        assert!(!has_window_button(""));
        assert!(has_window_button("menu:close"));
        assert!(has_window_button("close,minimize,maximize:"));
    }
}
