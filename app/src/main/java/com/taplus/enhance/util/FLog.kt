package com.taplus.enhance.util

import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import com.taplus.enhance.xposed.Runtime

/** 诊断日志异步合并写入，避免在弹窗首帧和动画期间同步访问 SettingsProvider。 */
object FLog {
    private const val KEY = "taplus_popup_diag"
    private val sb = StringBuilder()
    private val handler by lazy { Handler(HandlerThread("TaplusDiag").apply { start() }.looper) }
    private val flush = Runnable {
        val snapshot = synchronized(sb) { sb.toString() }
        runCatching {
            Runtime.ctx()?.let { Settings.Global.putString(it.contentResolver, KEY, snapshot) }
        }
    }

    fun w(tag: String, msg: String) {
        synchronized(sb) {
            sb.append("[$tag] $msg\n")
            if (sb.length > 3000) sb.delete(0, sb.length - 3000)
            handler.removeCallbacks(flush)
            handler.postDelayed(flush, 100L)
        }
    }

    fun clear() {
        synchronized(sb) {
            sb.setLength(0)
            handler.removeCallbacks(flush)
            handler.post(flush)
        }
    }
}
