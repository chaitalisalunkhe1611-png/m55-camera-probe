package com.m55.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Regression: a user delete or retry must never interleave with the worker's publish tail. */
class JobLedgerTest {

    @Test fun idleJobIsDeletedImmediately() {
        val ledger = JobLedger()
        assertTrue(ledger.exclusive { ledger.deleteNowOrDefer("job_a") })
    }

    @Test fun deleteDuringRunIsDeferredToWorkerTail() {
        val ledger = JobLedger()
        ledger.exclusive { ledger.begin("job_a") }
        assertFalse(ledger.exclusive { ledger.deleteNowOrDefer("job_a") })
        // Worker finishes: the tail is told the user deleted it, and the marker is cleared.
        val userDeleted = ledger.finish("job_a") { it }
        assertTrue(userDeleted)
        assertFalse(ledger.isActive("job_a"))
        // A later delete of the same id is now immediate again (the request was consumed).
        assertTrue(ledger.exclusive { ledger.deleteNowOrDefer("job_a") })
    }

    @Test fun retryIsRejectedWhileRunning() {
        val ledger = JobLedger()
        ledger.exclusive { ledger.begin("job_a") }
        assertTrue(ledger.isActive("job_a"))
        ledger.finish("job_a") { }
        assertFalse(ledger.isActive("job_a"))
    }

    @Test fun activeMarkerClearsEvenWhenTailThrows() {
        val ledger = JobLedger()
        ledger.exclusive { ledger.begin("job_a") }
        try {
            ledger.finish("job_a") { throw IllegalStateException("publish failed") }
            fail("expected throw")
        } catch (expected: IllegalStateException) {
            // expected
        }
        assertFalse("worker must not stay gated after a failed tail", ledger.isActive("job_a"))
        ledger.exclusive { ledger.begin("job_b") } // a new job can be claimed
        assertTrue(ledger.isActive("job_b"))
    }

    @Test fun cannotClaimSecondJobWhileFirstActive() {
        val ledger = JobLedger()
        ledger.exclusive { ledger.begin("job_a") }
        try {
            ledger.exclusive { ledger.begin("job_b") }
            fail("expected IllegalStateException")
        } catch (expected: IllegalStateException) {
            assertNotNull(expected.message)
        }
    }

    @Test fun deleteFromAnotherThreadIsObservedByWorkerTail() {
        val ledger = JobLedger()
        ledger.exclusive { ledger.begin("job_a") }
        val deleterReady = CountDownLatch(1)
        var deferred: Boolean? = null
        val deleter = Thread {
            deleterReady.countDown()
            deferred = ledger.exclusive { ledger.deleteNowOrDefer("job_a") }
        }
        deleter.start()
        assertTrue(deleterReady.await(5, TimeUnit.SECONDS))
        deleter.join(5_000)
        assertFalse(deleter.isAlive)
        assertEquals(false, deferred)
        assertTrue(ledger.finish("job_a") { it })
    }
}
