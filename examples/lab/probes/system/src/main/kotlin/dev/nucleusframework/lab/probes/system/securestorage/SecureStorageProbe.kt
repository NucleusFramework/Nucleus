package dev.nucleusframework.lab.probes.system.securestorage

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.lab.core.Capability
import dev.nucleusframework.lab.core.Check
import dev.nucleusframework.lab.core.Domain
import dev.nucleusframework.lab.core.Probe
import dev.nucleusframework.lab.core.ProbeDescriptor
import dev.nucleusframework.lab.core.ProbeId
import dev.nucleusframework.lab.designsystem.Actions
import dev.nucleusframework.lab.designsystem.EventLog
import dev.nucleusframework.lab.designsystem.Hint
import dev.nucleusframework.lab.designsystem.LogEntry
import dev.nucleusframework.lab.designsystem.ProbeLayout
import dev.nucleusframework.lab.designsystem.SecondaryAction
import dev.nucleusframework.lab.designsystem.SwitchRow
import dev.nucleusframework.lab.designsystem.TextFieldRow
import dev.nucleusframework.lab.designsystem.Tone
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.metroViewModel

@ContributesIntoSet(AppScope::class)
@Inject
class SecureStorageProbe : Probe {
    override val descriptor =
        ProbeDescriptor(
            id = ID,
            title = "Secure storage",
            domain = Domain.System,
            summary =
                "Do secrets go into the OS credential store (through keyring-rs), come back intact, " +
                    "survive a restart, and does SafeStorage refuse tampered or orphaned ciphertexts?",
            modules = listOf("secure-storage"),
            checks =
                listOf(
                    Check(
                        "backend",
                        "The backend matches the OS (Keychain / Credential Manager / Secret Service; " +
                            "Flatpak Secret portal inside a Flatpak) and is Available",
                    ),
                    Check("self-test", "Self-test SecretStore passes (round trips, overwrite, delete, missing → null)"),
                    Check(
                        "safe-storage",
                        "Self-test SafeStorage passes (256 kB round trip, tamper → Corrupted, deleteKey → KeyChanged)",
                    ),
                    Check(
                        "os-visible",
                        "After Write, the item shows in Seahorse / Keychain Access / Credential Manager " +
                            "under service ${SecureStorageState.SERVICE} (not inside a Flatpak)",
                    ),
                    Check("persists", "Write, quit and relaunch the Lab: Read returns the value"),
                    Check(
                        "data-protection",
                        "macOS: the Data Protection keychain fails with AccessDenied in a dev run and works in a " +
                            "Team-ID-signed build",
                    ),
                ),
            keywords =
                listOf(
                    "secure storage",
                    "keyring",
                    "keychain",
                    "credential manager",
                    "secret service",
                    "safeStorage",
                ),
        )

    @Composable
    override fun Content() {
        val vm = metroViewModel<SecureStorageViewModel>()
        val state by vm.state.collectAsState()

        ProbeLayout(
            capabilities =
                listOf(
                    Capability(
                        "Credential store",
                        state.supported,
                        detail = state.availability?.backend?.name,
                    ),
                ),
            controls = {
                TextFieldRow("Account", state.account) { vm.onIntent(StorageIntent.SetAccount(it)) }
                TextFieldRow("Value", state.value) { vm.onIntent(StorageIntent.SetValue(it)) }
                if (Platform.Current == Platform.MacOS) {
                    SwitchRow("Data Protection keychain", state.dataProtection) {
                        vm.onIntent(StorageIntent.SetDataProtection(it))
                    }
                }
                if (Platform.Current == Platform.Windows) {
                    SwitchRow("Package store (MSIX install)", state.packageStore) {
                        vm.onIntent(StorageIntent.SetPackageStore(it))
                    }
                }
                Actions {
                    StorageAction.entries.forEach { action ->
                        SecondaryAction(action.label) { vm.onIntent(StorageIntent.Run(action)) }
                    }
                    SecondaryAction("Refresh availability") { vm.onIntent(StorageIntent.Refresh) }
                }
            },
            observed = {
                Hint(
                    "Secrets are stored under service ${SecureStorageState.SERVICE}. Write / Read / Delete act " +
                        "on the account above; the self-tests use throwaway accounts and keys and clean up.",
                )
                EventLog(state.operations.map { it.toLogEntry() }, empty = "No operation yet.")
            },
        )
    }

    companion object {
        val ID = ProbeId("system.secureStorage")
    }
}

private fun StorageOperation.toLogEntry(): LogEntry {
    val result =
        when (outcome) {
            null -> "running…"
            is StorageOutcome.Done -> "${outcome.detail} in $millis ms"
            is StorageOutcome.Passed -> "passed in $millis ms: ${outcome.detail}"
            is StorageOutcome.Mismatch -> "FAILED: ${outcome.detail}"
            is StorageOutcome.Failed -> "${outcome.error ?: "unexpected exception"}: ${outcome.message}"
        }
    val subject = if (action == StorageAction.SelfTest || action == StorageAction.SafeSelfTest) "" else " '$account'"
    return LogEntry(
        text = "#$id ${action.label}$subject  → $result",
        epochMillis = epochMillis,
        tone =
            when {
                outcome == null -> Tone.Muted
                action.isFindingIn(outcome) -> Tone.Error
                outcome is StorageOutcome.Failed -> Tone.Neutral
                else -> Tone.Ok
            },
    )
}
