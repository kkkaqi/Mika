package com.wangzan101.mika.frontdesk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class DeskWriteFailuresTest {
    @Test fun sendConsumesOnlyItsOwnFailure() = runBlocking {
        val writes = DeskWriteFailures()
        writes.launch(this, "client", "c", "a") { throw IOException() }.join()
        assertFalse(writes.take("client", "c", "b"))
        assertTrue(writes.take("client", "c", "a"))
        assertFalse(writes.take("client", "c"))
    }

    @Test fun lateFailureWakesTheCorrectReaderAndIsDeliveredOnce() = runBlocking {
        val writes = DeskWriteFailures()
        val resume = CompletableDeferred<Unit>()
        val pending = writes.launch(this, "client", "c", "a") {
            resume.await()
            throw IOException()
        }
        assertFalse(writes.take("client", "c"))
        resume.complete(Unit)
        writes.changes("client", "c").first()
        pending.join()
        assertFalse(writes.take("another", "c"))
        assertFalse(writes.take("client", "other"))
        assertTrue(writes.take("client", "c"))
        assertFalse(writes.take("client", "c"))
    }
}
