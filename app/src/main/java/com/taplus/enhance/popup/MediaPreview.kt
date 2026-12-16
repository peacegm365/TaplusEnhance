package com.taplus.enhance.popup

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.os.SystemClock
import android.graphics.drawable.AnimatedImageDrawable
import android.net.Uri
import android.os.Build
import android.widget.ImageView
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.awxkee.jxlcoder.JxlAnimatedImage
import com.awxkee.jxlcoder.JxlCoder
import com.radzivon.bartoshyk.avif.coder.AvifAnimatedDecoder
import com.radzivon.bartoshyk.avif.coder.Coder
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text

@Composable
internal fun MediaPreview(media: MediaCapture, modifier: Modifier, fallback: ImageBitmap? = null) {
    val uri = remember(media.uri) { Uri.parse(media.uri) }
    if (uri.scheme != "file" && (uri.scheme != "content" || uri.authority.isNullOrEmpty())) {
        Box(modifier, contentAlignment = Alignment.Center) { Text("媒体链接不可用") }
    } else if (media.video) {
        VideoPreview(uri, modifier)
    } else if (media.wxgf && media.previewGif == null) {
        FallbackPreview(fallback, modifier)
    } else if (media.mime == "image/apng") {
        AndroidView(
            factory = { context ->
                val drawable = apngDrawable(context.contentResolver, uri)
                ImageView(context).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    contentDescription = "动图预览"
                    setImageDrawable(drawable)
                    drawable.setLoopLimit(0)
                    drawable.start()
                }
            },
            modifier = modifier, onReset = null,
            onRelease = { (it.drawable as? android.graphics.drawable.Animatable)?.stop(); it.setImageDrawable(null) },
        )
    } else if (media.mime in sequenceFormats) {
        SequencePreview(media, uri, modifier, fallback)
    } else if (media.vector) {
        VectorPreview(uri, modifier, fallback)
    } else {
        AnimatedPreview(media, uri, modifier, fallback)
    }
}

// APNGDecoder seeks back to the start for every frame. The staged FileProvider stream cannot reset.
private fun apngDrawable(resolver: android.content.ContentResolver, uri: Uri) =
    com.github.penfeizhou.animation.apng.APNGDrawable(
        object : com.github.penfeizhou.animation.loader.ByteBufferLoader() {
            override fun getByteBuffer(): ByteBuffer {
                val fd = resolver.openFileDescriptor(uri, "r") ?: throw java.io.FileNotFoundException(uri.toString())
                return android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                    val channel = input.channel
                    channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0L, channel.size())
                }
            }
        },
    )

@Composable
private fun VideoPreview(uri: Uri, modifier: Modifier) {
    var ready by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }

    Box(modifier, contentAlignment = Alignment.Center) {
        if (failed) {
            Text("无法播放视频")
        } else {
            AndroidView(
                factory = { context ->
                    VideoView(context).apply {
                        setOnPreparedListener {
                            ready = true
                            // 捕获到的视频没有静态位图，直接自动循环播放。
                            seekTo(0)
                            start()
                        }
                        setOnCompletionListener {
                            seekTo(0)
                            start()
                        }
                        setOnErrorListener { _, _, _ -> failed = true; true }
                        setVideoURI(uri)
                    }
                },
                modifier = Modifier.matchParentSize(),
                onReset = null,
                onRelease = { it.stopPlayback() },
            )
            if (!ready) SheetLoadingIndicator()
        }
    }
}

@Composable
private fun FallbackPreview(bitmap: ImageBitmap?, modifier: Modifier) {
    if (bitmap != null) Image(bitmap, "选区预览", modifier)
    else Box(modifier, contentAlignment = Alignment.Center) { Text("预览不可用") }
}

@Composable
internal fun StaticPreview(media: MediaCapture, fallback: ImageBitmap?, modifier: Modifier) {
    val resolver = LocalContext.current.contentResolver
    val uri = remember(media) { Uri.parse(media.vectorPreviewUri ?: media.uri) }
    if (media.vector) {
        VectorPreview(uri, modifier, fallback, play = false)
        return
    }
    var bitmap by remember(media) { mutableStateOf<ImageBitmap?>(null) }
    var loading by remember(media) { mutableStateOf(true) }
    LaunchedEffect(media) {
        bitmap = withContext(Dispatchers.IO) { decodeStaticPreview(resolver, uri, media)?.asImageBitmap() }
        loading = false
    }
    if (loading && fallback == null) SheetLoadingIndicator() else FallbackPreview(bitmap ?: fallback, modifier)
}

private fun decodeStaticPreview(resolver: android.content.ContentResolver, uri: Uri, media: MediaCapture): Bitmap? {
    val gif = media.previewGif.takeIf { media.wxgf }
    return runCatching {
        if (Build.VERSION.SDK_INT >= 28) {
            val source = if (gif == null) ImageDecoder.createSource(resolver, uri)
                else ImageDecoder.createSource(ByteBuffer.wrap(gif))
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                val sample = (maxOf(info.size.width, info.size.height) - 1) / 2048 + 1
                if (sample > 1) decoder.setTargetSampleSize(sample)
            }
        } else (gif?.inputStream() ?: resolver.openInputStream(uri))?.use { android.graphics.BitmapFactory.decodeStream(it) }
    }.getOrNull() ?: if (media.mime !in sequenceFormats) null else runCatching {
        val bytes = requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() }
        if (media.mime == "image/jxl") JxlCoder.decodeSampled(bytes, 2048, 2048)
        else Coder().decodeSampled(bytes, 2048, 2048)
    }.getOrNull()
}

