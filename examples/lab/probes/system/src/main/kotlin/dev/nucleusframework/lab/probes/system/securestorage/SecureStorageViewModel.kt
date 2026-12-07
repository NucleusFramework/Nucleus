package dev.nucleusframework.lab.probes.system.securestorage

import androidx.lifecycle.ViewModel
import dev.nucleusframework.lab.core.Availability
import dev.nucleusframework.lab.core.commands.LabCommands
import dev.nucleusframework.lab.core.format.summary
import dev.nucleusframework.lab.core.mvi.MviViewModel
import dev.nucleusframework.lab.core.time.timedMillis
import dev.nucleusframework.lab.core.timeline.Severity
import dev.nucleusframework.lab.core.timeline.Timeline
import dev.nucleusframework.securestorage.SecretStoreOptions
import dev.nucleusframework.securestorage.SecureStorageException
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlin.coroutines.cancellation.CancellationException

@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
@Inject
class SecureStorageViewModel(
    private val gateway: SecureStorageGateway,
    commands: LabCommands,
    timeline: Timeline,
) : MviViewModel<SecureStorageState, StorageIntent, StorageEvent, Nothing>(
        SecureStorageState(),
        SecureStorageReducer,
        timeline,
        SecureStorageProbe.ID,
    ) {
    private var nextId = 1

    init {
        launch { refresh() }
        // nucleus-lab://probe/system.secureStorage?action=selftest (packageStore=true on Windows)
        onParams(commands) { params ->
            params.bool("packageStore")?.let { onIntent(StorageIntent.SetPackageStore(it)) }
            params.enum<StorageAction>("action")?.let { onIntent(StorageIntent.Run(it)) }
        }
    }

    private val options: SecretStoreOptions
        get() =
            SecretStoreOptions(
                macOsDataProtectionKeychain = state.value.dataProtection,
                windowsPackageStore = state.value.packageStore,
            )

    override suspend fun handle(intent: StorageIntent) {
        when (intent) {
            StorageIntent.Refresh -> refresh()
            is StorageIntent.SetAccount -> reduceSilently(StorageEvent.AccountChanged(intent.account))
            is StorageIntent.SetValue -> reduceSilently(StorageEvent.ValueChanged(intent.value))
            is StorageIntent.SetDataProtection -> {
                dispatch(StorageEvent.DataProtectionChanged(intent.enabled))
                refresh()
            }
            is StorageIntent.SetPackageStore -> {
                dispatch(StorageEvent.PackageStoreChanged(intent.enabled))
                refresh()
            }
            is StorageIntent.Run -> run(intent.action)
        }
    }

    private suspend fun refresh() {
        val event =
            try {
                val availability = gateway.availability(options)
                val supported =
                    if (availability.isAvailable) {
                        Availability.Available
                    } else {
                        Availability.Unavailable("${availability.error}${availability.message?.let { ": $it" } ?: ""}")
                    }
                StorageEvent.AvailabilityRead(supported, availability)
            } catch (e: LinkageError) {
                // A broken libnucleus_secure_storage: the probe reports it, the Lab stays up.
                StorageEvent.AvailabilityRead(Availability.Unavailable(e.summary), null)
            }
        dispatch(event)
    }

    private suspend fun run(action: StorageAction) {
        val id = nextId++
        val snapshot = state.value
        val options = options
        dispatch(StorageEvent.Started(StorageOperation(id, System.currentTimeMillis(), action, snapshot.account)))
        val (outcome, millis) =
            timedMillis {
                try {
                    perform(action, snapshot, options)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SecureStorageException) {
                    StorageOutcome.Failed(e.error, e.message ?: e.error.name)
                } catch (e: IllegalStateException) {
                    StorageOutcome.Mismatch(e.message ?: "self-test step failed")
                } catch (e: IllegalArgumentException) {
                    StorageOutcome.Failed(null, e.message ?: e.summary)
                } catch (e: Exception) {
                    StorageOutcome.Failed(null, e.summary)
                } catch (e: LinkageError) {
                    StorageOutcome.Failed(null, e.summary)
                }
            }
        dispatch(
            StorageEvent.Finished(id, outcome, millis),
            if (action.isFindingIn(outcome)) Severity.Error else Severity.Info,
        )
    }

    private suspend fun perform(
        action: StorageAction,
        snapshot: SecureStorageState,
        options: SecretStoreOptions,
    ): StorageOutcome =
        when (action) {
            StorageAction.Write -> {
                gateway.write(options, snapshot.account, snapshot.value)
                StorageOutcome.Done("stored ${snapshot.value.length} chars")
            }
            StorageAction.Read ->
                StorageOutcome.Done(gateway.read(options, snapshot.account)?.let { "\"$it\"" } ?: "no secret (null)")
            StorageAction.Delete ->
                StorageOutcome.Done(if (gateway.delete(options, snapshot.account)) "deleted" else "nothing to delete")
            StorageAction.SelfTest -> StorageOutcome.Passed(gateway.selfTest(options))
            StorageAction.SafeSelfTest -> StorageOutcome.Passed(gateway.safeSelfTest(options))
        }
}
