package dev.nucleusframework.systeminfo

import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.systeminfo.linux.LinuxSystemInfo
import dev.nucleusframework.systeminfo.macos.MacOsSystemInfo
import dev.nucleusframework.systeminfo.model.BatteryInfo
import dev.nucleusframework.systeminfo.model.ComponentInfo
import dev.nucleusframework.systeminfo.model.ConnectivityInfo
import dev.nucleusframework.systeminfo.model.CpuGlobalInfo
import dev.nucleusframework.systeminfo.model.DiskInfo
import dev.nucleusframework.systeminfo.model.GpuInfo
import dev.nucleusframework.systeminfo.model.MemoryInfo
import dev.nucleusframework.systeminfo.model.MotherboardInfo
import dev.nucleusframework.systeminfo.model.NetworkInterfaceInfo
import dev.nucleusframework.systeminfo.model.OsInfo
import dev.nucleusframework.systeminfo.model.PowerEvent
import dev.nucleusframework.systeminfo.model.PowerState
import dev.nucleusframework.systeminfo.model.ProcessInfo
import dev.nucleusframework.systeminfo.model.ProductInfo
import dev.nucleusframework.systeminfo.model.RenderTier
import dev.nucleusframework.systeminfo.model.UserInfo
import dev.nucleusframework.systeminfo.windows.WindowsSystemInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

@Suppress("TooManyFunctions")
public object SystemInfo {
    private val delegate: PlatformSystemInfo? =
        when (Platform.Current) {
            Platform.Windows -> WindowsSystemInfo
            Platform.MacOS -> MacOsSystemInfo
            Platform.Linux -> LinuxSystemInfo
            else -> null
        }

    public fun isAvailable(): Boolean = delegate?.isAvailable() ?: false

    public fun osInfo(): OsInfo? = delegate?.osInfo()

    public fun memoryInfo(): MemoryInfo? = delegate?.memoryInfo()

    public fun cpuInfo(): CpuGlobalInfo? = delegate?.cpuInfo()

    /**
     * The mounted volumes: local disks and partitions, removable media, disk images and network
     * shares. Pseudo file systems (proc, tmpfs, overlay, snap squashfs, …) are left out.
     *
     * The free space of a volume that does not answer within about a second (a network share whose
     * server is gone) is reported as `0` instead of blocking. Call it off the UI thread.
     */
    public fun disks(): List<DiskInfo> = synchronized(diskScanLock) { delegate?.disks() } ?: emptyList()

    public fun components(): List<ComponentInfo> = delegate?.components() ?: emptyList()

    public fun networks(): List<NetworkInterfaceInfo> = delegate?.networks() ?: emptyList()

    public fun users(): List<UserInfo> = delegate?.users() ?: emptyList()

    public fun motherboard(): MotherboardInfo? = delegate?.motherboard()

    public fun product(): ProductInfo? = delegate?.product()

    public fun processes(): List<ProcessInfo> = delegate?.processes() ?: emptyList()

    public fun process(pid: Long): ProcessInfo? = delegate?.process(pid)

    public fun gpus(): List<GpuInfo> = delegate?.gpus() ?: emptyList()

    /**
     * How well the default GPU handles 3D content: [RenderTier.SOFTWARE] or [RenderTier.LEGACY] mean a 3D
     * engine should be turned off. Probed once (Windows: the default DXGI adapter's Direct3D feature level;
     * Linux: a throwaway GL ES context; macOS: the default Metal device), then cached. The probe loads the GPU
     * driver, which can take tens of milliseconds the first time: call it off the UI thread.
     */
    public fun renderTier(): RenderTier = delegate?.renderTier() ?: RenderTier.UNKNOWN

    public fun batteryInfo(): BatteryInfo? = delegate?.batteryInfo()

    public fun idleTime(): Long = delegate?.idleTime() ?: -1L

    public fun connectivityInfo(): ConnectivityInfo? = delegate?.connectivityInfo()

