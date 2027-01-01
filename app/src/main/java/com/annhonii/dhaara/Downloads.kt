package com.annhonii.dhaara

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.AtomicFile
import android.webkit.MimeTypeMap
import com.annhonii.dhaara.engine.PausedException
import com.annhonii.dhaara.engine.SegmentedDownloader
import com.annhonii.dhaara.engine.SourceChangedException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

enum class Status { QUEUED, RUNNING, PAUSED, FAILED, DONE }

data class Task(
    val id: String,
    val url: String,
    val title: String,
    val thumbnail: String?,
    val maxHeight: Int,
    val direct: Boolean,
    val status: Status = Status.QUEUED,
    val plan: Plan? = null,
    val stage: String = "",
    val done: Long = 0,
    val total: Long = 0,
    val speed: Long = 0,
    val message: String = "",
    val output: String? = null,
    val mime: String = "video/*",
    val retries: Int = 0,
    val notBefore: Long = 0,
)

/** Owns the queue. Every change to a task goes through here. */
object Downloads {
    private const val PARALLEL = 2
    private const val MAX_RETRIES = 40

    private lateinit var app: Context
    private lateinit var store: AtomicFile
    private val state = MutableStateFlow<List<Task>>(emptyList())
    val tasks = state.asStateFlow()
    private val running = HashMap<String, AtomicBoolean>()

    fun init(context: Context) {
        app = context.applicationContext
        store = AtomicFile(File(app.filesDir, "queue.json"))
        state.value = load()
    }

    private fun workDir(id: String) = File(app.getExternalFilesDir(null) ?: app.filesDir, "work/$id")

    fun hasWork() = state.value.any { it.status == Status.QUEUED || it.status == Status.RUNNING }

    @Synchronized
    fun add(items: List<Item>, maxHeight: Int, direct: Boolean) {
        state.value = state.value + items.map {
            Task(UUID.randomUUID().toString(), it.url, it.title, it.thumbnail, maxHeight, direct)
        }
        persist()
        startService()
    }

    @Synchronized
    fun pause(id: String) {
        running[id]?.set(true)
        change(id) { it.copy(status = Status.PAUSED, speed = 0, message = "") }
    }

    @Synchronized
    fun resume(id: String) {
        change(id) { it.copy(status = Status.QUEUED, message = "", retries = 0, notBefore = 0) }
        startService()
    }

    @Synchronized
    fun pauseAll() = state.value
        .filter { it.status == Status.QUEUED || it.status == Status.RUNNING }
        .forEach { pause(it.id) }

    @Synchronized
    fun remove(id: String) {
        val cancel = running[id]
        cancel?.set(true)
        state.value = state.value.filterNot { it.id == id }
        persist()
        // A running worker deletes its own folder once it has stopped writing.
        if (cancel == null) workDir(id).deleteRecursively()
    }

    fun startService() {
        try {
            app.startForegroundService(Intent(app, DownloadService::class.java))
        } catch (e: IllegalStateException) {
            // Not allowed from the background; the queue resumes when the app is opened.
        }
    }

    /** Called by the service about once a second. */
    @Synchronized
    fun schedule() {
        val now = System.currentTimeMillis()
        for (task in state.value) {
            if (running.size >= PARALLEL) break
            if (task.status != Status.QUEUED || task.id in running || task.notBefore > now) continue
            val cancel = AtomicBoolean(false)
            running[task.id] = cancel
            change(task.id) { it.copy(status = Status.RUNNING, message = "Preparing") }
            Thread { execute(task.id, cancel) }.start()
        }
    }

    private fun task(id: String) = state.value.firstOrNull { it.id == id }

    @Synchronized
    private fun change(id: String, save: Boolean = true, block: (Task) -> Task) {
        state.value = state.value.map { if (it.id == id) block(it) else it }
        if (save) persist()
    }

    private fun execute(id: String, cancel: AtomicBoolean) {
        try {
            process(id, cancel)
        } catch (e: PausedException) {
            // Status was already set by whoever paused it.
        } catch (e: Exception) {
            fail(id, cancel, e)
        } finally {
            synchronized(this) {
                running.remove(id)
                if (task(id) == null) workDir(id).deleteRecursively()
            }
        }
    }

    private fun fail(id: String, cancel: AtomicBoolean, e: Exception) {
        if (cancel.get()) return
        val reason = e.message ?: e.javaClass.simpleName
        change(id) {
            val permanent = e !is IOException || e is SourceChangedException ||
                "ENOSPC" in reason || it.retries >= MAX_RETRIES
            when {
                "ENOSPC" in reason -> it.copy(status = Status.FAILED, speed = 0, message = "Storage full. Free space, then resume.")
                permanent -> it.copy(status = Status.FAILED, speed = 0, message = reason)
                else -> it.copy(
                    status = Status.QUEUED,
                    speed = 0,
                    retries = it.retries + 1,
                    notBefore = System.currentTimeMillis() + 30_000,
                    message = "Retrying in 30s: $reason",
                )
            }
        }
    }

