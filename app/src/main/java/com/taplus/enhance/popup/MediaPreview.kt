package com.taplus.enhance.popup

import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.net.Uri
import android.os.Build
import android.widget.ImageView
import android.widget.VideoView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton

@Composable
internal fun MediaPreview(media: MediaCapture, modifier: Modifier) {
    val uri = remember(media.uri) { Uri.parse(media.uri) }
    if (uri.scheme != "content" || uri.authority.isNullOrEmpty()) {
        Box(modifier, contentAlignment = Alignment.Center) { Text("媒体链接不可用") }
    } else if (media.video) {
        VideoPreview(uri, modifier)
    } else {
        AnimatedPreview(uri, modifier)
    }
}

@Composable
private fun VideoPreview(uri: Uri, modifier: Modifier) {
    var player by remember { mutableStateOf<VideoView?>(null) }
    var ready by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }

    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            if (failed) {
                Text("无法播放视频")
            } else {
                AndroidView(
                    factory = { context ->
                        VideoView(context).apply {
                            setOnPreparedListener { ready = true }
                            setOnCompletionListener { playing = false }
                            setOnErrorListener { _, _, _ -> failed = true; true }
                            setVideoURI(uri)
                            player = this
                        }
                    },
                    modifier = Modifier.matchParentSize(),
                    onReset = null,
                    onRelease = { it.stopPlayback() },
                )
                if (!ready) CircularProgressIndicator()
            }
        }
        if (!failed) {
            TextButton(text = if (playing) "暂停" else "播放", enabled = ready, onClick = {
                player?.let {
                    if (playing) it.pause() else it.start()
                    playing = !playing
                }
            })
        }
    }
}

@Composable
private fun AnimatedPreview(uri: Uri, modifier: Modifier) {
    if (Build.VERSION.SDK_INT < 28) {
        Box(modifier, contentAlignment = Alignment.Center) { Text("此系统不支持动图预览") }
        return
    }
    val resolver = LocalContext.current.contentResolver
    var drawable by remember { mutableStateOf<AnimatedImageDrawable?>(null) }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(uri, resolver) {
        drawable = withContext(Dispatchers.IO) {
            try {
                ImageDecoder.decodeDrawable(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                    val size = info.size
                    val sample = (maxOf(size.width, size.height) - 1) / 1024 + 1
                    if (sample > 1) decoder.setTargetSampleSize(sample)
                } as? AnimatedImageDrawable
            } catch (_: Exception) {
                null
            }
        }
        loading = false
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        val animation = drawable
        when {
            animation != null -> AndroidView(
                factory = { context ->
                    ImageView(context).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        contentDescription = "动图预览"
                        setImageDrawable(animation)
                        animation.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                        animation.start()
                    }
                },
                modifier = Modifier.matchParentSize(),
                onReset = null,
                onRelease = { animation.stop(); it.setImageDrawable(null) },
            )
            loading -> CircularProgressIndicator()
            else -> Text("无法播放动图")
        }
    }
}
