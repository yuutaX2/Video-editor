package com.example.videoeditor

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.ui.PlayerView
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

private fun fmt(ms: Float): String {
    val s = (ms / 1000f)
    return "%d:%04.1f".format((s / 60).toInt(), s % 60)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen() {
    val context = LocalContext.current
    val player = remember { ExoPlayer.Builder(context).build() }
    DisposableEffect(Unit) { onDispose { player.release() } }

    var uri by remember { mutableStateOf<Uri?>(null) }
    var durationMs by remember { mutableStateOf(0L) }
    var range by remember { mutableStateOf(0f..1f) }
    var status by remember { mutableStateOf("動画を選んでください") }
    var exporting by remember { mutableStateOf(false) }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY && player.duration > 0 && player.duration != durationMs) {
                    durationMs = player.duration
                    range = 0f..durationMs.toFloat()
                }
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { picked ->
        if (picked != null) {
            uri = picked
            durationMs = 0
            player.setMediaItem(MediaItem.fromUri(picked))
            player.prepare()
            status = "範囲を決めて書き出せます"
        }
    }

    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("かんたん動画編集", style = MaterialTheme.typography.titleLarge)
        Button(onClick = {
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        }) { Text("動画を選ぶ") }

        AndroidView(
            factory = { ctx -> PlayerView(ctx).also { it.player = player } },
            modifier = Modifier.fillMaxWidth().height(240.dp)
        )

        if (durationMs > 0) {
            RangeSlider(
                value = range,
                onValueChange = { range = it },
                valueRange = 0f..durationMs.toFloat()
            )
            Text("開始 ${fmt(range.start)} / 終了 ${fmt(range.endInclusive)}")
            Button(
                enabled = !exporting && uri != null,
                onClick = {
                    exporting = true
                    status = "書き出し中…"
                    exportClip(context, uri!!, range.start.toLong(), range.endInclusive.toLong()) { msg ->
                        status = msg
                        exporting = false
                    }
                }
            ) { Text("トリミングして書き出す") }
        }
        Text(status)
    }
}

private fun exportClip(context: Context, src: Uri, startMs: Long, endMs: Long, onDone: (String) -> Unit) {
    val clip = MediaItem.ClippingConfiguration.Builder()
        .setStartPositionMs(startMs)
        .setEndPositionMs(endMs)
        .build()
    val item = MediaItem.Builder().setUri(src).setClippingConfiguration(clip).build()
    val edited = EditedMediaItem.Builder(item).build()
    val out = File(context.cacheDir, "export_${System.currentTimeMillis()}.mp4")

    val transformer = Transformer.Builder(context)
        .addListener(object : Transformer.Listener {
            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                onDone(saveToMovies(context, out))
            }
            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                onDone("失敗しました: ${exportException.message}")
            }
        })
        .build()
    transformer.start(edited, out.absolutePath)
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
