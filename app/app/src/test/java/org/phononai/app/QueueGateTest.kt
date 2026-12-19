package org.phononai.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class QueueGateTest {

    private fun awaitQueueDepth(gate: QueueGate, depth: Int) {
        val deadline = System.currentTimeMillis() + 2_000L
        while (System.currentTimeMillis() < deadline) {
            if (gate.state().queueDepth == depth) return
            Thread.sleep(5)
        }
        assertEquals(depth, gate.state().queueDepth)
    }

    @Test
    fun `second request queues, third is rejected with the wait estimate, retry succeeds`() {
        val clock = AtomicLong(1_000L)
        val gate = QueueGate(
            defaultEstimateMs = 30_000L,
            maxQueueWaitMs = 5_000L,
            clockMs = { clock.get() },
        )
        val first = gate.acquire() as QueueGate.Admission.Admitted
        assertFalse(first.queued)

        // Two concurrent requests: one active, one queued.
        val secondResult = AtomicReference<QueueGate.Admission?>()
        val secondStarted = CountDownLatch(1)
        val second = thread(name = "queue-test-second") {
            secondStarted.countDown()
            secondResult.set(gate.acquire())
        }
        assertTrue(secondStarted.await(1, TimeUnit.SECONDS))
        awaitQueueDepth(gate, 1)
        val state = gate.state()
        assertEquals(1, state.active)
        assertEquals(1, state.queueDepth)
        // 5 s of the active request elapsed; 25 s remain + 30 s for the queued
        // request ahead of a new arrival = 55 s estimate.
        clock.set(6_000L)
        assertEquals(55.0, gate.state().estimatedWaitSeconds, 0.001)

        // A third request beyond the limit is refused immediately.
        val third = gate.acquire() as QueueGate.Admission.Rejected
        assertEquals(55, third.retryAfterSeconds)
        assertEquals(55.0, third.estimatedWaitSeconds, 0.001)

        // Finishing the first request lets the queued second one run.
        clock.set(6_000L)
        first.lease.release()
        second.join(2_000L)
        assertFalse(second.isAlive)
        val secondAdmission = secondResult.get() as QueueGate.Admission.Admitted
        assertTrue(secondAdmission.queued)
        assertEquals(0, gate.state().queueDepth)
        assertEquals(1, gate.state().active)

        // A client that retries after the estimate succeeds once the slot frees.
        clock.set(9_000L)
        secondAdmission.lease.release()
        assertEquals(0, gate.state().active)
        val retry = gate.acquire() as QueueGate.Admission.Admitted
        assertFalse(retry.queued)
        retry.lease.release()
    }

    @Test
    fun `observed durations replace the baseline estimate`() {
        val clock = AtomicLong(0L)
        val gate = QueueGate(defaultEstimateMs = 30_000L, clockMs = { clock.get() })
        val first = gate.acquire() as QueueGate.Admission.Admitted
        clock.set(10_000L)
        first.lease.release()

        val second = gate.acquire() as QueueGate.Admission.Admitted
        clock.set(12_000L)
        // 10 s observed duration, 2 s elapsed: 8 s left for a new arrival.
        assertEquals(8.0, gate.state().estimatedWaitSeconds, 0.001)
        second.lease.release()
        clock.set(18_000L)
        val state = gate.state()
        assertEquals(0, state.queueDepth)
        assertEquals(0.0, state.estimatedWaitSeconds, 0.001)
    }

    @Test
    fun `a queued request does not wait forever on a stalled slot`() {
        val gate = QueueGate(
            defaultEstimateMs = 30_000L,
            maxQueueWaitMs = 50L,
            clockMs = { 0L },
        )
        val first = gate.acquire() as QueueGate.Admission.Admitted
        val result = AtomicReference<QueueGate.Admission?>()
        val thread = thread(name = "queue-test-timeout") { result.set(gate.acquire()) }
        thread.join(2_000L)
        assertFalse("queued request hung on a stalled slot", thread.isAlive)
        val rejected = result.get()
        assertNotNull(rejected)
        assertTrue(rejected is QueueGate.Admission.Rejected)
        rejected as QueueGate.Admission.Rejected
        assertTrue(rejected.retryAfterSeconds >= 1)
        first.lease.release()
    }
}
