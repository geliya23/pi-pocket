package io.github.geliya23.pipocket

import org.junit.Assert.*
import org.junit.Test

class PocketApiMediaTest {
    @Test fun fixedMagicPolicyMatchesMediaDecoder() {
        val fixtures = listOf(
            byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()) to "image/jpeg",
            byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a) to "image/png",
            "RIFF0000WEBP".toByteArray(Charsets.US_ASCII) to "image/webp"
        )
        for ((bytes, mime) in fixtures) {
            assertEquals(mime, PocketApi.mediaMime(bytes))
            assertEquals(MediaImagePolicy.signature(bytes), PocketApi.mediaMime(bytes))
            for (length in 0 until bytes.size) assertNull(PocketApi.mediaMime(bytes.copyOf(length)))
        }
        assertNull(PocketApi.mediaMime("<html>not an image</html>".toByteArray()))
    }
}
