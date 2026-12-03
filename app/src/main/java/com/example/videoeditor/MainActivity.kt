package com.example.videoeditor

import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) { EditorScreen() }
            }
        }
    }
}

enum class Kind { VIDEO, IMAGE }

data class Item(
    val kind: Kind,
    val uri: Uri,
    val mime: String,
    val srcMs: Long,
    val startMs: Long,
    val endMs: Long
) {
    val lengthMs: Long get() = endMs - startMs
}

data class Music(val uri: Uri, val durationMs: Long)

private fun fmt(ms: Float): String {
    val s = ms / 1000f
    return "%d:%04.1f".format((s / 60).toInt(), s % 60)
}

private fun durationOf(context: Context, uri: Uri): Long {
    val r = MediaMetadataRetriever()
    return try {
        r.setDataSource(context, uri)
        r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
    } catch (e: Exception) {
        0L
    } finally {
        r.release()
    }
}

private fun loadBitmap(context: Context, uri: Uri): ImageBitmap? = try {
    val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
    context.contentResolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, opts)?.asImageBitmap()
    }
} catch (e: Exception) {
    null
}

private data class Found(val uri: Uri, val name: String, val mime: String)

private fun scanFolder(context: Context, tree: Uri, docId: String): List<Found> {
    val out = mutableListOf<Found>()
    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
    val cols = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE
    )
    context.contentResolver.query(childrenUri, cols, null, null, null)?.use { c ->
        while (c.moveToNext()) {
            val id = c.getString(0)
            val name = c.getString(1) ?: ""
            val mime = c.getString(2) ?: ""
            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                out.addAll(scanFolder(context, tree, id))
            } else {
                out.add(Found(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, mime))
            }
        }
    }
    return out
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val player = remember { ExoPlayer.Builder(context).build() }
    DisposableEffect(Unit) { onDispose { player.release() } }

    val items = remember { mutableStateListOf<Item>() }
    var sel by remember { mutableStateOf(-1) }
    var music by remember { mutableStateOf<Music?>(null) }
    var muteOriginal by remember { mutableStateOf(false) }
    var portrait by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("動画・画像を追加してください（複数選択OK）") }
    var exporting by remember { mutableStateOf(false) }

    fun select(i: Int) {
        sel = i
        val cur = items[i]
        if (cur.kind == Kind.VIDEO) {
            player.setMediaItem(MediaItem.fromUri(cur.uri))
            player.prepare()
        } else {
            player.pause()
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                val added = withContext(Dispatchers.IO) {
                    uris.mapNotNull { u ->
                        val type = context.contentResolver.getType(u) ?: ""
                        if (type.startsWith("image/")) {
                            Item(Kind.IMAGE, u, type, 10_000, 0, 3_000)
                        } else {
                            val d = durationOf(context, u)
                            if (d > 0) Item(Kind.VIDEO, u, type, d, 0, d) else null
                        }
                    }
                }
                items.addAll(added)
                if (sel < 0 && items.isNotEmpty()) select(0)
                status = "${items.size}個をタイムラインに追加しました"
            }
        }
    }

    val musicPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) {
            scope.launch {
                val d = withContext(Dispatchers.IO) { durationOf(context, u) }
                if (d > 0) {
                    music = Music(u, d)
                    status = "音楽を追加しました"
                } else {
                    status = "音楽を読み込めませんでした"
                }
            }
        }
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) {
            scope.launch {
                status = "フォルダを読み込み中…"
                val result = withContext(Dispatchers.IO) {
                    val files = scanFolder(context, tree, DocumentsContract.getTreeDocumentId(tree))
                        .sortedBy { it.name.lowercase() }
                    val newItems = files.mapNotNull { f ->
                        if (f.mime.startsWith("image/")) {
                            Item(Kind.IMAGE, f.uri, f.mime, 10_000, 0, 3_000)
                        } else if (f.mime.startsWith("video/")) {
                            val d = durationOf(context, f.uri)
                            if (d > 0) Item(Kind.VIDEO, f.uri, f.mime, d, 0, d) else null
                        } else null
                    }
                    val firstAudio = files.firstOrNull { it.mime.startsWith("audio/") }?.let { a ->
                        val d = durationOf(context, a.uri)
                        if (d > 0) Music(a.uri, d) else null
                    }
                    Pair(newItems, firstAudio)
                }
                items.addAll(result.first)
                if (music == null && result.second != null) music = result.second
                if (sel < 0 && items.isNotEmpty()) select(0)
                val audioNote = if (result.second != null) "、音楽は最初の1曲" else ""
                status = "フォルダから${result.first.size}個を追加しました$audioNote"
            }
        }
    }

    val cur = items.getOrNull(sel)
    val bmp by produceState<ImageBitmap?>(null, cur?.uri) {
        value = if (cur != null && cur.kind == Kind.IMAGE) {
            withContext(Dispatchers.IO) { loadBitmap(context, cur.uri) }
        } else null
    }
    val total = items.sumOf { it.lengthMs }

    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("かんたん動画編集", style = MaterialTheme.typography.titleLarge)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
            }) { Text("動画・画像を追加") }
            Button(onClick = { folderPicker.launch(null) }) { Text("フォルダから追加") }
        }
        if (music == null) {
            OutlinedButton(onClick = { musicPicker.launch(arrayOf("audio/*")) }) { Text("音楽を追加") }
        } else {
            OutlinedButton(onClick = { music = null }) { Text("音楽を外す") }
        }

        Box(Modifier.fillMaxWidth().height(220.dp)) {
            if (cur?.kind == Kind.IMAGE) {
                bmp?.let { Image(bitmap = it, contentDescription = null, modifier = Modifier.fillMaxSize()) }
            } else {
                AndroidView(
                    factory = { ctx -> PlayerView(ctx).also { it.player = player } },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        if (items.isNotEmpty()) {
            Text("タイムライン（合計 ${fmt(total.toFloat())}）　青=動画 緑=画像 橙=音楽")
            val dpPerSec = 14f
            Column(Modifier.horizontalScroll(rememberScrollState())) {
                Row {
                    items.forEachIndexed { i, item ->
                        val w = maxOf(36f, item.lengthMs / 1000f * dpPerSec).dp
                        Box(
                            Modifier
                                .width(w)
                                .height(44.dp)
                                .padding(end = 2.dp)
                                .border(if (i == sel) 3.dp else 0.dp, Color.Black)
                                .background(if (item.kind == Kind.VIDEO) Color(0xFF3F6BD9) else Color(0xFF2E9E6B))
                                .clickable { select(i) },
                            contentAlignment = Alignment.Center
                        ) { Text("${i + 1}", color = Color.White) }
                    }
                }
                music?.let { m ->
                    val mw = (minOf(m.durationMs, total) / 1000f * dpPerSec).dp
                    Box(
                        Modifier.padding(top = 4.dp).width(mw).height(24.dp).background(Color(0xFFD9822B)),
                        contentAlignment = Alignment.CenterStart
                    ) { Text(" ♪", color = Color.White) }
                }
            }
        }

        if (cur != null) {
            if (cur.kind == Kind.VIDEO) {
                Text("${sel + 1}番：使う範囲 ${fmt(cur.startMs.toFloat())}〜${fmt(cur.endMs.toFloat())}")
                RangeSlider(
                    value = cur.startMs.toFloat()..cur.endMs.toFloat(),
                    onValueChange = { r ->
                        items[sel] = cur.copy(startMs = r.start.toLong(), endMs = r.endInclusive.toLong())
                    },
                    valueRange = 0f..cur.srcMs.toFloat()
                )
            } else {
                Text("${sel + 1}番：画像の表示時間 ${fmt(cur.lengthMs.toFloat())}")
                Slider(
                    value = cur.endMs.toFloat(),
                    onValueChange = { items[sel] = cur.copy(endMs = it.toLong()) },
                    valueRange = 500f..10_000f
                )
            }
            Row {
                TextButton(enabled = sel > 0, onClick = {
                    val x = items.removeAt(sel)
                    items.add(sel - 1, x)
                    sel -= 1
                }) { Text("← 前へ") }
                TextButton(enabled = sel < items.size - 1, onClick = {
                    val x = items.removeAt(sel)
                    items.add(sel + 1, x)
                    sel += 1
                }) { Text("後ろへ →") }
                TextButton(onClick = {
                    items.removeAt(sel)
                    if (items.isEmpty()) {
                        sel = -1
                        player.clearMediaItems()
                    } else {
                        select(minOf(sel, items.size - 1))
                    }
                }) { Text("削除") }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = muteOriginal, onCheckedChange = { muteOriginal = it })
            Text("　元の動画の音を消す")
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = portrait, onCheckedChange = { portrait = it })
            Text("　縦向き(720x1280)で書き出す")
        }

        if (items.isNotEmpty()) {
            Button(
                enabled = !exporting,
                onClick = {
                    exporting = true
                    status = "書き出し中…"
                    exportAll(context, items.toList(), music, muteOriginal, portrait) { msg ->
                        status = msg
                        exporting = false
                    }
                }
            ) { Text("書き出す") }
        }
        Text(status)
    }
}

