# system-info: power state, power events and before-suspend / before-shutdown handlers

`SystemInfo.powerState()` / `powerStateFlow()`, `SystemInfo.powerEventsFlow()` and
`SystemInfo.onBeforeSuspend { }` / `onBeforeShutdown { }`. Implemented on **Linux** (host and
Flatpak), **Windows** and **macOS**.

Prior art surveyed before writing it: Chromium `base/power_monitor`, Electron `powerMonitor`, .NET
`SystemEvents`, wxWidgets' 2025 logind support, `choreo-power-events`, `rightkit-power`. No Rust
crate covered the three OSes, and system-info already speaks GDBus from C on Linux (connectivity,
disks), so the power monitor lives here rather than in a module of its own.

## Shared contract (every platform)

- `PowerState` is a snapshot: tri-state `Boolean?` fields are `null` when **this** platform or
  sandbox cannot know them, never a guess. `capabilities` says which fields and which events are
  real here; an app reads it before relying on one.
- The native side crosses JNI as an `IntArray` of `POWER_SLOT_COUNT` slots (`PowerMonitor.kt`:
  source, battery low, low power, locked, display on, thermal, capability mask). Tri-state slots
  are `-1` unknown, `0` false, `1` true; the capability mask's bits are `PowerCapability`
  **ordinals**: never reorder the enum.
- `PowerMonitor` (Kotlin, shared) owns the lifecycle. It is reference-counted over every collector
  of either flow and every registered handler; the first starts the native monitor, the last stops
  it. Each start gets a new **generation** number. Every native callback carries it, and a
  callback from a stale generation (or generation `0`) is dropped. The native `stop()` therefore
  **never waits** for its thread: a handler that closes its own registration, from the monitor
  thread's own callback, would otherwise deadlock.
- The OS's delay locks (what makes it wait for us) are held **only while a handler of that kind is
  registered**. A session with no handler never delays anyone's sleep. `PowerNative.setInhibitors`
  is called on every registration change.
- A flow collector **cannot delay sleep**: by the time it runs the machine may be asleep. Work
  that must finish first goes in a handler. `onSuspending(gen, budgetMs)` emits `Suspending`, runs
  every handler in parallel on the `nucleus-power-handler` pool and returns when they are done or
  the budget is spent (a handler past it is logged and left running). With budget `0` (no lock was
  held) the handlers still run, unwaited.
- `Resumed(suspendedMillis)`: time actually slept, `null` when unknown (a monitor started
  mid-sleep, a logind restart in the middle of one). `Resumed` may come without a `Suspending`.
- Events are a `SharedFlow` without replay: collect before the transition, not after.

## Linux

`nucleus_system_info_power.c`, in `libnucleus_system_info` (no new library, no CI list change),
GIO resolved with `dlopen("libgio-2.0.so.0")` like the rest of the module.

