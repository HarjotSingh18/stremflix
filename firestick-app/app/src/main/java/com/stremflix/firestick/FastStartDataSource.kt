package com.stremflix.firestick

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException

/**
 * Serves the prefetched MKV header, Cues seek table and first seconds of video directly from RAM,
 * then seamlessly spills over to the upstream OkHttpDataSource on the warm keep-alive connection.
 */
@OptIn(UnstableApi::class)
class FastStartDataSource(
    private val upstream: DataSource,
    private val lookup: (String, Long) -> StreamLinks.PreparedStream? = { url, pos -> StreamLinks.resolvePrepared(url, pos) }
) : DataSource {

    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val lookup: (String, Long) -> StreamLinks.PreparedStream? = { url, pos -> StreamLinks.resolvePrepared(url, pos) }
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = FastStartDataSource(upstreamFactory.createDataSource(), lookup)
    }

    internal class SliceState(
        val buf: ByteArray,
        var offset: Int,
        var memRemaining: Int,
        var totalRemaining: Long,
        val spilloverPos: Long
    ) {
        fun readInto(dst: ByteArray, dstOff: Int, len: Int): Int {
            if (memRemaining <= 0) return 0
            val toCopy = minOf(len, memRemaining)
            System.arraycopy(buf, offset, dst, dstOff, toCopy)
            offset += toCopy
            memRemaining -= toCopy
            if (totalRemaining != C.LENGTH_UNSET.toLong()) totalRemaining -= toCopy
            return toCopy
        }
    }

    companion object {
        internal fun matchSlice(prepared: StreamLinks.PreparedStream, pos: Long, reqLen: Long): SliceState? {
            if (prepared.totalLength <= 0L) return null
            val (bufStart, buf) = listOf(0L to prepared.headBytes, prepared.tailOffset to prepared.tailBytes, prepared.startOffset to prepared.startBytes)
                .firstNotNullOfOrNull { (start, bytes) -> bytes?.takeIf { start >= 0L && pos in start until start + it.size }?.let { start to it } } ?: return null
            val inBufOff = (pos - bufStart).toInt()
            val avail = buf.size - inBufOff
            val logicalTotal = if (reqLen != C.LENGTH_UNSET.toLong()) {
                minOf(reqLen, (prepared.totalLength - pos).coerceAtLeast(0L))
            } else {
                (prepared.totalLength - pos).coerceAtLeast(0L)
            }
            val memRem = minOf(avail.toLong(), logicalTotal).toInt()
            return SliceState(buf, inBufOff, memRem, logicalTotal, pos + memRem)
        }
    }

    private var activeUri: Uri? = null
    private var upstreamOpen = false
    private var slice: SliceState? = null
    private var spilloverSpec: DataSpec? = null
    private var prepared: StreamLinks.PreparedStream? = null

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        close()
        val raw = dataSpec.uri.toString()
        val prepared = if (raw.startsWith("http", ignoreCase = true)) lookup(raw, dataSpec.position) else null
        val targetUri = Uri.parse(prepared?.resolvedUrl ?: raw)
        activeUri = targetUri
        val resolvedSpec = dataSpec.withUri(targetUri)

        val matched = prepared?.let { matchSlice(it, dataSpec.position, dataSpec.length) }
        if (matched != null) {
            slice = matched
            this.prepared = prepared
            spilloverSpec = resolvedSpec
            return matched.totalRemaining
        }

        upstreamOpen = true
        return upstream.open(resolvedSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0

        // 1) Serve from prefetched RAM slice first (0ms latency!)
        val s = slice
        if (s != null && s.memRemaining > 0) {
            return s.readInto(buffer, offset, length)
        }

        // 2) If RAM slice exhausted, check if logical request is done or spill over seamlessly to upstream HTTP
        if (s != null) {
            slice = null
            if (s.totalRemaining == 0L) return C.RESULT_END_OF_INPUT
            // The bytes that follow may be in RAM too (header, then the first seconds of video)
            prepared?.let { matchSlice(it, s.spilloverPos, s.totalRemaining) }?.let {
                slice = it
                return it.readInto(buffer, offset, length)
            }
            val baseSpec = spilloverSpec ?: return C.RESULT_END_OF_INPUT
            val nextLen = if (baseSpec.length != C.LENGTH_UNSET.toLong()) s.totalRemaining else C.LENGTH_UNSET.toLong()
            val nextSpec = baseSpec.buildUpon()
                .setPosition(s.spilloverPos)
                .setLength(nextLen)
                .build()
            upstreamOpen = true
            val opened = upstream.open(nextSpec)
            if (opened == 0L) return C.RESULT_END_OF_INPUT
        }

        if (!upstreamOpen) return C.RESULT_END_OF_INPUT
        return upstream.read(buffer, offset, length)
    }

    override fun getUri(): Uri? = if (upstreamOpen) upstream.uri ?: activeUri else activeUri

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (upstreamOpen) upstream.responseHeaders else emptyMap()

    @Throws(IOException::class)
    override fun close() {
        slice = null
        spilloverSpec = null
        prepared = null
        activeUri = null
        if (upstreamOpen) {
            upstreamOpen = false
            upstream.close()
        }
    }
}
