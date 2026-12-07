package io.github.geliya23.pipocket

import org.junit.Assert.*
import org.junit.Test

class AttachmentBudgetTest {
    private fun rejects(sizes: List<Long>) {
        try { AttachmentBudget.validate(sizes); fail("Expected invalid attachment budget") }
        catch (_: IllegalArgumentException) { }
    }
    @Test fun acceptsEmptyAndExactCombinedBudget() {
        AttachmentBudget.validate(emptyList())
        AttachmentBudget.validate(listOf(AttachmentBudget.MAX_BYTES))
        AttachmentBudget.validate(List(4) { AttachmentBudget.MAX_BYTES / 4 })
    }
    @Test fun rejectsCombinedOverflowEvenWhenEveryImageFits() {
        rejects(listOf(AttachmentBudget.MAX_BYTES / 2, AttachmentBudget.MAX_BYTES / 2, 1))
        rejects(listOf(AttachmentBudget.MAX_BYTES, AttachmentBudget.MAX_BYTES))
    }
    @Test fun rejectsTooManyImagesAndInvalidSizesWithoutOverflow() {
        rejects(List(5) { 1L })
        rejects(listOf(0)); rejects(listOf(-1)); rejects(listOf(Long.MAX_VALUE))
        rejects(listOf(AttachmentBudget.MAX_BYTES + 1))
    }
}