- **One thread per generation**, with its own `GMainContext` and `GMainLoop`, attached to the JVM
  as a daemon. It is detached and frees itself: `nativeStop` only posts a quit idle (an idle on the
  loop's own context cannot be lost, unlike `g_main_loop_quit` racing a `run` that has not started),
  and `nativeSetPowerInhibitors` sets two atomics and posts a sync idle.
- Sources, all on the shared `g_bus_get_sync` connections:
  - logind: `PrepareForSleep(b)` / `PrepareForShutdown(b)`. Delay locks are taken with
    `Inhibit(what, who, why, "delay")` (an fd, through the fd list), with `who` = `NucleusApp.appName`
    (or the app id). The budget is `InhibitDelayMaxUSec`, capped at 30 s, minus a 500 ms margin
    (5 s when unreadable).
  - The lock is the logind session's `LockedHint`. The session is `GetSession("auto")`, else the
    user's `Display` session (`user/self`): a process started outside the session scope, such as a
    terminal tool or an IDE, has no session of its own.
  - UPower `OnBattery`, and the `DisplayDevice` `IsPresent && WarningLevel >= 3` as battery low.
  - power-profiles-daemon `ActiveProfile == "power-saver"`, under its current name
    `org.freedesktop.UPower.PowerProfiles` and then `net.hadess.PowerProfiles`.
  - `NameOwnerChanged` of `org.freedesktop.login1`.
- Sleep: on `PrepareForSleep(true)`, call the handlers within the budget, then close the sleep fd
  (logind sleeps once every delay lock is gone). On `false`, emit `Resumed` and take a new lock.
  Slept time = the change of `CLOCK_BOOTTIME − CLOCK_MONOTONIC` across the two. That lead can read
  slightly negative, hence the separate `has_suspend_mark` flag, never "mark > 0".
- **Never take a lock during the transition** it is for: logind does not wait on a lock taken
  after it announced the sleep. `syncInhibitors` skips sleep while `suspending` and shutdown while
  `ending`.
- Shutdown: `PrepareForShutdown(true)` runs the handlers once per episode and drops the lock;
  `false` (a cancelled shutdown) emits `ShutdownCancelled` and takes it again.
- logind restart: the old locks are dead. When the name is lost, release the fds only: taking
  locks from a logind that is gone fails or, during a quick restart, takes them twice. When it
  appears again, re-resolve the session, re-subscribe to its `LockedHint` and take the locks again.
  A sleep that was under way ends with `Resumed(null)`: the new logind sends no
  `PrepareForSleep(false)` for the old one's sleep, and without this the sleep lock would never
  be taken again.
- `PropertiesChanged` is **coalesced**: it sets a flag and posts one idle that re-reads everything.
  Idles run below the default priority, so the signals already queued (a `PrepareForSleep` among
  them) are dispatched first. Before this, every notification did a round trip per property, and
  a burst of 100 held a `PrepareForSleep` behind it for about 60 ms.
- Teardown on the monitor thread: close the portal request and session, unsubscribe, release the
  fds, then **drain the context** (`g_main_context_iteration(ctx, FALSE)` until idle). Each signal
  subscription holds a reference on its context until GDBus frees it from an idle dispatched there.
  Without the drain, every generation leaked its context and its wakeup eventfd (266 fds after 300
  start/stop cycles). Idles that run during the drain see `closed` and do nothing.

### Inside a Flatpak

Detected by `ExecutableRuntime.isFlatpak()` (`/.flatpak-info`). Tests force it with
`-Dnucleus.systeminfo.power.sandboxed=true`.

- With Flathub's default permissions the system bus is not reachable at all. Power saver comes from
  `org.freedesktop.portal.PowerProfileMonitor` (`power-saver-enabled`). The lock and the logout
  come from `org.freedesktop.portal.Inhibit.CreateMonitor`: its `StateChanged` carries
  `screensaver-active` and `session-state` (1 running, 2 query-end, 3 ending).
- The Inhibit monitor exists only while the power monitor runs: a one-shot `powerState()` read in
  a Flatpak never knows the lock (`SCREEN_LOCK` absent). GNOME's backend sends its state as soon
  as the monitor is created; other backends may wait for the first change.
- `query-end` runs the shutdown handlers for up to 4 s, then **always** answers
  `QueryEndResponse(session)`, handlers or not: the portal waits for every monitor's answer.
- The request and session object paths are predicted from the unique name and a token
  `nucleus_power_<pid>_<generation>`, then subscribed to **before** `CreateMonitor`, so the
  `Response` cannot be missed. On stop, a still-pending request is closed (`Request.Close`) and the
  session is closed too: a monitor stopped before the portal answered used to leave a session
  behind.
- Sleep, shutdown handlers, the power source and the battery need the app to add
  `--system-talk-name=org.freedesktop.login1` and `--system-talk-name=org.freedesktop.UPower`.
  With the plugin that goes in `linux { flathub { finishArgs } }`. With them everything works as
  on the host, and a sandboxed app's delay locks show in the host's `systemd-inhibit --list`.

## Windows

`nucleus_system_info_power.c`, in the existing `nucleus_system_info.dll` (+ `wtsapi32.lib`; no new
library, no CI list change).

- **No top-level window, ever.** A hidden top-level window gets `WM_QUERYENDSESSION`, and its
  default TRUE answer lets the Restart Manager end the process behind the app's back: that breaks
  the #751 veto (`windows-session-end.md`). The only window is **message-only** (`HWND_MESSAGE`,
  which receives no broadcast), for `WTSRegisterSessionNotification(NOTIFY_FOR_THIS_SESSION)`.
