// Copyright 2014-2021 The winit contributors
// Copyright 2021-2023 Tauri Programme within The Commons Conservancy
// SPDX-License-Identifier: Apache-2.0

use std::{
  collections::VecDeque,
  ffi::CStr,
  mem,
  sync::{
    atomic::{AtomicBool, Ordering},
    OnceLock,
  },
};

use objc2::{
  define_class, ffi,
  runtime::{AnyClass, AnyObject, Imp, Sel},
  sel, ClassType, MainThreadOnly,
};
use objc2_app_kit::{self as appkit, NSApplication, NSEvent, NSEventType, NSResponder};
use objc2_foundation::{NSObject, NSObjectProtocol};

use super::{app_state::AppState, event::EventWrapper, note_tablet_proximity, util, DEVICE_ID};
use crate::event::{DeviceEvent, ElementState, Event};

define_class!(
  #[unsafe(super(NSApplication, NSResponder, NSObject))]
  #[thread_kind = MainThreadOnly]
  #[name = "TaoApp"]
  pub(super) struct TaoApp;

  impl TaoApp {
    #[unsafe(method(sendEvent:))]
    fn send_event(&self, event: &NSEvent) {
      if unsafe { pre_send_event(self, event) } {
        let _: () = unsafe { msg_send![super(self), sendEvent: event] };
      }
    }

    // Nucleus: every system quit — Dock → Quit, the app menu's Quit item, an
    // AppleScript `quit`, logout / restart / shutdown — lands here. Like
    // Electron's `-[ElectronApplication terminate:]`, it only *asks* the app to
    // quit (each window's close request, see `TaoApplication.requestQuit`) and
    // returns, so the quit Apple event is answered "OK" and loginwindow waits for
    // the process to exit instead of aborting the logout at once. Once the event
    // loop is gone (the fatal-error dialog after it) the real terminate runs.
    #[unsafe(method(terminate:))]
    fn terminate(&self, sender: Option<&AnyObject>) {
      if unsafe { nucleus_tao_post_quit_requested() } {
        return;
      }
      let _: () = unsafe { msg_send![super(self), terminate: sender] };
    }
  }
);

extern "C" {
  // Nucleus: defined in the nucleus_tao crate (platform/macos/main_thread.rs).
  fn nucleus_tao_post_quit_requested() -> bool;
}

/// `sendEvent:` work shared by `TaoApp` and an adopted application. Returns
/// whether the event still goes through the application's own `sendEvent:`.
unsafe fn pre_send_event(app: &NSApplication, event: &NSEvent) -> bool {
  // Normally, holding Cmd + any key never sends us a `keyUp` event for that key.
  // Overriding `sendEvent:` like this fixes that. (https://stackoverflow.com/a/15294196)
  // Fun fact: Firefox still has this bug! (https://bugzilla.mozilla.org/show_bug.cgi?id=1299553)
  // For posterity, there are some undocumented event types
  // (https://github.com/servo/cocoa-rs/issues/155)
  // but that doesn't really matter here.
  let event_type = event.r#type();
  let modifier_flags = event.modifierFlags();
  if event_type == appkit::NSKeyUp
    && util::has_flag(modifier_flags, appkit::NSEventModifierFlags::Command)
  {
    if let Some(key_window) = app.keyWindow() {
      key_window.sendEvent(event);
    } else {
      log::debug!("skip sending CMD keyEvent - app has no keyWindow");
    }
    false
  } else {
    // PATCH(nucleus): AppKit sends tablet proximity to no particular view.
    note_tablet_proximity(event);
    maybe_dispatch_device_event(event);
    true
  }
}

// PATCH(nucleus) #1085: an application Tao did not create (AWT's
// `NSApplicationAWT`, running before Tao's loop) is no `TaoApp`, so its
// `sendEvent:` and `terminate:` miss TaoApp's overrides: Cmd key-ups, tablet
// proximity, device events, and the cancelable quit. `adopt_running_app` puts
// the same overrides on that application's class, each calling the class's
// original implementation where TaoApp calls `super`. The overrides stay on the
// class for the process (AWT keeps its application), but only act while a Tao
// loop runs in it ([ADOPTED_ACTIVE]); otherwise they are the class's own.
static ADOPTED_ACTIVE: AtomicBool = AtomicBool::new(false);
static ADOPTED_SEND_EVENT: OnceLock<Imp> = OnceLock::new();
static ADOPTED_TERMINATE: OnceLock<Imp> = OnceLock::new();

type ObjectMethod = unsafe extern "C-unwind" fn(&NSApplication, Sel, Option<&AnyObject>);

unsafe extern "C-unwind" fn adopted_send_event(this: &NSApplication, cmd: Sel, event: &NSEvent) {
  if !ADOPTED_ACTIVE.load(Ordering::Acquire) || pre_send_event(this, event) {
    if let Some(original) = ADOPTED_SEND_EVENT.get() {
      let original: unsafe extern "C-unwind" fn(&NSApplication, Sel, &NSEvent) =
        mem::transmute(*original);
      original(this, cmd, event);
    }
  }
}

