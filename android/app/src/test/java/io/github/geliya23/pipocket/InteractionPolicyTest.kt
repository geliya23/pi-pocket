package io.github.geliya23.pipocket

import org.junit.Assert.*
import org.junit.Test

/** No sockets, Keystore or Android lifecycle: the interaction decisions are ordinary values. */
class InteractionPolicyTest {
    @Test fun prewrittenDraftDoesNotBlockFirstConfiguration() {
        assertFalse(SendPolicy.blocksConnectionChange(configured = false, sameConnection = false, hasDrafts = true, unresolved = false))
        assertTrue(SendPolicy.blocksConnectionChange(configured = true, sameConnection = false, hasDrafts = true, unresolved = false))
        assertTrue(SendPolicy.blocksConnectionChange(configured = true, sameConnection = false, hasDrafts = false, unresolved = true))
        assertFalse(SendPolicy.blocksConnectionChange(configured = true, sameConnection = true, hasDrafts = true, unresolved = true))
    }

    @Test fun draftAndUploadedImagesAreScopedByBothProjectAndSession() {
        val a = PersistedSession("project-a", "same-session", "draft A", "prompt", listOf(PendingImage("image-a", 100)))
        val b = PersistedSession("project-b", "same-session", "draft B", "follow_up", listOf(PendingImage("image-b", 200)))
        val store = DraftStore(listOf(a, b))
        assertEquals(a, store.get("project-a", "same-session"))
        assertEquals(b, store.get("project-b", "same-session"))
        assertTrue(store.get("project-a", "other-session").draftAttachments.isEmpty())
        assertEquals("", store.get("project-a", "other-session").draftText)
        store.put(a.copy(draftText = "latest typing"))
        val reloaded = DraftStore(store.all())
        assertEquals("latest typing", reloaded.get("project-a", "same-session").draftText)
        assertEquals(b, reloaded.get("project-b", "same-session"))
    }

    @Test fun ordinaryDraftsDoNotPreventSwitchButPendingDeliveryAndUploadsDo() {
        val box = OutboxEntry("id", "prompt", "text")
        assertFalse(SendPolicy.blocksSwitch(null, pendingCount = 0, uploading = false))
        assertTrue(SendPolicy.blocksSwitch(box, pendingCount = 1, uploading = false))
        assertTrue(SendPolicy.blocksSwitch(box.uncertain("lost"), pendingCount = 1, uploading = false))
        assertTrue(SendPolicy.blocksSwitch(null, pendingCount = 1, uploading = false))
        assertTrue(SendPolicy.blocksSwitch(null, pendingCount = 0, uploading = true))
        assertFalse(SendPolicy.blocksSwitch(box.resolve("id", true), pendingCount = 0, uploading = false))
    }

    @Test fun runningPromptConversionIsOneShotAndFollowUpHasDistinctIntent() {
        val preference = "prompt"
        assertEquals("steer", SendPolicy.effectiveType(preference, busy = true))
        assertEquals("prompt", SendPolicy.effectiveType(preference, busy = false))
        assertEquals("follow_up", SendPolicy.effectiveType("follow_up", busy = true))
        assertEquals("follow_up", SendPolicy.effectiveType("follow_up", busy = false))
        assertNull(SendPolicy.effectiveType("shell", busy = true))
        val attempt = OutboxEntry("id", "steer", "text", draftType = preference).uncertain("lost")
        assertEquals("prompt", OutboxEntry.from(attempt.persisted())?.draftType)
    }

    @Test fun reviewedReceivedDeliveryIsTerminalAndCanNeverRestore() {
        val sending = OutboxEntry("id", "prompt", "do once")
        assertFalse(sending.canRestoreAfterReview)
        val uncertain = sending.uncertain("lost")
        assertTrue(uncertain.canRestoreAfterReview)
        val received = uncertain.resolveAsAlreadyReceived()
        assertEquals(OutboxStatus.ACCEPTED, received.status)
        assertFalse(received.canRestoreAfterReview)
        assertFalse(received.unresolved)
        assertEquals(received, received.resolve("id", false))
        assertEquals(received, received.resolve("id", false, uncertain = true))
        assertEquals(received, received.uncertain("later disconnect"))
        assertTrue(sending.resolve("id", false).canRestoreAfterReview)
    }

    @Test fun acceptedReceiptAloneIsNotAnOldConnectionDraft() {
        val accepted = OutboxEntry("id", "prompt", "done").resolve("id", true)
        val store = DraftStore(listOf(PersistedSession("p", "s", outbox = accepted.persisted())))
        assertFalse(store.hasContent())
        store.put(store.get("p", "s").copy(draftText = "next"))
        assertTrue(store.hasContent())
    }

    @Test fun presentationDoesNotTreatNoticesAsGlobalHealthOrReceiptAsTaskCompletion() {
        val accepted = OutboxEntry("id", "prompt", "do once").resolve("id", true)
        val state = UiState(configured = true, connected = true, sessionId = "session",
            conversation = Conversation(busy = true), outbox = accepted, status = "图片上传失败")
        val ui = state.presentation
        assertEquals(ConnectionPresentation.CONNECTED, ui.connection)
        assertEquals(TaskPresentation.RUNNING, ui.task)
        assertEquals(DeliveryPresentation.ACCEPTED, ui.delivery)
        assertTrue(ui.canSendNow)
        assertFalse(ui.canRestoreAfterReview)
        assertEquals(ui, state.copy(status = "历史已同步").presentation)
        val blocked = state.copy(outbox = accepted.copy(status = OutboxStatus.UNCERTAIN), pendingCount = 2).presentation
        assertTrue(blocked.composerLocked)
        assertFalse(blocked.canSwitchSession)
        assertTrue(blocked.canResolveAsAlreadyReceived)
        assertEquals(2, blocked.pendingCommands)
    }
}
