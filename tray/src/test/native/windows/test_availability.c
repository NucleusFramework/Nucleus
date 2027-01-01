/* Run on an interactive Windows desktop from the repository root.
 * cl /Itray/src/main/native/windows tray/src/test/native/windows/test_availability.c
 *    tray/src/main/native/windows/tray_windows.c shell32.lib user32.lib gdi32.lib
 * test_availability.exe examples\lab\probes\shell\src\main\resources\lab\shell\tray-icon.ico
 */
#include <windows.h>
#include <shellapi.h>
#include <stdio.h>
#include "tray.h"

#define CHECK(x) do { if (!(x)) { fprintf(stderr, "Failed at line %d: %s\n", __LINE__, #x); goto cleanup; } } while (0)

int main(int argc, char **argv)
{
    struct tray icon = {0};
    NOTIFYICONDATAW nid = {0};
    int result = 1;
    CHECK(argc == 2);
    CHECK(!tray_is_available(&icon));
    icon.icon_filepath = "missing.ico";
    CHECK(tray_init(&icon) == 0);
    CHECK(!tray_is_available(&icon));
    CHECK(tray_pump(&icon, 0) == 0);
    CHECK(!tray_is_available(&icon));

    icon.icon_filepath = argv[1];
    tray_update(&icon);
    CHECK(tray_is_available(&icon));
    CHECK(tray_pump(&icon, 0) == 0);

    /* A failed image update keeps the existing icon usable. */
    icon.icon_filepath = "missing.ico";
    tray_update(&icon);
    CHECK(tray_is_available(&icon));
    CHECK(tray_pump(&icon, 0) == 0);

    /* Remove just our registration, as if Explorer lost it without a broadcast. */
    nid.cbSize = sizeof(nid);
    nid.hWnd = (HWND)icon.wake_hwnd;
    nid.uID = icon.uid;
    CHECK(Shell_NotifyIconW(NIM_DELETE, &nid));
    CHECK(tray_is_available(&icon)); /* last known result, schedules the probe */
    CHECK(tray_pump(&icon, 0) == 0);
    CHECK(tray_is_available(&icon));
    CHECK(Shell_NotifyIconW(NIM_DELETE, &nid)); /* the probe restored our icon */

    /* A pending check must not re-register an icon during shutdown. */
    tray_wake(&icon, 1);
    CHECK(!tray_is_available(&icon));
    CHECK(tray_pump(&icon, 0) == -1);
    CHECK(!Shell_NotifyIconW(NIM_DELETE, &nid));
    result = 0;
cleanup:
    tray_exit(&icon);
    return result || tray_is_available(&icon);
}
