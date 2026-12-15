package com.taplus.enhance.popup

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * UI 与 Hook 之间的单一数据总线：
 * PopupHook 更新 [model]，ComposeView 里的 RecognitionSheet 直接观察它；
 * UI 动作经由 [onUiAction] 送回 PopupHook 执行宿主接口。
 * 相比旧的 companion static state，这让重复 show 时内容始终同步。
 */
object SheetBus {
    var model by mutableStateOf(SheetModel())
    var onUiAction: (String) -> Unit = {}
}

/** 长按抓到的原文件（视频/动图/文档），由重打包的 AES Bridge 导出后回传。 */
data class MediaCapture(
    val uri: String,
    val mime: String,
    val name: String,
    val video: Boolean,
    val animated: Boolean,
    val previewGif: ByteArray? = null,
    val vectorPreviewUri: String? = null,
) {
    // Owned by this pick only. A different capture must never inherit a previous export.
    @Volatile internal var conversion: com.taplus.enhance.hooks.AnimatedImageExport.Conversion? = null
    val vectorPreviewOnly: Boolean get() = mime == "application/vnd.taplus.vector-preview"
    val stillImage: Boolean get() = !animated && !video &&
        (mime.startsWith("image/") || vectorPreviewUri != null || vectorPreviewOnly)
    val wxgf: Boolean get() = name.endsWith(".wxgf", ignoreCase = true)
    val needsConversion: Boolean get() = !video && (wxgf || vector)
    /** Lottie/bodymovin JSON is rendered by the portal's player. */
    val vector: Boolean get() = animated && mime.equals("application/json", ignoreCase = true)

    // JPEG XL stills and animations share the same two signatures. Probe only staged JXL on the capture worker.
    internal fun resolveJxlFrames(context: android.content.Context): MediaCapture {
        if (mime != "image/jxl") return this
        val motion = runCatching {
            val bytes = context.contentResolver.openInputStream(android.net.Uri.parse(uri))?.use { it.readBytes() }
                ?: return this
            com.awxkee.jxlcoder.JxlAnimatedImage(bytes).use { it.numberOfFrames > 1 }
        }.getOrNull() ?: return this
        return if (motion == animated) this else copy(animated = motion)
    }
}
/** 唤醒传送门时抓到的控件树节点：弹窗列表里可以复制文字、单独导出图片。 */
data class LayoutNode(
    val path: String,
    val depth: Int,
    val type: String,
    val size: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val hasText: Boolean,
    val hasImage: Boolean,
    val text: String,
    val hasAnimation: Boolean = false,
)
