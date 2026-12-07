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
)