private val sequenceFormats = setOf("image/jxl", "image/avif", "image/heic", "image/heif")

/** Keep only the displayed frame and the one being decoded. Leaving the page closes the decoder. */
@Composable
private fun SequencePreview(media: MediaCapture, uri: Uri, modifier: Modifier, fallback: ImageBitmap?) {
    val context = LocalContext.current
    var frame by remember(uri) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(uri) { mutableStateOf(false) }
    LaunchedEffect(uri) {
        suspend fun play(count: Int, duration: (Int) -> Int, decode: (Int) -> Bitmap) {
            require(count > 1)
            var i = 0
            var next = 0L
            while (true) {
                val image = decode(i).asImageBitmap()
                delay((next - SystemClock.uptimeMillis()).coerceAtLeast(0L))
                withContext(Dispatchers.Main) { frame = image }
                next = SystemClock.uptimeMillis() + duration(i).coerceAtLeast(10)
                i = (i + 1) % count
            }
        }
        try {
            withContext(Dispatchers.IO) {
                if (media.mime == "image/heic" || media.mime == "image/heif") {
                    val decoder = com.taplus.inject.HeifSequence(context, uri)
                    try {
                        var previous = -1L
                        while (true) {
                            val bitmap = decoder.next()
                            if (bitmap == null) {
                                val tail = (decoder.durationUs - previous).coerceAtLeast(0L) / 1000L
                                if (tail > 0) delay(tail.coerceAtMost(1000L))
                                decoder.rewind()
                                previous = -1L
                                continue
                            }
                            val pts = decoder.presentationTimeUs
                            val image = bitmap.asImageBitmap()
                            val wait = if (previous < 0) 0L else (pts - previous).coerceAtLeast(0L) / 1000L
                            if (wait > 0) delay(wait.coerceAtMost(1000L))
                            withContext(Dispatchers.Main) { frame = image }
                            previous = pts
                        }
                    } finally { decoder.close() }
                } else {
                    val bytes = requireNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
                    if (media.mime == "image/jxl") {
                        JxlAnimatedImage(bytes).use { decoder ->
                            play(decoder.numberOfFrames, decoder::getFrameDuration) { decoder.getFrame(it, 1024, 1024) }
                        }
                    } else {
                        AvifAnimatedDecoder(bytes).use { decoder ->
                            play(decoder.getFramesCount(), decoder::getFrameDuration) { decoder.getScaledFrame(it, 1024, 1024) }
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } catch (_: LinkageError) {
            failed = true
        }
    }
    val image = frame
    when {
        failed -> AnimatedPreview(media, uri, modifier, fallback)
        image != null -> Image(image, "动图预览", modifier)
        else -> SheetLoadingIndicator()
    }
}

@Composable
private fun VectorPreview(uri: Uri, modifier: Modifier, fallback: ImageBitmap?, play: Boolean = true) {
    val context = LocalContext.current
    var composition by remember(uri) { mutableStateOf<Any?>(null) }
    var loading by remember(uri) { mutableStateOf(true) }
    LaunchedEffect(uri) {
        composition = withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { LottieHost.read(context, it) }
            }.getOrNull()
        }
        loading = false
    }
    val source = composition
    when {
        source != null -> AndroidView(
            factory = { LottieHost.create(it, source, play) }, modifier = modifier,
            onReset = null,
            onRelease = { it.javaClass.getMethod("cancelAnimation").invoke(it); it.setImageDrawable(null) },
        )
        loading -> SheetLoadingIndicator()
        else -> FallbackPreview(fallback, modifier)
    }
}

internal fun decodeCapturedAnimation(resolver: android.content.ContentResolver, uri: Uri, previewGif: ByteArray?): AnimatedImageDrawable? {
    if (Build.VERSION.SDK_INT < 28) return null
    return runCatching {
        val source = if (previewGif == null) ImageDecoder.createSource(resolver, uri)
            else ImageDecoder.createSource(ByteBuffer.wrap(previewGif))
        ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
            val size = info.size
            val sample = (maxOf(size.width, size.height) - 1) / 1024 + 1
            if (sample > 1) decoder.setTargetSampleSize(sample)
        } as? AnimatedImageDrawable
    }.getOrNull()
}

@Composable
private fun AnimatedPreview(media: MediaCapture, uri: Uri, modifier: Modifier, fallback: ImageBitmap?) {
    val previewGif = media.previewGif
    if (Build.VERSION.SDK_INT < 28) {
        FallbackPreview(fallback, modifier)
        return
    }
    val resolver = LocalContext.current.contentResolver
    var drawable by remember(uri, previewGif) { mutableStateOf<AnimatedImageDrawable?>(null) }
    var loading by remember(uri, previewGif) { mutableStateOf(true) }
    LaunchedEffect(uri, previewGif, resolver) {
        drawable = withContext(Dispatchers.IO) { decodeCapturedAnimation(resolver, uri, previewGif) }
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
            loading -> SheetLoadingIndicator()
            media.wxgf -> FallbackPreview(fallback, Modifier.matchParentSize())
            else -> StaticPreview(media, fallback, Modifier.matchParentSize())
        }
    }
}
