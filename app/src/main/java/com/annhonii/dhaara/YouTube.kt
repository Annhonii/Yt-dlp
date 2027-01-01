package com.annhonii.dhaara

import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.StreamingService.LinkType
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.Stream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.VideoStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"
private const val PLAYLIST_LIMIT = 500

data class Item(val url: String, val title: String, val thumbnail: String?, val uploader: String)

data class Link(val title: String, val items: List<Item>, val isPlaylist: Boolean, val direct: Boolean = false)

/** The chosen streams. Keys stay the same when links expire, so a resume gets the same file. */
data class Plan(val videoKey: String?, val audioKey: String?, val container: String)

object YouTube {
    fun init() = NewPipe.init(HttpDownloader)

    fun resolve(input: String): Link {
        val url = Regex("""https?://\S+""").find(input)?.value ?: throw IOException("No link found")
        val host = URL(url).host.lowercase()
        if (!(host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com"))) {
            val name = URL(url).path.substringAfterLast('/').ifBlank { "download" }
            return Link(name, listOf(Item(url, name, null, host)), isPlaylist = false, direct = true)
        }
        // A watch link that carries "list=" means the user can have the whole playlist.
        val list = Regex("""[?&]list=([\w-]+)""").find(url)?.groupValues?.get(1)
        // "RD" lists are endless auto-mixes; treat those links as a single video.
        if (list != null && !list.startsWith("RD")) return playlist("https://www.youtube.com/playlist?list=$list")
        if (ServiceList.YouTube.getLinkTypeByUrl(url) == LinkType.PLAYLIST) return playlist(url)
        val info = StreamInfo.getInfo(ServiceList.YouTube, url)
        return Link(info.name, listOf(Item(url, info.name, info.thumbnails.best(), info.uploaderName ?: "")), false)
    }

    private fun playlist(url: String): Link {
        val info = PlaylistInfo.getInfo(ServiceList.YouTube, url)
        val all = ArrayList<StreamInfoItem>(info.relatedItems)
        var page = info.nextPage
        while (page != null && all.size < PLAYLIST_LIMIT) {
            val more = PlaylistInfo.getMoreItems(ServiceList.YouTube, url, page)
            all.addAll(more.items)
            page = if (more.hasNextPage()) more.nextPage else null
        }
        val items = all.take(PLAYLIST_LIMIT).map { Item(it.url, it.name, it.thumbnails.best(), it.uploaderName ?: "") }
        return Link(info.name, items, isPlaylist = true)
    }

    private fun List<Image>.best() = filter { it.height <= 360 }.maxByOrNull { it.height }?.url ?: firstOrNull()?.url

    fun info(url: String): StreamInfo = StreamInfo.getInfo(ServiceList.YouTube, url)

    private val Stream.usable get() = isUrl && deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP
    private val VideoStream.key get() = "$itag"
    private val AudioStream.key get() = "$itag|${audioTrackId ?: ""}"

    /** maxHeight = 0 means audio only. */
    fun plan(info: StreamInfo, maxHeight: Int): Plan {
        val videos = info.videoOnlyStreams.filter { it.usable && it.height <= maxHeight }
        // MP4 up to 1080p plays everywhere; above that YouTube mostly offers VP9 in WebM.
        val video = videos
            .filter { it.codec.orEmpty().startsWith("avc") || it.codec.orEmpty().startsWith("vp") }
            .maxWithOrNull(
                compareBy<VideoStream> { it.height }
                    .thenBy { it.fps }
                    .thenBy { it.codec.orEmpty().startsWith("avc") }
            )
        val webm = video != null && !video.codec.orEmpty().startsWith("avc")
        val audio = info.audioStreams
            .filter { it.usable && it.format?.suffix == if (webm) "webm" else "m4a" }
            .maxWithOrNull(
                compareBy<AudioStream> { it.audioTrackType == null || it.audioTrackType == AudioTrackType.ORIGINAL }
                    .thenBy { it.averageBitrate }
            )
        if (maxHeight == 0) {
            return Plan(null, audio?.key ?: throw IOException("No audio stream available"), "m4a")
        }
        if (video != null && audio != null) return Plan(video.key, audio.key, if (webm) "webm" else "mp4")
        // Fallback: a single file that already has sound.
        val muxed = info.videoStreams.filter { it.usable }.maxByOrNull { it.height }
            ?: throw IOException("No downloadable stream (live or restricted video?)")
        return Plan(muxed.key, null, muxed.format?.suffix ?: "mp4")
    }

    fun videoUrl(info: StreamInfo, key: String): String =
        (info.videoOnlyStreams + info.videoStreams).firstOrNull { it.usable && it.key == key }?.content
            ?: throw IOException("Same video quality not offered right now")

    fun audioUrl(info: StreamInfo, key: String): String =
        info.audioStreams.firstOrNull { it.usable && it.key == key }?.content
            ?: throw IOException("Same audio track not offered right now")
}

private object HttpDownloader : Downloader() {
    override fun execute(request: Request): Response {
        val conn = URL(request.url()).openConnection() as HttpURLConnection
        conn.requestMethod = request.httpMethod()
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("User-Agent", USER_AGENT)
        request.headers().forEach { (name, values) ->
            values.forEachIndexed { i, v ->
                if (i == 0) conn.setRequestProperty(name, v) else conn.addRequestProperty(name, v)
            }
        }
        request.dataToSend()?.let { body ->
            conn.doOutput = true
            conn.outputStream.use { it.write(body) }
        }
        try {
            val code = conn.responseCode
            if (code == 429) throw ReCaptchaException("YouTube asked for a captcha. Try later.", request.url())
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
            val headers = conn.headerFields.filterKeys { it != null }
            return Response(code, conn.responseMessage, headers, body, conn.url.toString())
        } finally {
            conn.disconnect()
        }
    }
}