    /**
     * Observes network connectivity: emits the current [ConnectivityInfo] when collected,
     * then every change, until the collection is cancelled.
     *
     * All collectors share a single native monitor, started with the first one and
     * stopped with the last. Consecutive identical states are never emitted.
     *
     * Linux watches the xdg-desktop-portal NetworkMonitor, falling back to NetworkManager;
     * when neither is reachable the flow emits a single state with
     * [dev.nucleusframework.systeminfo.model.ConnectivityLevel.UNKNOWN]. macOS watches
     * `NWPathMonitor`, which does not probe the internet: a usable path reports
     * [dev.nucleusframework.systeminfo.model.ConnectivityLevel.FULL], and Low Data Mode counts
     * as metered. Windows watches the Network List Manager, whose NCSI probe tells a
     * routed network without internet
     * ([dev.nucleusframework.systeminfo.model.ConnectivityLevel.LIMITED]) from a captive
     * portal; metered comes from `INetworkCostManager`. The flow is empty on unsupported
     * platforms.
     */
    public fun connectivityFlow(): Flow<ConnectivityInfo> = delegate?.connectivityChanges() ?: emptyFlow()

    /**
     * Observes the mounted volumes: emits the current [disks] when collected, then the new list
     * every time a volume is mounted, unmounted or remounted, until the collection is cancelled.
     *
     * The OS notifies the change, nothing is polled: Linux watches `/proc/self/mountinfo`, Windows
     * `WM_DEVICECHANGE` and the volume device interface, macOS DiskArbitration. All collectors share
     * a single native monitor, started with the first one and stopped with the last. Bursts of
     * changes are coalesced, and a change of free space alone is not emitted. Find a volume again
     * across emissions through [DiskInfo.volumeId]. The flow is empty on unsupported platforms.
     */
    public fun disksFlow(): Flow<List<DiskInfo>> = delegate?.diskChanges() ?: emptyFlow()

    /**
     * Asks [handler] before a volume is ejected or unmounted, so the app can close the files it keeps
     * open there. Return `true` to let the eject proceed, `false` to refuse it: the OS then tells the
     * user the volume is in use.
     *
     * The handler runs on a background thread and must answer within 3 seconds; a slower handler, or
     * one that throws, lets the eject proceed. When several handlers are registered, any refusal wins.
     *
     * Supported on Windows (an Explorer eject or "Safely Remove Hardware" of a removable or external
     * drive) and macOS (an unmount or eject through Finder, `diskutil` or DiskArbitration). Forced
     * unmounts, a drive pulled out without ejecting it, and a direct `umount` are never asked; on
     * Windows that includes detaching a disk image (ISO, VHD), which only ever dismounts by force.
     * Linux has no such hook: the handler is never called there, observe [disksFlow] to react after
     * the fact.
     *
     * Close the returned registration to remove the handler.
     */
    public fun onEjectRequest(handler: (DiskInfo) -> Boolean): AutoCloseable =
        delegate?.ejectRequests(handler) ?: AutoCloseable { }

    /**
     * The machine's power and session state: power source, low battery, low power mode, screen lock.
     * Read once, which costs a few D-Bus round trips on Linux: call it off the UI thread, or collect
     * [powerStateFlow]. `null` on unsupported platforms; see [PowerState.capabilities] for what this
     * one reports.
     *
     * Linux reads UPower (`OnBattery`, the display device's `WarningLevel`), the power profile
     * (power-profiles-daemon, or the PowerProfileMonitor portal inside a Flatpak) and logind's
     * `LockedHint` for the session (the Inhibit portal's screensaver state inside a Flatpak, or
     * when the process belongs to no session).
     *
     * Windows reads the power status (power source, battery level against the power plan's low
     * battery level, battery saver / Energy Saver) and the session's lock state; the display state
     * is only known while [powerStateFlow] is collected.
     *
     * macOS reads IOKit's power sources (power source, the low-battery warning), the screen lock,
     * Low Power Mode (macOS 12+) and the thermal state; the display state needs a running `NSApp`
     * (a window app) and is only known while [powerStateFlow] is collected.
     */
    public fun powerState(): PowerState? = delegate?.powerState()