- Sleep: `PowerRegisterSuspendResumeNotification(DEVICE_NOTIFY_CALLBACK)`. `PBT_APMSUSPEND` calls
  `onPowerSuspending` with a 1.5 s budget (the system waits about 2 s for the callback; returning
  is what lets it sleep, so `setInhibitors` holds nothing and `SUSPEND_HANDLERS` is always set).
  Resume on `PBT_APMRESUMEAUTOMATIC` only: `PBT_APMRESUMESUSPEND` would report it twice. Slept time
  = the change of `QueryInterruptTime - QueryUnbiasedInterruptTime` (the first counts sleep, the
  second does not); `QueryInterruptTime` is Windows 10+, resolved from `kernelbase.dll`, with
  `GetTickCount64` as the fallback.
- State: `PowerSettingRegisterNotification(DEVICE_NOTIFY_CALLBACK)` for `GUID_ACDC_POWER_SOURCE`
  (DC and a UPS read as battery), `GUID_CONSOLE_DISPLAY_STATE` (dimmed is on),
  `GUID_BATTERY_PERCENTAGE_REMAINING`, `GUID_POWER_SAVING_STATUS` and `GUID_ENERGY_SAVER_STATUS`
  (Windows 11 24H2; its GUID is redefined locally, older SDKs lack it). Low battery = on battery and
  at or below the plan's `BATLEVELLOW` (DC value); a machine without a battery
  (`SystemBatteriesPresent`) is never low. Each registration delivers its current value at once:
  the start waits up to 500 ms for them (a condition variable, not a poll), so the first state is
  complete. Then `GetSystemPowerStatus` and the session's `WTSSessionInfoEx` fill in only what no
  registration delivered; a lock change in between arrives later as a queued
  `WM_WTSSESSION_CHANGE`, which wins.
- One-shot `powerState()` without the monitor: `GetSystemPowerStatus` (`SystemStatusFlag` is the
  saver) and `WTSSessionInfoEx`. No `DISPLAY_STATE`: nothing reads it without a registration.
- **Callbacks get the generation itself as their context**, never a pointer, and only touch static
  state: a callback from a stale generation (the system may deliver one while the unregistration
  is under way) is dropped and cannot reach freed memory. They come from system pool threads,
  attached to the JVM for the call (`nucleus-power-callback`).
- One thread per generation (`nucleus-power-monitor`) registers everything, pumps the window and
  unregisters on its way out, then frees its own state. `nativeStopPowerMonitor` only clears the
  generation and sets the thread's stop event: the unregistration may wait for a suspend callback
  that is running the handlers, and a handler may be what stops the monitor.
- **Never call into Java under the state's SRW lock.** A collector running inline (`Unconfined`)
  may cancel itself, stop the monitor and take that lock again on the same thread; SRW locks are
  not reentrant. The state is copied under the lock, then `onPowerState` is called under a
  separate (reentrant) critical section that only keeps two racing callbacks in order. The first
  state is published after the starter is released, since the starter holds `PowerMonitor`'s lock.
- Shutdown is not reported (no `SHUTDOWN_*` capability, shutdown handlers never run): the session
  end belongs to `window-runtime`'s session-end path, and a second answerer would break the veto.
  No thermal state either (no public API).

## macOS

`nucleus_system_info_power.m` (Objective-C, ARC), in `libnucleus_system_info` (no new library, no
CI list change). Links Foundation and CoreGraphics only: AppKit is reached through the runtime
(`dlsym("NSApp")`, `NSClassFromString(@"NSWorkspace")`), so a headless process never loads it.

