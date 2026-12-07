package dev.nucleusframework.lab.probes.system.power

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import dev.nucleusframework.lab.core.Availability
import dev.nucleusframework.lab.core.Capability
import dev.nucleusframework.lab.core.Check
import dev.nucleusframework.lab.core.Domain
import dev.nucleusframework.lab.core.Probe
import dev.nucleusframework.lab.core.ProbeDescriptor
import dev.nucleusframework.lab.core.ProbeId
import dev.nucleusframework.lab.designsystem.Actions
import dev.nucleusframework.lab.designsystem.EmptyState
import dev.nucleusframework.lab.designsystem.EventLog
import dev.nucleusframework.lab.designsystem.Hint
import dev.nucleusframework.lab.designsystem.NumberFieldRow
import dev.nucleusframework.lab.designsystem.PrimaryAction
import dev.nucleusframework.lab.designsystem.ProbeLayout
import dev.nucleusframework.lab.designsystem.Readout
import dev.nucleusframework.lab.designsystem.SecondaryAction
import dev.nucleusframework.lab.designsystem.SubSection
import dev.nucleusframework.lab.designsystem.SwitchRow
import dev.nucleusframework.lab.designsystem.Tone
import dev.nucleusframework.systeminfo.model.PowerCapability
import dev.nucleusframework.systeminfo.model.PowerState
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.metroViewModel

@ContributesIntoSet(AppScope::class)
@Inject
class PowerProbe : Probe {
    override val descriptor =
        ProbeDescriptor(
            id = ID,
            title = "Power",
            domain = Domain.System,
            summary =
                "Does the Lab see the power source, low battery, power saver and screen lock change live, hear the " +
                    "machine go to sleep, wake and shut down, and make the OS wait for its handlers?",
            modules = listOf("system-info"),
            checks =
                listOf(
                    Check("read", "Read shows the power source, battery, saver and lock the desktop shows"),
                    Check(
                        "live",
                        "Watching: unplugging, the power-saver toggle and locking the screen each update once",
                    ),
                    Check(
                        "suspend",
                        "Watching with a before-suspend handler: suspending logs Suspending, the handler's work, " +
                            "then on wake Resumed with the time slept; `systemd-inhibit --list` shows the Lab's delay lock",
                    ),
                    Check(
                        "budget",
                        "A handler working longer than the OS budget (logind's InhibitDelayMaxUSec): the machine " +
                            "sleeps at the budget, the handler's end comes after the wake",
                    ),
                    Check(
                        "shutdown",
                        "A before-shutdown handler: logging out or shutting down logs ShuttingDown and the handler's " +
                            "work before the Lab is closed; a cancelled logout logs ShutdownCancelled",
                    ),
                    Check(
                        "flatpak",
                        "In the Flatpak Lab: saver and lock come from the portals; with logind and UPower granted " +
                            "(flatpak override --system-talk-name=…) the source and the handlers come back",
                    ),
                ),
            keywords =
                listOf(
                    "suspend",
                    "sleep",
                    "resume",
                    "shutdown",
                    "logout",
                    "battery",
                    "power saver",
                    "lock",
                    "logind",
                ),
        )

    @Composable
    override fun Content() {
        val vm = metroViewModel<PowerViewModel>()
        val state by vm.state.collectAsState()
        val shown = state.state ?: state.read
        val caps = shown?.capabilities.orEmpty()

        ProbeLayout(
            capabilities = capabilities(shown, caps),
            controls = {
                Actions {
                    PrimaryAction(
                        if (state.watching) "Stop watching" else "Watch",
                    ) { vm.onIntent(PowerIntent.ToggleWatch) }
                    SecondaryAction("Read") { vm.onIntent(PowerIntent.Read) }
                }
                SwitchRow("before-suspend handler", state.suspendHandler) {
                    vm.onIntent(PowerIntent.ToggleHandler(HandlerKind.Suspend))
                }
                SwitchRow("before-shutdown handler", state.shutdownHandler) {
                    vm.onIntent(PowerIntent.ToggleHandler(HandlerKind.Shutdown))
                }
                NumberFieldRow("handler work (ms)", state.workMillis) {
                    it?.let { ms ->
                        vm.onIntent(PowerIntent.SetWorkMillis(ms))
                    }
                }
                Hint(
                    "A handler holds the OS's delay lock while it is armed (Linux: `systemd-inhibit --list`). " +
                        "The work length applies to handlers armed afterwards.",
                )
            },
            observed = {
                SubSection(if (state.watching) "State (live)" else "State (last read)") {
                    if (shown == null) {
                        EmptyState("No power monitor on this platform yet.")
                    } else {
                        Readout("power source", shown.powerSource.name.lowercase())
                        Readout(
                            "battery low",
                            flag(shown.isBatteryLow),
                            tone =
                                if (shown.isBatteryLow ==
                                    true
                                ) {
                                    Tone.Warning
                                } else {
                                    Tone.Neutral
                                },
                        )
                        Readout("power saver", flag(shown.isLowPowerMode))
                        Readout("screen locked", flag(shown.isScreenLocked))
                        Readout("display on", flag(shown.isDisplayOn))
                        Readout("thermal", shown.thermalState?.name?.lowercase() ?: "unknown here")
                    }
                }
                SubSection("Events and handlers") {
                    EventLog(
                        state.deliveries,
                        empty = if (state.watching) "Nothing yet: sleep or log out." else "Not watching.",
                    )
                }
            },
        )
    }

    private fun capabilities(
        shown: PowerState?,
        caps: Set<PowerCapability>,
    ): List<Capability> =
        listOf(
            Capability("Sleep events", available(shown, caps, PowerCapability.SUSPEND_EVENTS)),
            Capability("Before-suspend handlers", available(shown, caps, PowerCapability.SUSPEND_HANDLERS)),
            Capability("Shutdown / logout events", available(shown, caps, PowerCapability.SHUTDOWN_EVENTS)),
            Capability("Before-shutdown handlers", available(shown, caps, PowerCapability.SHUTDOWN_HANDLERS)),
            Capability("Power source", available(shown, caps, PowerCapability.POWER_SOURCE)),
            Capability("Battery low", available(shown, caps, PowerCapability.BATTERY_LOW)),
            Capability("Power saver", available(shown, caps, PowerCapability.LOW_POWER_MODE)),
            Capability("Screen lock", available(shown, caps, PowerCapability.SCREEN_LOCK)),
            Capability("Display state", available(shown, caps, PowerCapability.DISPLAY_STATE)),
            Capability("Thermal state", available(shown, caps, PowerCapability.THERMAL_STATE)),
        )

    private fun available(
        shown: PowerState?,
        caps: Set<PowerCapability>,
        capability: PowerCapability,
    ): Availability =
        when {
            shown == null -> Availability.Unavailable("no power monitor on this platform yet")
            capability in caps -> Availability.Available
            // Inside a Flatpak the lock and the logout come from a running Inhibit monitor only.
            else -> Availability.Unavailable("not reported here (watch to start the monitor)")
        }

    companion object {
        val ID = ProbeId("system.power")
    }
}
