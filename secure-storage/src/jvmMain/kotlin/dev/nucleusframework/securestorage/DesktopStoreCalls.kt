package dev.nucleusframework.securestorage

import dev.nucleusframework.core.runtime.Platform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** `-Dnucleus.secureStorage.promptTimeoutSeconds=<n>`: how long a Linux call may wait for the user. */
internal const val PROMPT_TIMEOUT_PROPERTY = "nucleus.secureStorage.promptTimeoutSeconds"
private const val DEFAULT_PROMPT_TIMEOUT_SECONDS = 120L
private const val MILLIS_PER_SECOND = 1_000L

/**
 * Runs the blocking native calls one at a time, off the caller's thread: the stores block (D-Bus
 * round trips, keychain prompts), the Windows Credential Manager does not order concurrent calls
 * on one credential, and two prompts at once would confuse the user.
 *
 * On Linux a call is also bounded by a prompt timeout ([PROMPT_TIMEOUT_PROPERTY], 120 s by
 * default): long enough to type a keyring password, short enough that a prompt nobody will ever
 * see does not hang the app. gnome-keyring can leave an unlock prompt without its Completed
 * signal when several processes unlock at once (mitya57/secretstorage#33), and secret-service
 * waits for it with no limit. A call past the timeout fails with
 * [SecureStorageError.Unavailable]; its thread, stuck in native code, is abandoned with the
 * connection it uses, and the next call runs on a new thread over a new connection. A write
 * abandoned that way (or by a cancelled caller) may still complete; a secret it reads later is
 * wiped. `-Dnucleus.secureStorage.promptTimeoutSeconds=0` waits without limit.
 */
internal object DesktopStoreCalls {
    private val mutex = Mutex()
    private val threadIds = AtomicInteger()

    @Volatile
    private var executor: ExecutorService = newExecutor()

    /** The bound of one call, in milliseconds ([Long.MAX_VALUE] outside Linux, or when set to 0). */
    val timeoutMillis: Long by lazy {
        val seconds = System.getProperty(PROMPT_TIMEOUT_PROPERTY)?.toLongOrNull()?.takeIf { it >= 0 }
        when {
            Platform.Current != Platform.Linux || seconds == 0L -> Long.MAX_VALUE
            else -> (seconds ?: DEFAULT_PROMPT_TIMEOUT_SECONDS) * MILLIS_PER_SECOND
        }
    }

    suspend fun <T> run(block: () -> T): T {
        requireLoaded()
        return mutex.withLock {
            val current = executor
            val future = CompletableFuture.supplyAsync({ block() }, current)
            val outcome =
                try {
                    withTimeoutOrNull(timeoutMillis) { Completed(future.await()) }
                } catch (e: CancellationException) {
                    // The native call goes on; a secret it returns later has nobody to go to.
                    wipeWhenDone(future)
                    throw e
                }
            // Not `outcome?.value ?: …`: a call that returned null (no secret) did not time out.
            if (outcome == null) {
                wipeWhenDone(future)
                abandon(current)
                throw timedOut()
            }
            outcome.value
        }
    }

    private fun requireLoaded() {
        if (!NativeSecureStorageBridge.isLoaded) {
            throw SecureStorageException(
                SecureStorageError.Unsupported,
                "The nucleus_secure_storage native library is unavailable",
            )
        }
    }

    private fun timedOut() =
        SecureStorageException(
            SecureStorageError.Unavailable,
            "The secret store did not answer within ${timeoutMillis / MILLIS_PER_SECOND} s " +
                "(a prompt nobody can see or answer?). Raise -D$PROMPT_TIMEOUT_PROPERTY if users need longer.",
        )

    /** Wipes the secret an abandoned call returns, whenever it returns. */
    private fun wipeWhenDone(future: CompletableFuture<*>) {
        future.whenComplete { value, _ -> (value as? ByteArray)?.fill(0) }
    }

    /** Leaves [stuck] to its native call and moves the next calls to a new thread and connection. */
    private fun abandon(stuck: ExecutorService) {
        executor = newExecutor()
        stuck.shutdown()
        NativeSecureStorageBridge.reset()
    }

    private fun newExecutor(): ExecutorService =
        Executors.newSingleThreadExecutor { task ->
            Thread(task, "nucleus-secure-storage-${threadIds.incrementAndGet()}").apply { isDaemon = true }
        }

    /** Tells a call that returned `null` apart from one that timed out. */
    private class Completed<T>(
        val value: T,
    )
}
