# Text input on Wayland: on-screen keyboard and surrounding text (#1133)

GTK 3's Wayland input module (`im-wayland.so`) speaks version 1 of
text-input-v3. Two parts of it need the host, and stock tao, whose
`IMContextSimple` never reaches the protocol, does neither.

## The text around the caret

`TaoComposeSceneHostLinux` pushes the field's text through
`nativeSetImeDocument`, and tao answers the input context's
`retrieve-surrounding` with it. `imeSurroundingText` decides what is sent:

- without the composition, as the protocol asks;
- at most 500 UTF-16 units on each side (a Wayland message holds 4000 bytes);
- as bullets for `KeyboardType.Password` / `NumberPassword`, like GTK's own
  password entry: the keyboard's Backspace needs a count, not the characters. A
  `PasswordVisualTransformation` without that keyboard type is not seen;
- with the caret at the end of a selection: GTK 3 cannot report one, and GNOME's
  Backspace does nothing when the caret is at 0.

The answer is given even when the text is empty. Without one GTK keeps a NULL
text and crashes in `g_utf8_pointer_to_offset` on `delete_surrounding_text`.
Mutter 50 also crashes, taking the session with it, when an input method deletes
in a client that never sent a text.

GTK sends the text only along with another change, so a change the host makes is
flushed with `gtk_im_context_reset`: in this module it asks for the text again
and commits, and leaves the composition alone. Other modules (`GTK_IM_MODULE`)
do drop it, so they are only answered when they ask.

`delete-surrounding` reaches `TaoImeSession.deleteSurrounding` as an edit, not as
keys. It counts code points itself: for a `TextFieldValue` field, Compose's
`deleteSurroundingTextInCodePoints` counts UTF-16 units and halves an emoji. With
a selection it deletes the selection alone, which the input method cannot know of.

Known limit: GTK turns the byte lengths of `delete_surrounding_text` into
characters against the text it holds, without a bounds check and before it calls
us. A deletion already queued when the host changes the text is measured against
the new one and can delete the wrong characters. Only GTK can check it.

## The on-screen keyboard

In version 1, a compositor raises the keyboard on an `enable` sent while the
input is already enabled. GTK does it from a gesture on the client widget, which
never sees a touch here: the touch bridge stops touches in the window's `event`
signal. So a second input context takes the input and the window's takes it
back, which makes GTK send that `enable`.

When to do it is `TaoOnScreenKeyboard`'s to decide: when Compose or the app calls
`SoftwareKeyboardController.show()` (Compose does for a tap in a focused field),
and when an input session follows a tap or a click within 500 ms. Any other
session (a focus the app moves, a window activated again, a session Compose
restarts) would bring back a keyboard the user has closed. Version 1 has no
request to hide it: `hide()` does nothing.

## Rejected

- **A placeholder text** (`"a"` / `"b"` in turn), with deletions replayed as
  BackSpace and Delete keys: input methods read it as the user's text, and
  Mutter (46.2 and 47.0, fixed in 46.8 and 47.5) asserts that a deletion fits in the text it was
  given, so an engine replacing a word would abort the session.
- **Finding taps natively**, by comparing the touch with the caret's line: a
  button beside the field opened the keyboard, and a tap low in an empty text
  area did not.
- **Letting touches through to GTK** (`Propagation::Proceed` in the touch
  bridge): GTK delivers them twice and synthesizes pointer events.

## E2E

```bash
./gradlew :nucleus-application:contextMenuE2EClasspath
scripts/on-screen-keyboard-wayland-e2e.py
```

A headless GNOME Shell with its own settings, real touches on the fields and on
the keys of GNOME's keyboard, and what IBus engines do through the Shell's
`Main.inputMethod`. Not covered: KWin and wlroots compositors.