- **One thread per generation** (`nucleus-power-monitor`), detached, attached to the JVM as a
  daemon for its life, with its own `CFRunLoop` (a dummy version-0 source keeps it from finishing).
  `nativeStart` waits only for the setup; `nativeStop` posts a `CFRunLoopStop` block, wakes the loop
  and sets `stopped` **last** (the thread frees the monitor once it sees it). The loop runs in 1 s
  slices, so a lost wake-up costs at most a second.
- Sleep: `IORegisterForSystemPower`. `kIOMessageCanSystemSleep` is allowed at once (never vetoed).
  `kIOMessageSystemWillSleep` calls `onPowerSuspending`, then `IOAllowPowerChange`: that handshake
  is the delay lock, so `setInhibitors` holds nothing and only picks the budget (20 s with a suspend
  handler, `0` without, so an app without handlers never delays sleep; an unanswered message costs
  30 s). `kIOMessageSystemHasPoweredOn` emits `Resumed`; slept time = the change of
  `mach_continuous_time - mach_absolute_time`. A stopped generation still answers its messages, and
  teardown drains the loop before `IODeregisterForSystemPower` for the same reason.
- State: `IOPSGetProvidingPowerSourceType` (UPS counts as battery) and
  `IOPSGetBatteryWarningLevel` on an `IOPSNotificationCreateRunLoopSource`; the lock from the
  distributed `com.apple.screenIsLocked` / `screenIsUnlocked` notifications, seeded with
  `CGSessionCopyCurrentDictionary`'s `CGSSessionScreenIsLocked` (absent = unlocked); Low Power Mode
  (macOS 12+) and `thermalState` from `NSProcessInfo` and its notifications. Notifications arriving
  on other threads only post a refresh block to the monitor's run loop, which re-reads and publishes
  on change.
- AppKit-only, when `NSApp` exists at start (Tao): `NSWorkspaceWillPowerOffNotification` runs the
  shutdown handlers **on the main thread**, holding it (and the logout) up to 5 s; a handler must
  not need the main thread. `ScreensDidSleep` / `DidWake` give the display state, seeded with
  `CGDisplayIsAsleep`. Headless, `SHUTDOWN_*` and `DISPLAY_STATE` are left out. macOS has no
  "logout cancelled" notification: `ShutdownCancelled` never comes.
- Tests: `MacOsPowerE2ETest` (child JVM): one-shot vs monitor, headless capabilities, handlers and
  thread cleanup, 300 generations; `-Dnucleus.systeminfo.powerMacNotifications=true` also posts the
  lock notifications system-wide (other apps see them). Real sleep, logout and Low Power Mode are
  checked by hand with the Lab probe (`pmset sleepnow`, `pmset -a lowpowermode 1` needs sudo).

## Tests (`system-info/src/test`)