    private fun process(id: String, cancel: AtomicBoolean) {
        var task = task(id) ?: return
        val dir = workDir(id).apply { mkdirs() }
        var cached: StreamInfo? = null
        fun info(refresh: Boolean): StreamInfo = synchronized(dir) {
            if (refresh || cached == null) cached = YouTube.info(task.url)
            cached!!
        }

        val plan = task.plan ?: if (task.direct) {
            val ext = task.title.substringAfterLast('.', "bin").take(5)
            Plan("direct", null, ext)
        } else {
            YouTube.plan(info(false), task.maxHeight)
        }
        change(id) { it.copy(plan = plan) }
        task = task.copy(plan = plan)

        val finished = File(dir, "finished.${plan.container}")
        if (!finished.exists()) {
            val parts = ArrayList<File>()
            plan.videoKey?.let { key ->
                val file = File(dir, "video")
                fetch(id, if (plan.audioKey == null) "File" else "Video", file, cancel, task.direct) { refresh ->
                    if (task.direct) task.url else YouTube.videoUrl(info(refresh), key)
                }
                parts.add(file)
            }
            plan.audioKey?.let { key ->
                val file = File(dir, "audio")
                fetch(id, "Audio", file, cancel, false) { refresh -> YouTube.audioUrl(info(refresh), key) }
                parts.add(file)
            }
            if (cancel.get()) throw PausedException()
            if (task.direct || (parts.size == 1 && plan.audioKey == null)) {
                if (!parts[0].renameTo(finished)) throw IOException("Could not rename file")
            } else {
                change(id) { it.copy(stage = "Merging", done = 0, total = 0, speed = 0, message = "") }
                val temp = File(dir, "merging.${plan.container}")
                mux(parts, temp, plan.container, cancel)
                if (!temp.renameTo(finished)) throw IOException("Could not rename file")
                parts.forEach { it.delete() }
            }
        }

        change(id) { it.copy(stage = "Saving", done = 0, total = 0, speed = 0, message = "") }
        val mime = when {
            plan.videoKey == null -> "audio/mp4"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(plan.container) ?: "application/octet-stream"
        }
        val uri = publish(finished, fileName(task), mime, cancel)
        change(id) { it.copy(status = Status.DONE, output = uri.toString(), mime = mime, stage = "", message = "") }
        dir.deleteRecursively()
    }

    private fun fetch(
        id: String,
        stage: String,
        file: File,
        cancel: AtomicBoolean,
        direct: Boolean,
        url: (Boolean) -> String,
    ) {
        var markTime = System.currentTimeMillis()
        var markBytes = -1L
        var startBytes = -1L
        var speed = 0L
        SegmentedDownloader(
            target = file,
            url = url,
            headers = mapOf("User-Agent" to USER_AGENT),
            checkValidator = direct,
            cancelled = cancel,
            onProgress = { done, total ->
                val now = System.currentTimeMillis()
                if (markBytes < 0) markBytes = done
                if (startBytes < 0) startBytes = done
                if (now - markTime >= 1000) {
                    speed = (done - markBytes) * 1000 / (now - markTime)
                    markTime = now
                    markBytes = done
                }
                change(id, save = false) {
                    if (it.status != Status.RUNNING) it
                    else it.copy(stage = stage, done = done, total = total, speed = speed, message = "", retries = if (done > startBytes) 0 else it.retries)
                }
            },
        ).download()
    }

    private fun fileName(task: Task): String {
        val clean = task.title.replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), " ").trim().take(80).ifBlank { "video" }
        val ext = task.plan!!.container
        return if (clean.endsWith(".$ext", ignoreCase = true)) clean else "$clean.$ext"
    }

    /** Copies the finished file into the public Download/Dhaara folder. */
    private fun publish(file: File, name: String, mime: String, cancel: AtomicBoolean): Uri {
        val resolver = app.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Dhaara")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create file in Downloads")
        try {
            resolver.openOutputStream(uri)!!.use { out ->
                file.inputStream().use { input ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        if (cancel.get()) throw PausedException()
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                    }
                }
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    }

    private fun persist() {
        val json = JSONArray()
        state.value.forEach { t ->
            json.put(
                JSONObject()
                    .put("id", t.id).put("url", t.url).put("title", t.title).putOpt("thumbnail", t.thumbnail)
                    .put("maxHeight", t.maxHeight).put("direct", t.direct).put("status", t.status.name)
                    .put("message", t.message).putOpt("output", t.output).put("mime", t.mime)
                    .putOpt("videoKey", t.plan?.videoKey).putOpt("audioKey", t.plan?.audioKey)
                    .putOpt("container", t.plan?.container)
            )
        }
        val out = store.startWrite()
        try {
            out.write(json.toString().toByteArray())
            store.finishWrite(out)
        } catch (e: IOException) {
            store.failWrite(out)
        }
    }

    private fun load(): List<Task> {
        if (!store.baseFile.exists()) return emptyList()
        val json = JSONArray(String(store.readFully()))
        fun JSONObject.text(key: String) = if (has(key)) getString(key) else null
        return (0 until json.length()).map { i ->
            val o = json.getJSONObject(i)
            val saved = Status.valueOf(o.getString("status"))
            Task(
                id = o.getString("id"),
                url = o.getString("url"),
                title = o.getString("title"),
                thumbnail = o.text("thumbnail"),
                maxHeight = o.getInt("maxHeight"),
                direct = o.getBoolean("direct"),
                // Anything that was running when the app died continues from where it was.
                status = if (saved == Status.RUNNING) Status.QUEUED else saved,
                plan = o.text("container")?.let { Plan(o.text("videoKey"), o.text("audioKey"), it) },
                message = o.getString("message"),
                output = o.text("output"),
                mime = o.getString("mime"),
            )
        }
    }
}
