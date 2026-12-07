package io.github.geliya23.pipocket

/** Counts actual encoded upload bytes, not original source dimensions or base64 RPC expansion. */
object AttachmentBudget {
    const val MAX_BYTES = 4L * 1024 * 1024
    const val MAX_IMAGES = 4
    fun validate(sizes: List<Long>) {
        require(sizes.size <= MAX_IMAGES) { "At most four images per prompt" }
        var total = 0L
        for (size in sizes) {
            require(size in 1..MAX_BYTES) { "Each resized image must be between 1 byte and 4 MiB" }
            require(size <= MAX_BYTES - total) { "Combined resized images exceed 4 MiB per prompt. Remove pending images or choose smaller images." }
            total += size
        }
    }
}
data class PendingImage(val id: String, val size: Long)
