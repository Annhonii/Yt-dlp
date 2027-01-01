@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package com.annhonii.dhaara

import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URL

private val QUALITIES = listOf(2160 to "4K", 1440 to "1440p", 1080 to "1080p", 720 to "720p", 480 to "480p", 360 to "360p", 0 to "Audio")

@Composable
fun DhaaraTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors, content = content)
}

@Composable
fun HomeScreen(shared: String?, onSharedUsed: () -> Unit) {
    val context = LocalContext.current
    val tasks by Downloads.tasks.collectAsState()
    val scope = rememberCoroutineScope()
    var text by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var link by remember { mutableStateOf<Link?>(null) }
    var deleting by remember { mutableStateOf<Task?>(null) }

    fun fetch() {
        if (busy || text.isBlank()) return
        busy = true
        error = ""
        scope.launch {
            try {
                link = withContext(Dispatchers.IO) { YouTube.resolve(text) }
            } catch (e: Exception) {
                error = e.message ?: "Could not read this link"
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(shared) {
        if (shared != null) {
            text = shared
            onSharedUsed()
            fetch()
        }
    }

    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        topBar = { LargeTopAppBar(title = { Text("Dhaara", fontWeight = FontWeight.Bold) }, scrollBehavior = scroll) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().padding(horizontal = 16.dp)) {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("YouTube video or playlist link") },
                singleLine = true,
                shape = RoundedCornerShape(28.dp),
                trailingIcon = {
                    IconButton(onClick = {
                        val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
                        clip?.getItemAt(0)?.coerceToText(context)?.let {
                            text = it.toString()
                            fetch()
                        }
                    }) { Icon(painterResource(R.drawable.ic_paste), "Paste") }
                },
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = ::fetch, enabled = !busy && text.isNotBlank(), modifier = Modifier.fillMaxWidth().height(56.dp)) {
                if (busy) CircularProgressIndicator(Modifier.size(24.dp)) else Text("Get video")
            }
            if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))

            LazyColumn(
                Modifier.weight(1f).padding(top = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                if (tasks.isEmpty()) item {
                    Text(
                        "Paste a link, or share a video from YouTube to Dhaara.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 32.dp),
                    )
                }
                items(tasks.asReversed(), key = { it.id }) { task ->
                    TaskCard(task, onDelete = { if (task.status == Status.DONE) Downloads.remove(task.id) else deleting = task })
                }
            }
        }
    }

    link?.let { found ->
        AddSheet(found, onDismiss = { link = null }) { items, height ->
            Downloads.add(items, height, found.direct)
            link = null
            text = ""
        }
    }

    deleting?.let { task ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete download?") },
            text = { Text("The partly downloaded data of this file will be removed.") },
            confirmButton = { TextButton(onClick = { Downloads.remove(task.id); deleting = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Keep") } },
        )
    }
}

@Composable
private fun AddSheet(link: Link, onDismiss: () -> Unit, onAdd: (List<Item>, Int) -> Unit) {
    var height by rememberSaveable { mutableIntStateOf(1080) }
    var selected by remember(link) { mutableStateOf(link.items.indices.toSet()) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxHeight(if (link.isPlaylist) 0.9f else 0.6f).padding(horizontal = 20.dp)) {
            Text(link.title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (link.isPlaylist) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${selected.size} of ${link.items.size} selected", Modifier.weight(1f))
                    TextButton(onClick = {
                        selected = if (selected.size == link.items.size) emptySet() else link.items.indices.toSet()
                    }) { Text(if (selected.size == link.items.size) "Clear" else "Select all") }
                }
            }
            if (!link.direct) {
                @Composable
                fun chip(value: Int, label: String) =
                    FilterChip(selected = height == value, onClick = { height = value }, label = { Text(label) })
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
                    QUALITIES.forEach { (value, label) -> chip(value, label) }
                }
            }
            LazyColumn(Modifier.weight(1f)) {
                items(link.items.size) { i ->
                    val item = link.items[i]
                    fun toggle() { selected = if (i in selected) selected - i else selected + i }
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = link.isPlaylist) { toggle() }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (link.isPlaylist) Checkbox(checked = i in selected, onCheckedChange = { toggle() })
                        Thumbnail(item.thumbnail)
                        Column(Modifier.padding(start = 12.dp)) {
                            Text(item.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(item.uploader, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                        }
                    }
                }
            }
            Button(
                onClick = { onAdd(link.items.filterIndexed { i, _ -> i in selected }, height) },
                enabled = selected.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp).height(56.dp),
            ) { Text("Download") }
        }
    }
}

@Composable
private fun TaskCard(task: Task, onDelete: () -> Unit) {
    val context = LocalContext.current
    val failed = task.status == Status.FAILED
    ElevatedCard(
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier.fillMaxWidth().clickable(enabled = task.status == Status.DONE) { open(context, task) },
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Thumbnail(task.thumbnail)
                Text(
                    task.title,
                    Modifier.weight(1f).padding(start = 12.dp),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (task.status == Status.RUNNING) {
                val modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
                if (task.total > 0) LinearWavyProgressIndicator(progress = { task.done.toFloat() / task.total }, modifier = modifier)
                else LinearWavyProgressIndicator(modifier = modifier)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    describe(task),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                when (task.status) {
                    Status.RUNNING, Status.QUEUED -> FilledTonalIconButton(onClick = { Downloads.pause(task.id) }) {
                        Icon(painterResource(R.drawable.ic_pause), "Pause")
                    }
                    Status.PAUSED, Status.FAILED -> FilledTonalIconButton(onClick = { Downloads.resume(task.id) }) {
                        Icon(painterResource(R.drawable.ic_play), "Resume")
                    }
                    Status.DONE -> Unit
                }
                IconButton(onClick = onDelete) { Icon(painterResource(R.drawable.ic_delete), "Delete") }
            }
        }
    }
}

private fun describe(t: Task) = when (t.status) {
    Status.RUNNING -> if (t.total > 0) "${t.stage} · ${size(t.done)} / ${size(t.total)} · ${size(t.speed)}/s" else t.stage.ifEmpty { t.message }
    Status.QUEUED -> t.message.ifEmpty { "Queued" }
    Status.PAUSED -> "Paused"
    Status.FAILED -> t.message
    Status.DONE -> "Saved in Download/Dhaara · tap to open"
}

private fun open(context: Context, task: Task) {
    val intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(Uri.parse(task.output), task.mime)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, "No app can open this file", Toast.LENGTH_SHORT).show()
    }
}

/** Small capped cache instead of an image library, to keep RAM low. */
private val thumbnails = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap) = value.byteCount
}

@Composable
private fun Thumbnail(url: String?) {
    val bitmap by produceState(url?.let { thumbnails.get(it) }, url) {
        if (url != null && value == null) value = withContext(Dispatchers.IO) {
            runCatching {
                val options = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.RGB_565
                    inSampleSize = 2
                }
                URL(url).openStream().use { BitmapFactory.decodeStream(it, null, options) }
            }.getOrNull()?.also { thumbnails.put(url, it) }
        }
    }
    val modifier = Modifier.size(width = 88.dp, height = 50.dp).clip(RoundedCornerShape(12.dp))
    val image = bitmap
    if (image != null) Image(image.asImageBitmap(), null, modifier, contentScale = ContentScale.Crop)
    else Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant))
}
