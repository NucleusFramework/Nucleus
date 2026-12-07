package dev.nucleusframework.lab.probes.system.securestorage

import androidx.compose.runtime.Immutable
import dev.nucleusframework.lab.core.Availability
import dev.nucleusframework.lab.core.mvi.Reducer
import dev.nucleusframework.lab.core.mvi.append
import dev.nucleusframework.lab.core.mvi.replaceWhere
import dev.nucleusframework.securestorage.SecureStorageAvailability
import dev.nucleusframework.securestorage.SecureStorageError

/** What a button does. The self-tests check themselves; the others report what the store said. */
enum class StorageAction(
    val label: String,
) {
    Write("Write"),
    Read("Read"),
    Delete("Delete"),
    SelfTest("Self-test SecretStore"),
    SafeSelfTest("Self-test SafeStorage"),
}

sealed interface StorageOutcome {
    /** The store answered; [detail] says what (value read, deleted or not). */
    data class Done(
        val detail: String,
    ) : StorageOutcome

    /** A self-test went through every step. */
    data class Passed(
        val detail: String,
    ) : StorageOutcome

    /** A self-test step saw something else than the contract says: the finding. */
    data class Mismatch(
        val detail: String,
    ) : StorageOutcome

    data class Failed(
        val error: SecureStorageError?,
        val message: String,
    ) : StorageOutcome
}

@Immutable
data class StorageOperation(
    val id: Int,
    val epochMillis: Long,
    val action: StorageAction,
    val account: String,
    val outcome: StorageOutcome? = null,
    val millis: Long? = null,
)

@Immutable
data class SecureStorageState(
    val supported: Availability = Availability.Unknown,
    val availability: SecureStorageAvailability? = null,
    val account: String = "lab-token",
    val value: String = "correct horse battery staple",
    val dataProtection: Boolean = false,
    val packageStore: Boolean = false,
    val operations: List<StorageOperation> = emptyList(),
) {
    companion object {
        /** The service every Lab secret is stored under: look it up in Seahorse / Keychain Access. */
        const val SERVICE = "dev.nucleusframework.lab"
    }
}

sealed interface StorageIntent {
    data object Refresh : StorageIntent

    data class SetAccount(
        val account: String,
    ) : StorageIntent

    data class SetValue(
        val value: String,
    ) : StorageIntent

    data class SetDataProtection(
        val enabled: Boolean,
    ) : StorageIntent

    /** Windows: the package store of an MSIX install instead of the Credential Manager. */
    data class SetPackageStore(
        val enabled: Boolean,
    ) : StorageIntent

    data class Run(
        val action: StorageAction,
    ) : StorageIntent
}

sealed interface StorageEvent {
    data class AvailabilityRead(
        val supported: Availability,
        val availability: SecureStorageAvailability?,
    ) : StorageEvent

    data class AccountChanged(
        val account: String,
    ) : StorageEvent

    data class ValueChanged(
        val value: String,
    ) : StorageEvent

    data class DataProtectionChanged(
        val enabled: Boolean,
    ) : StorageEvent

    data class PackageStoreChanged(
        val enabled: Boolean,
    ) : StorageEvent

    data class Started(
        val operation: StorageOperation,
    ) : StorageEvent

    data class Finished(
        val id: Int,
        val outcome: StorageOutcome,
        val millis: Long,
    ) : StorageEvent
}

/** Whether [outcome] is a finding: a self-test that did not pass, or a failure no store should give. */
fun StorageAction.isFindingIn(outcome: StorageOutcome): Boolean =
    when (outcome) {
        is StorageOutcome.Mismatch -> true
        is StorageOutcome.Failed -> outcome.error == null || outcome.error == SecureStorageError.Platform
        is StorageOutcome.Done, is StorageOutcome.Passed -> false
    }

object SecureStorageReducer : Reducer<SecureStorageState, StorageEvent> {
    override fun reduce(
        state: SecureStorageState,
        event: StorageEvent,
    ): SecureStorageState =
        when (event) {
            is StorageEvent.AvailabilityRead ->
                state.copy(
                    supported = event.supported,
                    availability = event.availability,
                )
            is StorageEvent.AccountChanged -> state.copy(account = event.account)
            is StorageEvent.ValueChanged -> state.copy(value = event.value)
            is StorageEvent.DataProtectionChanged -> state.copy(dataProtection = event.enabled)
            is StorageEvent.PackageStoreChanged -> state.copy(packageStore = event.enabled)
            is StorageEvent.Started -> state.copy(operations = state.operations.append(event.operation))
            is StorageEvent.Finished ->
                state.copy(
                    operations =
                        state.operations.replaceWhere({ it.id }, event.id) {
                            it.copy(outcome = event.outcome, millis = event.millis)
                        },
                )
        }
}
