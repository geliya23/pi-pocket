package io.github.geliya23.pipocket

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class UpdateStateMachineTest {
    @Test fun onePrimaryActionForEachJourneyPhase() {
        val expected = mapOf(
            UpdatePhase.IDLE to UpdateAction.CHECK, UpdatePhase.CURRENT to UpdateAction.CHECK,
            UpdatePhase.INSTALLED to UpdateAction.CHECK, UpdatePhase.AVAILABLE to UpdateAction.DOWNLOAD,
            UpdatePhase.READY to UpdateAction.INSTALL, UpdatePhase.PERMISSION_REQUIRED to UpdateAction.PERMISSION,
            UpdatePhase.AWAITING_CONFIRMATION to UpdateAction.CONTINUE_INSTALL,
            UpdatePhase.INSTALLING to UpdateAction.REFRESH, UpdatePhase.WAITING_CONNECTION to UpdateAction.RECOVER,
            UpdatePhase.CHECKING to UpdateAction.NONE, UpdatePhase.DOWNLOADING to UpdateAction.NONE,
            UpdatePhase.VERIFYING to UpdateAction.NONE, UpdatePhase.RECOVERING to UpdateAction.NONE,
            UpdatePhase.FAILED to UpdateAction.CHECK
        )
        assertEquals(UpdatePhase.entries.toSet(), expected.keys)
        expected.forEach { (phase, action) ->
            val state = UpdateState(phase = phase)
            assertEquals(phase.name, action, state.action)
            assertTrue(state.actionLabel.isNotBlank())
        }
    }
    @Test fun repeatedTapsCannotBeginConcurrentJourneyOperations() {
        for (phase in listOf(UpdatePhase.CHECKING, UpdatePhase.DOWNLOADING, UpdatePhase.VERIFYING, UpdatePhase.RECOVERING)) {
            val state = UpdateState(phase = phase)
            UpdateOperation.entries.forEach { assertNull("$phase blocks $it", UpdateTransitions.begin(state, it)) }
        }
        assertNull(UpdateTransitions.begin(UpdateState(phase = UpdatePhase.INSTALLING), UpdateOperation.INSTALL))
        assertNull(UpdateTransitions.begin(UpdateState(phase = UpdatePhase.AWAITING_CONFIRMATION), UpdateOperation.CHECK))
        assertNull(UpdateTransitions.begin(UpdateState(phase = UpdatePhase.READY), UpdateOperation.DOWNLOAD))
    }
    @Test fun permissionRoundTripPreservesVerifiedBytesAndVersion() {
        val ready = UpdateState(phase = UpdatePhase.READY, available = "1.2.3", downloadedBytes = 400, totalBytes = 400, releaseNotes = "Notes")
        val permission = ready.copy(phase = UpdatePhase.PERMISSION_REQUIRED)
        assertEquals(100, permission.progress)
        assertTrue(permission.ready)
        val installing = UpdateTransitions.begin(permission, UpdateOperation.INSTALL)!!
        assertEquals(UpdatePhase.INSTALLING, installing.phase)
        assertEquals(ready.available, installing.available)
        assertEquals(ready.downloadedBytes, installing.downloadedBytes)
        assertEquals(ready.releaseNotes, installing.releaseNotes)
        assertFalse(installing.ready)
    }
    @Test fun failuresOfferTheCorrectRecoveryWithoutLosingReleaseDetails() {
        val initial = UpdateState(phase = UpdatePhase.DOWNLOADING, available = "2.0.0", totalBytes = 1024, downloadedBytes = 256, releaseNotes = "Changes")
        for (retry in listOf(UpdateAction.CHECK, UpdateAction.DOWNLOAD, UpdateAction.INSTALL, UpdateAction.RECOVER)) {
            val failure = UpdateTransitions.failure(initial, "Safe failure", retry)
            assertEquals(UpdatePhase.FAILED, failure.phase)
            assertEquals(retry, failure.action)
            assertEquals("2.0.0", failure.available)
            assertEquals("Changes", failure.releaseNotes)
            assertFalse(failure.downloading)
            assertFalse(failure.checking)
            assertFalse(failure.ready)
        }
        assertEquals("重试下载", UpdateTransitions.failure(initial, "", UpdateAction.DOWNLOAD).actionLabel)
        assertEquals("重试安装", UpdateTransitions.failure(initial, "", UpdateAction.INSTALL).actionLabel)
    }
    @Test fun byteProgressIsDeterminateBoundedAndHandlesUnknownTotal() {
        assertEquals(0, UpdateState(downloadedBytes = 50, totalBytes = 0).progress)
        assertEquals(25, UpdateState(downloadedBytes = 50, totalBytes = 200).progress)
        assertEquals(0, UpdateState(downloadedBytes = -1, totalBytes = 200).progress)
        assertEquals(100, UpdateState(downloadedBytes = 201, totalBytes = 200).progress)
        assertEquals(99, UpdateState(downloadedBytes = 199, totalBytes = 200).progress)
    }
    @Test fun explicitContinueStartsOneNewInstallAttemptNotAnotherDownload() {
        val state = UpdateState(phase = UpdatePhase.AWAITING_CONFIRMATION, downloadedBytes = 700, totalBytes = 700)
        assertNull(UpdateTransitions.begin(state, UpdateOperation.DOWNLOAD))
        assertEquals(UpdatePhase.INSTALLING, UpdateTransitions.begin(state, UpdateOperation.INSTALL)!!.phase)
    }
    @Test fun operationGateReservesBeforeCoroutineLaunchAndReleasesForRetry() {
        val gate = UpdateOperationGate()
        val executor = Executors.newFixedThreadPool(8)
        val go = CountDownLatch(1)
        val accepted = AtomicInteger()
        try {
            val attempts = (1..32).map { executor.submit { go.await(); if (gate.acquire(UpdateOperation.DOWNLOAD)) accepted.incrementAndGet() } }
            go.countDown()
            attempts.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, accepted.get())
            assertTrue(gate.isActive())
            assertFalse(gate.acquire(UpdateOperation.CHECK))
            assertFalse(gate.acquire(UpdateOperation.INSTALL))
            gate.release()
            assertFalse(gate.isActive())
            assertTrue(gate.acquire(UpdateOperation.INSTALL))
        } finally { executor.shutdownNow() }
    }
}