| Test | What | How to run |
|---|---|---|
| `PowerMonitorMonkeyTest` | seeded monkey over `PowerMonitor` with a fake native side: collectors, handlers (slow, failing, self-closing), stale-generation callbacks from other threads | default 25 seeds; `-Dnucleus.systeminfo.powerMonkeySeeds=300`, one with `…powerMonkeySeed=<n>` |
| `LinuxPowerE2ETest` | the real library in a child JVM (`PowerProbe`) against fake logind / UPower / ppd / portals (`fake_power_services.py`) on a private `dbus-daemon` | always on Linux (needs `dbus-daemon`, `python3-gi`) |
| `LinuxPowerNativeMonkeyTest` | seeded monkey over the real library and the fakes: handlers, collectors, sleep / shutdown / logout episodes, logind restarts, notification bursts, odd seeds sandboxed; checks locks, events and state after every step, and no thread or portal object at the end | default 4 seeds × 60 steps; `-Dnucleus.systeminfo.powerNativeMonkeySeeds=40 -Dnucleus.systeminfo.powerNativeMonkeySteps=150` |
| `LinuxPowerHostE2ETest` | this machine's logind / UPower / ppd: state vs `busctl`/`loginctl`, delay locks vs `systemd-inhibit --list` | `-Dnucleus.systeminfo.powerHostE2e=true` (`…powerHostProfiles=true` also toggles power-saver and back) |
| `WindowsPowerE2ETest` | the real DLL in a child JVM (`PowerProbe`): one-shot state and capabilities, the first state of the flow against it (plus the display), 300 start/stop cycles with no monitor thread left and a handle count that does not grow per cycle (+31 for 30 cycles, +41 for 3000) | always on Windows; `-Dnucleus.systeminfo.powerWindowsLockE2e=true` locks the session (unlock within 2 min); `-Dnucleus.systeminfo.powerWindowsSleepE2e=true` sleeps ~20 s with a resume timer (an earlier wake by hand also passes) |
| `LinuxPowerFlatpakE2ETest` | a throwaway Flatpak (`dev.nucleusframework.PowerE2E`, JDK + test classpath copied into `/app`, installed per-user, removed after) against the real portals, then with logind + UPower granted | `-Dnucleus.systeminfo.powerFlatpakE2e=true`, desktop session, `org.freedesktop.Platform//26.08`; `…powerFlatpakKeep=true` leaves it installed |

`-Dnucleus.systeminfo.*` on the Gradle command line reaches the test JVM (`system-info/build.gradle.kts`).
`POWER_E2E_TRACE=<file>` writes every child line, interleaved with the monkey's steps and their
`System.nanoTime()` (`CLOCK_MONOTONIC`, the same clock as a native `clock_gettime`), into one file.
Child stderr goes to `<file>.stderr`. Fake service commands are listed at the top of
`fake_power_services.py`. The stress test also counts `/proc/self/fd` before and after 300
generations.

Lab: `system.power` (`nucleus-lab://probe/system.power?watch&suspend&shutdown`, or
`LAB_PROBE='system.power?watch&suspend&shutdown'`). It shows the state, an event log with
threads, and handlers that work N ms. Suspending with the suspend handler armed shows the OS
waiting for it.

## Failure history (do not repeat)

- **`File.deleteRecursively()` on a tree made by `flatpak build-init` emptied `/run/user/<uid>`**,
  taking the session bus, Wayland, PipeWire and keyring sockets with it, so the desktop session was
  dead until the next login. `build-init` creates `var/run -> /run`, and Kotlin's walk follows
  directory symlinks. Delete such trees with `rm -rf --one-file-system`.
- Inside a sandboxed tool, `/run/user/<uid>` may be a private tmpfs without `bus`. A Flatpak run
  from there gets no session bus at all (GLib's "Failed to connect to bus"), which looks like a
  broken portal. Run the Flatpak E2E from the real session.
- A monkey whose model is mutated **before** it samples "was the monitor running" misses restarts
  (and with them the new portal session). Sample first, then mutate.
- The fakes' `ok` means *emitted*, not *handled*. A model that assumes a step's signals are
  handled before the next step goes wrong: a handler registered next would run in the previous
  episode. Signals on one connection are handled in order, so a later state change observed in the
  read-back is a barrier.
- Each generation gets new bus connections when the last one dropped the shared ones (new unique
  name, new portal paths). Never cache a portal path across generations.

## Adding a platform

Implement `PowerNative` (start / stop / setInhibitors, same generation and non-blocking rules),
a one-shot `IntArray` read for `fallback`, and the four callbacks (`onPowerState(gen, IntArray)`,
`onPowerEvent(gen, kind, value)`, `onPowerSuspending(gen, budgetMs)`,
`onPowerShuttingDown(gen, budgetMs)`). Then override the five `PlatformSystemInfo` power methods
as `LinuxSystemInfo` does, declare the callbacks in `reachability-metadata.json`, and add the
capability bits your platform really reports.
