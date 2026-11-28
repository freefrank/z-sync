package com.z63.sync.sync

import com.z63.sync.ptp.Ptp
import com.z63.sync.ptp.PtpException
import com.z63.sync.ptp.PtpIpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reads one object in chunks and writes it out, with the network read and the storage write on
 * separate threads (a chunk is being fetched while the previous one is written).
 *
 * The camera allows one transaction at a time per connection, so this overlap is where the speed
 * comes from on a single link; [ParallelPolicy] adds more links when the camera accepts them.
 */
class Downloader(
    private val client: PtpIpClient,
    private val chunkSize: Int = DEFAULT_CHUNK,
    /** Session-wide flag: switch to Nikon GetPartialObjectEx after the standard op is refused. */
    private val useEx: AtomicBoolean = AtomicBoolean(false),
) {
    private class Buf(val data: ByteArray) { var len = 0 }

    /**
     * Download bytes [from, total) of [handle] into [out]. [onWritten] gets the new absolute
     * offset after every chunk reaches [out]; a failed call can be resumed from the last value.
     */
    suspend fun download(
        handle: Int,
        from: Long,
        total: Long,
        out: OutputStream,
        onWritten: (Long) -> Unit,
    ) = coroutineScope {
        val free = Channel<Buf>(POOL)
        repeat(POOL) { free.trySend(Buf(ByteArray(chunkSize))) }
        val full = Channel<Buf>(POOL)
        var failure: Throwable? = null

        launch(Dispatchers.IO) {
            var offset = from
            try {
                while (offset < total) {
                    ensureActive()
                    val want = minOf(chunkSize.toLong(), total - offset).toInt()
                    val buf = free.receive()
                    buf.len = 0
                    readChunk(handle, offset, want, buf)
                    if (buf.len == 0) throw java.io.IOException("相机返回空数据块 (offset=$offset)")
                    offset += buf.len
                    full.send(buf)
                }
            } catch (t: Throwable) {
                failure = t
            } finally {
                full.close()
            }
        }

        withContext(Dispatchers.IO) {
            var written = from
            for (buf in full) {
                out.write(buf.data, 0, buf.len)
                written += buf.len
                onWritten(written)
                free.trySend(buf)
            }
            out.flush()
        }
        failure?.let { throw it }
    }

    private suspend fun readChunk(handle: Int, offset: Long, want: Int, buf: Buf) {
        var busy = 0
        while (true) {
            try {
                buf.len = 0
                client.readPartial(handle, offset, want, useEx.get() || offset + want > 0xFFFFFFFFL) { b, o, l, _ ->
                    val n = minOf(l, buf.data.size - buf.len)
                    System.arraycopy(b, o, buf.data, buf.len, n)
                    buf.len += n
                }
                return
            } catch (e: PtpException) {
                when {
                    e.code == Ptp.RC_DEVICE_BUSY && busy < 40 -> { busy++; delay(250) }
                    // Some bodies refuse 0x101B in STA mode but accept Nikon's 64-bit variant.
                    !useEx.get() && (e.code == Ptp.RC_ACCESS_DENIED || e.code == Ptp.RC_OPERATION_NOT_SUPPORTED ||
                        e.code == Ptp.RC_GENERAL_ERROR) -> {
                        LogBook.w("dl", "GetPartialObject 被拒 (${Ptp.opName(e.code)})，改用 0x9431")
                        useEx.set(true)
                    }
                    else -> throw e
                }
            }
        }
    }

    companion object {
        /** 1 MiB: larger chunks are reported to make Nikon bodies drop Wi-Fi links. */
        const val DEFAULT_CHUNK = 1 shl 20
        private const val POOL = 4
    }
}