private fun exportAll(
    context: Context,
    items: List<Item>,
    music: Music?,
    muteOriginal: Boolean,
    portrait: Boolean,
    onDone: (String) -> Unit
) {
    val w = if (portrait) 720 else 1280
    val h = if (portrait) 1280 else 720
    val fit = Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT)
    val effects = Effects(emptyList(), listOf<Effect>(fit))

    val edited = items.map { item ->
        if (item.kind == Kind.VIDEO) {
            val cfg = MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(item.startMs)
                .setEndPositionMs(item.endMs)
                .build()
            val mi = MediaItem.Builder().setUri(item.uri).setClippingConfiguration(cfg).build()
            EditedMediaItem.Builder(mi).setRemoveAudio(muteOriginal).setEffects(effects).build()
        } else {
            val mi = MediaItem.Builder().setUri(item.uri).setMimeType(item.mime).build()
            EditedMediaItem.Builder(mi)
                .setDurationUs(item.lengthMs * 1000)
                .setFrameRate(30)
                .setEffects(effects)
                .build()
        }
    }

    val sequences = mutableListOf(EditedMediaItemSequence(edited))
    if (music != null) {
        val total = items.sumOf { it.lengthMs }
        val cfg = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(0)
            .setEndPositionMs(minOf(music.durationMs, total))
            .build()
        val mi = MediaItem.Builder().setUri(music.uri).setClippingConfiguration(cfg).build()
        sequences.add(EditedMediaItemSequence(listOf(EditedMediaItem.Builder(mi).setRemoveVideo(true).build())))
    }
    val composition = Composition.Builder(sequences).build()
    val out = File(context.cacheDir, "export_${System.currentTimeMillis()}.mp4")

    val transformer = Transformer.Builder(context)
        .addListener(object : Transformer.Listener {
            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                Thread { onDone(saveToMovies(context, out)) }.start()
            }
            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                onDone("失敗しました: ${exportException.message}")
            }
        })
        .build()
    transformer.start(composition, out.absolutePath)
}

private fun saveToMovies(context: Context, file: File): String {
    val values = ContentValues().apply {
        put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
        put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/VideoEditor")
    }
    val dest = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
        ?: return "保存先を作れませんでした"
    context.contentResolver.openOutputStream(dest)?.use { o -> file.inputStream().use { it.copyTo(o) } }
    file.delete()
    return "完了：Movies/VideoEditor に保存しました"
}
