# Keypad navigation in Tao windows

By default, the Tao window host follows the platform's AWT keypad mapping.
For example, with Num Lock off, pressing keypad 8 on Linux produces
`VK_KP_UP` at `KEY_LOCATION_NUMPAD`. Compose sees `Key.NumPadDirectionUp`.
An application that handles only `Key.DirectionUp` skips this event.

Set `NUCLEUS_TAO_KEYPAD_NAVIGATION=standard` before starting the application
to make that key produce `VK_UP` at `KEY_LOCATION_STANDARD` and match
`Key.DirectionUp`. The host reads the setting once when the event loop starts.
An unset or unrecognized value keeps the platform mapping.

This applies when Tao reports navigation on keypad digits or the decimal key.
It covers arrows, Home, End, Page Up, Page Down, Insert, Delete and Clear
(keypad 5). It affects both the Compose key and its native event. Numeric
input, decimal separators, operators and keypad Enter keep their keypad
location. Standalone X11 panels use a separate event path.
