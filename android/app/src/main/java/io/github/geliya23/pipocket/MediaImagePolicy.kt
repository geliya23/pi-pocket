package io.github.geliya23.pipocket

/** Pure validation shared with JVM tests. Sizes use Long arithmetic before multiplication. */
object MediaImagePolicy {
    const val MAX_EDGE = 2048
    const val MAX_SOURCE_PIXELS = 32_000_000L
    fun sampleSize(width: Int, height: Int): Int {
        require(width in 1..32768 && height in 1..32768 && width.toLong() * height <= MAX_SOURCE_PIXELS)
        var sample = 1
        while ((width + sample - 1) / sample > MAX_EDGE || (height + sample - 1) / sample > MAX_EDGE) sample *= 2
        return sample
    }
    fun signature(bytes: ByteArray): String? {
        fun at(i: Int) = bytes[i].toInt() and 255
        return when {
            bytes.size >= 3 && at(0) == 255 && at(1) == 216 && at(2) == 255 -> "image/jpeg"
            bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)) -> "image/png"
            bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
            else -> null
        }
    }
}
