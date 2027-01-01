package com.annhonii.dhaara.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.random.Random

/** Tiny HTTP server so that we can drop connections, expire links and change files. */
private class FakeServer(@Volatile var data: ByteArray) : AutoCloseable {
    private val socket = ServerSocket(0)
    @Volatile var ranges = true
    /** Close each response after this many bytes. */
    @Volatile var cutAfter = Int.MAX_VALUE
    /** Requests whose path differs from this get 403. */
    @Volatile var validPath = "/a"
    @Volatile var slowMs = 0L
    val served = AtomicLong()
    val base get() = "http://127.0.0.1:${socket.localPort}"

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (e: IOException) { break }
                thread(isDaemon = true) { try { serve(client) } catch (_: IOException) {} }
            }
        }
    }

    private fun serve(client: Socket): Unit = client.use {
        val reader = it.getInputStream().bufferedReader()
        val path = reader.readLine()?.split(" ")?.get(1) ?: return
        var range: String? = null
        while (true) {
            val line = reader.readLine()
            if (line.isNullOrEmpty()) break
            if (line.startsWith("Range:", true)) range = line.substringAfter("=").trim()
        }
        val out = it.getOutputStream()
        fun head(status: String, length: Int, extra: String = "") =
            out.write("HTTP/1.1 $status\r\nContent-Length: $length\r\nConnection: close\r\n$extra\r\n".toByteArray())

        if (path != validPath) return head("403 Forbidden", 0)
        val body = data
        var from = 0
        var to = body.size - 1
        if (ranges && range != null) {
            from = range!!.substringBefore("-").toInt()
            to = minOf(range!!.substringAfter("-").toInt(), body.size - 1)
            head("206 Partial Content", to - from + 1, "Content-Range: bytes $from-$to/${body.size}\r\n")
        } else {
            head("200 OK", body.size)
        }
        var sent = 0
        var position = from
        while (position <= to && sent < cutAfter) {
            val n = minOf(8192, to - position + 1, cutAfter - sent)
            out.write(body, position, n)
            served.addAndGet(n.toLong())
            position += n
            sent += n
            if (slowMs > 0) Thread.sleep(slowMs)
        }
        out.flush()
    }

    override fun close() = socket.close()
}

class SegmentedDownloaderTest {
    private val data = Random(7).nextBytes(3_000_000)
    private fun target() = File(kotlin.io.path.createTempDirectory("dl").toFile(), "video.mp4")

    private fun downloader(
        server: FakeServer,
        file: File,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        url: (Boolean) -> String = { server.base + "/a" },
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ) = SegmentedDownloader(
        file, url, connections = 4, chunkSize = 256 * 1024, retryDelayMs = 5,
        cancelled = cancelled, onProgress = onProgress,
    )

    private fun pauseHalfway(server: FakeServer, file: File) {
        val cancelled = AtomicBoolean(false)
        server.slowMs = 5
        try {
            downloader(server, file, cancelled) { done, total -> if (done > total / 3) cancelled.set(true) }.download()
        } catch (_: PausedException) {
        }
        server.slowMs = 0
        assertTrue(cancelled.get())
        assertTrue(File(file.path + ".part").exists())
        assertFalse(file.exists())
    }

    @Test fun downloadsExactBytes(): Unit = FakeServer(data).use { server ->
        val file = target()
        downloader(server, file).download()
        assertArrayEquals(data, file.readBytes())
        assertFalse(File(file.path + ".state").exists())
    }

    @Test fun survivesDroppedConnections(): Unit = FakeServer(data).use { server ->
        server.cutAfter = 50_000
        val file = target()
        downloader(server, file).download()
        assertArrayEquals(data, file.readBytes())
    }

    @Test fun resumesWithoutStartingOver(): Unit = FakeServer(data).use { server ->
        val file = target()
        pauseHalfway(server, file)
        server.served.set(0)
        downloader(server, file).download()
        assertArrayEquals(data, file.readBytes())
        assertTrue("re-downloaded ${server.served.get()}", server.served.get() < data.size * 3L / 4)
    }

    @Test fun renewsExpiredLink(): Unit = FakeServer(data).use { server ->
        val file = target()
        pauseHalfway(server, file)
        server.validPath = "/b"
        downloader(server, file, url = { fresh -> server.base + if (fresh) "/b" else "/a" }).download()
        assertArrayEquals(data, file.readBytes())
    }

    @Test fun keepsPartialFileWhenSourceChanges(): Unit = FakeServer(data).use { server ->
        val file = target()
        pauseHalfway(server, file)
        val part = File(file.path + ".part")
        val before = part.readBytes()
        server.data = Random(8).nextBytes(2_000_000)
        try {
            downloader(server, file).download()
            throw AssertionError("expected SourceChangedException")
        } catch (_: SourceChangedException) {
        }
        assertArrayEquals(before, part.readBytes())
    }

    @Test fun keepsPartialFileWhenRangesStopWorking(): Unit = FakeServer(data).use { server ->
        val file = target()
        pauseHalfway(server, file)
        val part = File(file.path + ".part")
        val before = part.readBytes()
        server.ranges = false
        try {
            downloader(server, file).download()
            throw AssertionError("expected SourceChangedException")
        } catch (_: SourceChangedException) {
        }
        assertArrayEquals(before, part.readBytes())
    }

    @Test fun handlesServerWithoutRanges(): Unit = FakeServer(data).use { server ->
        server.ranges = false
        val file = target()
        downloader(server, file).download()
        assertEquals(data.size.toLong(), file.length())
        assertArrayEquals(data, file.readBytes())
    }
}