    /**
     * Observes [powerState]: emits the current state when collected, then every change, until the
     * collection is cancelled. The OS notifies the changes, nothing is polled; consecutive identical
     * states are never emitted. All collectors, of this flow and [powerEventsFlow], and every
     * handler share a single native monitor, started with the first one and stopped with the last.
     * The flow is empty on unsupported platforms.
     */
    public fun powerStateFlow(): Flow<PowerState> = delegate?.powerStateChanges() ?: emptyFlow()

    /**
     * Observes power transitions: sleep ([PowerEvent.Suspending], [PowerEvent.Resumed]) and the end
     * of the session ([PowerEvent.ShuttingDown], [PowerEvent.ShutdownCancelled]). Events that happen
     * while nothing collects are not replayed.
     *
     * A collector cannot delay the sleep: it may run after the machine already slept. Work that must
     * be done first belongs in [onBeforeSuspend]. Linux reads logind's `PrepareForSleep` /
     * `PrepareForShutdown` and, for logouts, the Inhibit portal's session state. Windows reports
     * sleep only (`PBT_APMSUSPEND` / `PBT_APMRESUMEAUTOMATIC`): the end of the session belongs to
     * the window's `onCloseRequest`. macOS reports sleep through IOKit's root power domain and,
     * when an `NSApp` runs, logout / shutdown through `NSWorkspaceWillPowerOffNotification` (no
     * [PowerEvent.ShutdownCancelled]: macOS does not say when a logout is cancelled). The flow is
     * empty on unsupported platforms.
     */
    public fun powerEventsFlow(): Flow<PowerEvent> = delegate?.powerEvents() ?: emptyFlow()

    /**
     * Runs [handler] before the machine sleeps, which waits for it: close files, pause transfers,
     * save state. The handler runs on a background thread, each one on its own, and the OS waits
     * for all of them within its budget; a slower handler, or one that throws, lets the sleep go on.
     *
     * Linux holds a logind `delay` inhibitor while at least one handler is registered (see
     * `systemd-inhibit --list`), and only then; the budget is logind's `InhibitDelayMaxSec`
     * (5 s by default) minus a margin. Inside a Flatpak this needs the system bus name
     * `org.freedesktop.login1` (`--system-talk-name`); without it the handler is never called.
     * Check [dev.nucleusframework.systeminfo.model.PowerCapability.SUSPEND_HANDLERS].
     *
     * Windows holds nothing: the system waits for its own suspend notification to return, which
     * gives the handlers about 1.5 s. macOS delays the sleep until the handlers are done, up to
     * 20 s, through IOKit's sleep handshake.
     *
     * Close the returned registration to remove the handler.
     */
    public fun onBeforeSuspend(handler: () -> Unit): AutoCloseable =
        delegate?.beforeSuspend(handler) ?: AutoCloseable { }

    /**
     * Runs [handler] before the session ends (logout, shutdown, reboot), which waits for it within
     * its budget, as [onBeforeSuspend] does for sleep. It cannot veto the end: on Windows, and in
     * every window app, `onCloseRequest` remains the place for that.
     *
     * Linux holds a logind `delay` inhibitor for shutdowns while a handler is registered, and
     * answers the Inhibit portal's logout query once the handlers are done. Never called on
     * Windows, where the session end goes through the window's `onCloseRequest` (a second answer
     * to the session-end query would break its veto). On macOS the handlers run on the main thread
     * when the logout or shutdown is announced, within about 5 s, and only when an `NSApp` runs: a
     * handler must not wait for the main thread.
     *
     * Close the returned registration to remove the handler.
     */
    public fun onBeforeShutdown(handler: () -> Unit): AutoCloseable =
        delegate?.beforeShutdown(handler) ?: AutoCloseable { }
}
