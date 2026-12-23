package com.tufein.switchrecomphelper.core.fs

import com.github.luben.zstd.ZstdInputStream
import com.tufein.switchrecomphelper.core.SwitchFormatException
import com.tufein.switchrecomphelper.core.io.RandomAccessSource
import java.io.BufferedInputStream
import java.io.InputStream

/**
 * One zstd stream: forward-only. A read behind the current position restarts decompression, so callers
 * should read in increasing order (the extractor sorts its work that way).
 */
internal class ZstdStreamSource(
    private val compressed: RandomAccessSource,
    override val size: Long,
    private val what: String = "data",
) : RandomAccessSource {
    private var stream: InputStream? = null
    private var pos = 0L
    private val skipBuf by lazy { ByteArray(1 shl 20) }

    private class SourceStream(val src: RandomAccessSource) : InputStream() {
        var p = 0L
        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = src.read(p, b, off, len)
            if (n <= 0) return -1
            p += n
            return n
        }
    }

    private fun reopen() {
        stream?.runCatching { close() }
        stream = ZstdInputStream(BufferedInputStream(SourceStream(compressed), 1 shl 20))
        pos = 0
    }

    @Synchronized
    override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
        if (position < 0 || position >= size) return -1
        if (stream == null || position < pos) reopen()
        val s = stream!!
        try {
            while (pos < position) {
                val n = s.read(skipBuf, 0, minOf(skipBuf.size.toLong(), position - pos).toInt())
                if (n <= 0) throw SwitchFormatException("$what is truncated (or corrupt)")
                pos += n
            }
            val want = minOf(length.toLong(), size - position).toInt()
            var done = 0
            while (done < want) {
                val n = s.read(dst, offset + done, want - done)
                if (n <= 0) break
                done += n
                pos += n
            }
            if (done == 0) throw SwitchFormatException("$what is truncated (or corrupt)")
            if (pos >= size) {
                // EOF: close now so a retained source holds no stream/buffer; a restart-read reopens.
                stream?.runCatching { close() }
                stream = null
            }
            return done
        } catch (e: java.io.IOException) {
            // zstd reports corrupt/truncated data as an IOException; make it a user-presentable error and force a clean restart
            stream?.runCatching { close() }
            stream = null
            throw SwitchFormatException("$what is corrupt or truncated (${e.message})")
        }
    }
}
