package com.taplus.enhance.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import com.taplus.enhance.popup.MediaCapture
import com.taplus.enhance.popup.MediaPreview
import com.taplus.enhance.popup.MediaSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton

class MediaShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val incoming = intent
        val uri = runCatching {
            IntentCompat.getParcelableExtra(incoming, Intent.EXTRA_STREAM, Uri::class.java)
                ?: incoming.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
        }.getOrNull()
        if (incoming.action != Intent.ACTION_SEND || uri?.scheme != "content" ||
            checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) !=
            PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "来源应用没有提供可读取的原文件", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        setContent {
            var media by remember { mutableStateOf<MediaCapture?>(null) }
            var loading by remember { mutableStateOf(true) }
            LaunchedEffect(uri) {
                media = withContext(Dispatchers.IO) { MediaSource.read(this@MediaShareActivity, uri, incoming.type) }
                loading = false
            }
            PortalTheme {
                Column(
                    Modifier.fillMaxSize().safeDrawingPadding().padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                ) {
                    val file = media
                    when {
                        loading -> CircularProgressIndicator()
                        file == null -> Text("无法读取原文件")
                        else -> {
                            Text(file.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (file.video || file.animated) MediaPreview(file, Modifier.weight(1f).fillMaxWidth())
                            TextButton(text = "系统分享", onClick = {
                                MediaSource.chooser(file)?.let { chooser ->
                                    chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(componentName))
                                    runCatching { startActivity(chooser) }.onFailure {
                                        Toast.makeText(this@MediaShareActivity, "无法转发原文件", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            })
                        }
                    }
                }
            }
        }
    }
}