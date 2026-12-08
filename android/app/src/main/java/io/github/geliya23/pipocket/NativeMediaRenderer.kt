package io.github.geliya23.pipocket

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Main-thread-owned bitmap leases. No disk cache, inline decoding, URLs, or logging. */
class NativeMediaRenderer(private val loader: suspend (MediaRef) -> ByteArray) {
    private class Entry(val bitmap: Bitmap, var users: Int = 0, var cached: Boolean = false)
    class Lease internal constructor(val bitmap: Bitmap, private val releaseAction: () -> Unit) {
        private var released = false
        fun release() { if (!released) { released = true; releaseAction() } }
    }
    private val permits = Semaphore(2)
    private var liveBytes = 0L
    private var reservedBytes = 0L
    private var closed = false
    private val cache = object : LruCache<MediaRef, Entry>(16 * 1024 * 1024) {
        override fun sizeOf(key: MediaRef, value: Entry) = value.bitmap.allocationByteCount
        override fun entryRemoved(evicted: Boolean, key: MediaRef, old: Entry, new: Entry?) {
            old.cached = false
            recycleUnused(old)
        }
    }
    private fun recycleUnused(entry: Entry) {
        if (!entry.cached && entry.users == 0 && !entry.bitmap.isRecycled) {
            liveBytes -= entry.bitmap.allocationByteCount
            entry.bitmap.recycle()
        }
    }
    private fun lease(entry: Entry): Lease {
        entry.users++
        return Lease(entry.bitmap) { entry.users--; recycleUnused(entry) }
    }
    suspend fun acquire(ref: MediaRef): Lease = permits.withPermit {
        check(!closed && MediaProtocol.valid(ref))
        cache.get(ref)?.let { return@withPermit lease(it) }
        var decoded: Bitmap? = null
        var transferred = false
        var reservation = 0L
        try {
            val bytes = withContext(Dispatchers.IO) { loader(ref) }
            require(bytes.size.toLong() == ref.size && bytes.size.toLong() <= MediaProtocol.MAX_BYTES)
            val bounds = withContext(Dispatchers.Default) {
                ensureActive()
                require(MediaImagePolicy.signature(bytes) == ref.mimeType)
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                require(options.outMimeType == ref.mimeType)
                val sample = MediaImagePolicy.sampleSize(options.outWidth, options.outHeight)
                Triple(sample, (options.outWidth + sample - 1) / sample, (options.outHeight + sample - 1) / sample)
            }
            cache.get(ref)?.let { return@withPermit lease(it) }
            val needed = bounds.second.toLong() * bounds.third * 4
            if (liveBytes + reservedBytes + needed > 32L * 1024 * 1024) clear()
            require(liveBytes + reservedBytes + needed <= 32L * 1024 * 1024)
            reservation = needed
            reservedBytes += reservation
            withContext(Dispatchers.Default) {
                ensureActive()
                decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
                    inSampleSize = bounds.first; inPreferredConfig = Bitmap.Config.ARGB_8888; inScaled = false
                }) ?: throw IllegalArgumentException("图片无法解码")
                require(decoded!!.width in 1..MediaImagePolicy.MAX_EDGE && decoded!!.height in 1..MediaImagePolicy.MAX_EDGE)
                ensureActive()
            }
            currentCoroutineContext().ensureActive()
            check(!closed)
            cache.get(ref)?.let { return@withPermit lease(it) }
            val bitmap = requireNotNull(decoded)
            // Includes cached AND displayed-evicted bitmaps. Refuse rather than overcommit on a long viewport.
            require(bitmap.allocationByteCount <= reservation)
            val entry = Entry(bitmap)
            liveBytes += bitmap.allocationByteCount
            val result = lease(entry)
            entry.cached = true
            cache.put(ref, entry)
            transferred = true
            result
        } finally {
            reservedBytes -= reservation
            if (!transferred) decoded?.let { if (!it.isRecycled) it.recycle() }
        }
    }
    fun clear() { cache.evictAll() }
    fun close() { closed = true; clear() }
}
