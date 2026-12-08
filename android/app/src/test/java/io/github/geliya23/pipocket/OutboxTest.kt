package io.github.geliya23.pipocket

import org.junit.Assert.*
import org.junit.Test

class OutboxTest {
    private fun sending() = OutboxEntry("command-1", "prompt", "Keep my draft", listOf("image-1"), listOf(123L))

    @Test fun onlyMatchingExplicitResponseCanResolve() {
        val entry = sending()
        assertEquals(entry, entry.resolve("other-command", true))
        assertEquals(entry, entry.resolve("command-1", null))
        assertEquals(OutboxStatus.ACCEPTED, entry.resolve("command-1", true, "queued").status)
        assertEquals("queued", entry.resolve("command-1", true, "queued").reason)
        val ambiguous = entry.resolve("command-1", false, uncertain = true)
        assertEquals(OutboxStatus.UNCERTAIN, ambiguous.status)
        assertEquals("Keep my draft", ambiguous.text)
        assertTrue(ambiguous.reason.contains("无法确认"))
    }

    @Test fun rejectionKeepsTextAndAttachments() {
        val entry = sending().resolve("command-1", false)
        assertEquals(OutboxStatus.REJECTED, entry.status)
        assertEquals("Keep my draft", entry.text)
        assertEquals(listOf(PendingImage("image-1", 123L)), entry.pendingImages())
    }

    @Test fun disconnectNeverMeansRejectedOrAutomaticallyResendable() {
        val uncertain = sending().uncertain("connection lost")
        assertEquals(OutboxStatus.UNCERTAIN, uncertain.status)
        assertEquals("Keep my draft", uncertain.text)
        assertEquals(OutboxStatus.ACCEPTED, uncertain.resolve("command-1", true).status)
        val accepted = sending().resolve("command-1", true)
        assertEquals(accepted, accepted.uncertain("later disconnect"))
    }

    @Test fun persistedEntryRoundTripsWithoutLosingDraft() {
        val original = sending().uncertain("check history")
        assertEquals(original, OutboxEntry.from(original.persisted()))
        assertEquals(original.attachmentIds, OutboxEntry.from(original.persisted())?.attachmentIds)
    }

    @Test fun invalidOrOversizedStoredOutboxIsRejected() {
        val stored = sending().persisted()
        assertNull(OutboxEntry.from(stored.copy(type = "bash")))
        assertNull(OutboxEntry.from(stored.copy(status = "unknown")))
        assertNull(OutboxEntry.from(stored.copy(attachmentSizes = emptyList())))
        assertNull(OutboxEntry.from(stored.copy(attachmentSizes = listOf(5L * 1024 * 1024))))
        assertNull(OutboxEntry.from(stored.copy(text = "x".repeat(256 * 1024 + 1))))
    }
}