unsafe extern "C-unwind" fn adopted_terminate(
  this: &NSApplication,
  cmd: Sel,
  sender: Option<&AnyObject>,
) {
  if ADOPTED_ACTIVE.load(Ordering::Acquire) && nucleus_tao_post_quit_requested() {
    return;
  }
  if let Some(original) = ADOPTED_TERMINATE.get() {
    let original: ObjectMethod = mem::transmute(*original);
    original(this, cmd, sender);
  }
}

/// Overrides [sel] on [class] with [imp], keeping the implementation it
/// replaces (the class's own, or the one it inherits) in [original].
unsafe fn override_method(
  class: &AnyClass,
  sel: Sel,
  imp: Imp,
  types: &CStr,
  original: &OnceLock<Imp>,
) {
  let method = ffi::class_getInstanceMethod(class, sel);
  let Some(inherited) = (if method.is_null() {
    None
  } else {
    ffi::method_getImplementation(method)
  }) else {
    return;
  };
  if original.set(inherited).is_err() {
    return; // Already adopted.
  }
  let class_ptr = class as *const AnyClass as *mut AnyClass;
  if !ffi::class_addMethod(class_ptr, sel, imp, types.as_ptr()).as_bool() {
    // The class implements it itself: replace that implementation.
    ffi::method_setImplementation(method, imp);
  }
}

/// Gives an `NSApplication` Tao did not create TaoApp's event and quit
/// handling until [release_running_app]. No-op for a `TaoApp`.
pub(super) fn adopt_running_app(app: &NSApplication) {
  if app.isKindOfClass(TaoApp::class()) {
    return;
  }
  ADOPTED_ACTIVE.store(true, Ordering::Release);
  let class = app.class();
  unsafe {
    override_method(
      class,
      sel!(sendEvent:),
      mem::transmute::<unsafe extern "C-unwind" fn(&NSApplication, Sel, &NSEvent), Imp>(
        adopted_send_event,
      ),
      c"v@:@",
      &ADOPTED_SEND_EVENT,
    );
    override_method(
      class,
      sel!(terminate:),
      mem::transmute::<ObjectMethod, Imp>(adopted_terminate),
      c"v@:@",
      &ADOPTED_TERMINATE,
    );
  }
}

unsafe fn maybe_dispatch_device_event(event: &NSEvent) {
  let event_type = event.r#type();
  match event_type {
    NSEventType::MouseMoved
    | NSEventType::LeftMouseDragged
    | NSEventType::OtherMouseDragged
    | NSEventType::RightMouseDragged => {
      let mut events = VecDeque::with_capacity(3);

      let delta_x = event.deltaX() as f64;
      let delta_y = event.deltaY() as f64;

      if delta_x != 0.0 {
        events.push_back(EventWrapper::StaticEvent(Event::DeviceEvent {
          device_id: DEVICE_ID,
          event: DeviceEvent::Motion {
            axis: 0,
            value: delta_x,
          },
        }));
      }

      if delta_y != 0.0 {
        events.push_back(EventWrapper::StaticEvent(Event::DeviceEvent {
          device_id: DEVICE_ID,
          event: DeviceEvent::Motion {
            axis: 1,
            value: delta_y,
          },
        }));
      }

      if delta_x != 0.0 || delta_y != 0.0 {
        events.push_back(EventWrapper::StaticEvent(Event::DeviceEvent {
          device_id: DEVICE_ID,
          event: DeviceEvent::MouseMotion {
            delta: (delta_x, delta_y),
          },
        }));
      }

      AppState::queue_events(events);
    }
    NSEventType::LeftMouseDown | NSEventType::RightMouseDown | NSEventType::OtherMouseDown => {
      let mut events = VecDeque::with_capacity(1);

      events.push_back(EventWrapper::StaticEvent(Event::DeviceEvent {
        device_id: DEVICE_ID,
        event: DeviceEvent::Button {
          button: event.buttonNumber() as u32,
          state: ElementState::Pressed,
        },
      }));

      AppState::queue_events(events);
    }
    NSEventType::LeftMouseUp | NSEventType::RightMouseUp | NSEventType::OtherMouseUp => {
      let mut events = VecDeque::with_capacity(1);

      events.push_back(EventWrapper::StaticEvent(Event::DeviceEvent {
        device_id: DEVICE_ID,
        event: DeviceEvent::Button {
          button: event.buttonNumber() as u32,
          state: ElementState::Released,
        },
      }));

      AppState::queue_events(events);
    }
    _ => (),
  }
}

/// Hands an adopted application its own event and quit handling back once the
/// Tao loop is over: the host keeps running, with no Tao loop to drain events.
pub(super) fn release_running_app() {
  ADOPTED_ACTIVE.store(false, Ordering::Release);
}
