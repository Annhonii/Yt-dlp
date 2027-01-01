package com.annhonii.dhaara.engine

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference

/** The server's file no longer matches the partial file. The partial file is left untouched. */
class SourceChangedException(message: String) : IOException(message)

class PausedException : IOException("Paused")

private class HttpStatusException(val code: Int) : IOException("Server returned HTTP $code")

/**
 * Multi-connection, crash-safe downloader using only the JDK.
 *
 * Rules that keep the file safe:
 *  1. Progress is written to the state file only after the matching bytes are fsynced.
 *  2. The state file is replaced atomically, so it is never half written.
 *  3. A partial file that has progress is never truncated. If the server disagrees, we stop.
 *
 * Memory use is one [BUFFER]-sized array per connection.
 */
class SegmentedDownloader(
    private val target: File,
    /** Returns the download URL. `refresh = true` asks for a new one (links expire). */
    private val url: (refresh: Boolean) -> String,
    private val connections: Int = 4,
    private val chunkSize: Long = 4L * 1024 * 1024,
    private val headers: Map<String, String> = emptyMap(),
    /** Compare ETag / Last-Modified on resume. Turn off for CDNs that vary them per node. */
    private val checkValidator: Boolean = true,
    private val maxRetries: Int = 8,
    private val retryDelayMs: Long = 1000,
    private val cancelled: AtomicBoolean = AtomicBoolean(false),
    private val onProgress: (done: Long, total: Long) -> Unit = { _, _ -> },
) {
    private val part = File(target.path + ".part")
    private val stateFile = File(target.path + ".state")
    private val currentUrl = AtomicReference<String>()
    private val failure = AtomicReference<Throwable>()

    fun download() {
        if (target.exists()) {
            onProgress(target.length(), target.length())
            return
        }
        target.parentFile?.mkdirs()
        val probe = retrying { probe() }
        val saved = loadState()

        if (probe.total < 0) {
            if (saved != null && saved.done.any { it > 0 }) {
                throw SourceChangedException("Server stopped supporting resume. Partial file kept.")
            }
            downloadSingle()
            return
        }

        val state = if (saved != null && part.exists()) {
            if (saved.total != probe.total) {
                throw SourceChangedException("File size changed on server (${saved.total} -> ${probe.total}). Partial file kept.")
            }
            if (checkValidator && saved.validator.isNotEmpty() && probe.validator.isNotEmpty() &&
                saved.validator != probe.validator
            ) {
                throw SourceChangedException("File was modified on server. Partial file kept.")
            }
            saved
        } else {
            val count = ((probe.total + saved.orDefaultChunk() - 1) / saved.orDefaultChunk()).toInt()
            State(probe.total, saved.orDefaultChunk(), probe.validator, LongArray(count))
        }
        run(state)
    }

    private fun State?.orDefaultChunk() = this?.chunkSize ?: this@SegmentedDownloader.chunkSize

    private fun run(state: State) {
        RandomAccessFile(part, "rw").use { raf ->
            // If the part file was cut short by something else, redo only the affected chunks.
            val onDisk = raf.length()
            for (i in state.done.indices) {
                if (i * state.chunkSize + state.done[i] > onDisk) {
                    state.done[i] = (onDisk - i * state.chunkSize).coerceIn(0, state.done[i])
                }
            }
            if (onDisk < state.total) raf.setLength(state.total)
            val channel = raf.channel
            val done = AtomicLongArray(state.done)
            save(state, done, channel)

            val pending = ConcurrentLinkedQueue<Int>()
            for (i in state.done.indices) if (done.get(i) < state.length(i)) pending.add(i)

            val workers = List(minOf(connections, pending.size)) {
                Thread {
                    try {
                        while (!stopping()) {
                            val i = pending.poll() ?: break
                            fetchChunk(state, i, done, channel)
                        }
                    } catch (e: Throwable) {
                        failure.compareAndSet(null, e)
                    }
                }.apply { isDaemon = true; start() }
            }

            try {
                var lastSave = System.currentTimeMillis()
                while (workers.any { it.isAlive }) {
                    workers.firstOrNull { it.isAlive }?.join(250)
                    onProgress(done.sum(), state.total)
                    if (System.currentTimeMillis() - lastSave >= 1000) {
                        save(state, done, channel)
                        lastSave = System.currentTimeMillis()
                    }
                }
            } finally {
                // Never close the file while a worker may still be writing to it.
                if (workers.any { it.isAlive }) cancelled.set(true)
                workers.forEach { it.join() }
                save(state, done, channel)
            }

            if (cancelled.get()) throw PausedException()
            failure.get()?.let { throw it }
            if (done.sum() != state.total) throw IOException("Download incomplete")
            onProgress(state.total, state.total)
        }
        if (part.length() != state.total) throw IOException("Size check failed")
        move(part, target)
        stateFile.delete()
    }

    private fun stopping() = cancelled.get() || failure.get() != null

    private fun fetchChunk(state: State, i: Int, done: AtomicLongArray, channel: FileChannel) {
        val length = state.length(i)
        val buffer = ByteArray(BUFFER)
        var attempts = 0
        while (done.get(i) < length && !stopping()) {
            val before = done.get(i)
            val from = i * state.chunkSize + before
            val to = i * state.chunkSize + length - 1
            val used = currentUrl.get()
            try {
                val conn = open(used, "bytes=$from-$to")
                try {
                    val code = conn.responseCode
                    if (code == 200) throw SourceChangedException("Server ignored the resume request. Partial file kept.")
                    if (code != 206) throw HttpStatusException(code)
                    val range = parseContentRange(conn.getHeaderField("Content-Range"))
                        ?: throw IOException("Bad Content-Range")
                    if (range.first != from) throw IOException("Server sent the wrong byte range")
                    if (range.second != state.total) throw SourceChangedException("File size changed mid-download. Partial file kept.")

                    var position = from
                    conn.inputStream.use { input ->
                        while (position <= to && !stopping()) {
                            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), to - position + 1).toInt())
                            if (n < 0) break
                            val bytes = ByteBuffer.wrap(buffer, 0, n)
                            while (bytes.hasRemaining()) position += channel.write(bytes, position)
                            done.set(i, position - i * state.chunkSize)
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                if (done.get(i) < length && !stopping()) throw IOException("Connection closed early")
            } catch (e: SourceChangedException) {
                throw e
            } catch (e: IOException) {
                if (done.get(i) > before) attempts = 0
                if (++attempts > maxRetries) throw e
                if (e is HttpStatusException && e.code in EXPIRED) refresh(used)
                backoff(attempts)
            }
        }
    }

    /** Only one thread renews the link; the others reuse its result. */
    @Synchronized
    private fun refresh(stale: String) {
        if (currentUrl.get() == stale) currentUrl.set(url(true))
    }

    private class Probe(val total: Long, val validator: String)

    private fun probe(): Probe {
        if (currentUrl.get() == null) currentUrl.set(url(false))
        val used = currentUrl.get()
        val conn = open(used, "bytes=0-0")
        try {
            return when (val code = conn.responseCode) {
                206 -> {
                    val total = parseContentRange(conn.getHeaderField("Content-Range"))?.second ?: -1L
                    val etag = conn.getHeaderField("ETag")?.takeUnless { it.startsWith("W/") }
                    Probe(total, (etag ?: conn.getHeaderField("Last-Modified") ?: "").trim())
                }
                200 -> Probe(-1, "")
                else -> {
                    if (code in EXPIRED) refresh(used)
                    throw HttpStatusException(code)
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    /** For servers without range support. Resume is impossible there by protocol. */
    private fun downloadSingle() {
        val conn = open(currentUrl.get(), null)
        try {
            if (conn.responseCode != 200) throw HttpStatusException(conn.responseCode)
            val total = conn.contentLengthLong
            var count = 0L
            part.outputStream().use { out ->
                conn.inputStream.use { input ->
                    val buffer = ByteArray(BUFFER)
                    var lastReport = 0L
                    while (true) {
                        if (cancelled.get()) throw PausedException()
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        count += n
                        if (System.currentTimeMillis() - lastReport > 250) {
                            onProgress(count, total)
                            lastReport = System.currentTimeMillis()
                        }
                    }
                    out.fd.sync()
                }
            }
            if (total >= 0 && count != total) throw IOException("Connection closed early")
            move(part, target)
            onProgress(count, count)
        } finally {
            conn.disconnect()
        }
    }

    private fun open(address: String, range: String?): HttpURLConnection {
        val conn = URL(address).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 20_000
        conn.setRequestProperty("Accept-Encoding", "identity")
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        if (range != null) conn.setRequestProperty("Range", range)
        return conn
    }

    private fun <T> retrying(block: () -> T): T {
        var attempts = 0
        while (true) {
            if (cancelled.get()) throw PausedException()
            try {
                return block()
            } catch (e: IOException) {
                if (++attempts > maxRetries) throw e
                backoff(attempts)
            }
        }
    }

    private fun backoff(attempt: Int) {
        var left = minOf(retryDelayMs * (1L shl minOf(attempt - 1, 5)), 30_000L)
        while (left > 0 && !stopping()) {
            Thread.sleep(minOf(left, 100L))
            left -= 100
        }
    }

    private class State(val total: Long, val chunkSize: Long, val validator: String, val done: LongArray) {
        fun length(i: Int) = minOf(chunkSize, total - i * chunkSize)
    }

    private fun AtomicLongArray.sum(): Long {
        var s = 0L
        for (i in 0 until length()) s += get(i)
        return s
    }

    private fun save(state: State, done: AtomicLongArray, channel: FileChannel) {
        // Snapshot first, then fsync: the saved numbers can only lag behind the disk, never lead it.
        val snapshot = (0 until done.length()).joinToString(",") { done.get(it).toString() }
        channel.force(false)
        val tmp = File(stateFile.path + ".tmp")
        tmp.outputStream().use {
            it.write("v1\n${state.total}\n${state.chunkSize}\n${state.validator}\n$snapshot\n".toByteArray())
            it.fd.sync()
        }
        move(tmp, stateFile)
    }

    private fun loadState(): State? {
        if (!stateFile.exists()) return null
        return try {
            val lines = stateFile.readLines()
            require(lines[0] == "v1")
            val total = lines[1].toLong()
            val chunk = lines[2].toLong()
            val done = lines[4].split(",").map { it.toLong() }.toLongArray()
            require(chunk > 0 && done.size.toLong() == (total + chunk - 1) / chunk)
            State(total, chunk, lines[3], done)
        } catch (e: RuntimeException) {
            throw SourceChangedException("Resume data is unreadable. Partial file kept.")
        }
    }

    private fun move(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    private fun parseContentRange(value: String?): Pair<Long, Long>? {
        val m = Regex("""bytes (\d+)-\d+/(\d+)""").find(value ?: return null) ?: return null
        return m.groupValues[1].toLong() to m.groupValues[2].toLong()
    }

    private companion object {
        const val BUFFER = 64 * 1024
        val EXPIRED = setOf(403, 404, 410)
    }
}
