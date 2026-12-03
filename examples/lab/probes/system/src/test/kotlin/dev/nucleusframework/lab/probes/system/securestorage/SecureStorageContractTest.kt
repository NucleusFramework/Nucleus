package dev.nucleusframework.lab.probes.system.securestorage

import dev.nucleusframework.securestorage.SecureStorageError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SecureStorageContractTest {
    @Test
    fun `a mismatch or an unexplained failure is a finding, an expected refusal is not`() {
        assertTrue(StorageAction.SelfTest.isFindingIn(StorageOutcome.Mismatch("x")))
        assertTrue(StorageAction.Read.isFindingIn(StorageOutcome.Failed(null, "boom")))
        assertTrue(StorageAction.Read.isFindingIn(StorageOutcome.Failed(SecureStorageError.Platform, "boom")))
        // No Secret Service on a headless session: the API reporting it correctly.
        assertFalse(StorageAction.Write.isFindingIn(StorageOutcome.Failed(SecureStorageError.Unavailable, "no daemon")))
        assertFalse(StorageAction.SafeSelfTest.isFindingIn(StorageOutcome.Passed("ok")))
    }

    @Test
    fun `a finished operation fills in its own row only`() {
        val state =
            listOf(
                StorageEvent.Started(StorageOperation(1, 0, StorageAction.Write, "a")),
                StorageEvent.Started(StorageOperation(2, 0, StorageAction.Read, "a")),
                StorageEvent.Finished(2, StorageOutcome.Done("\"v\""), 4),
            ).fold(SecureStorageState(), SecureStorageReducer::reduce)
        assertNull(state.operations[0].outcome)
        assertEquals(StorageOutcome.Done("\"v\""), state.operations[1].outcome)
        assertEquals(4, state.operations[1].millis)
    }
}
