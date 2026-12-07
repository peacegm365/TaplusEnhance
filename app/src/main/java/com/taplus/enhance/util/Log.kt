package com.taplus.enhance.util

import android.util.Log
import com.taplus.enhance.config.Config

object L {
    fun bind(c: android.content.Context) {}

    private fun full(t: String) = "${Config.TAG}/$t"

    fun d(t: String, msg: String) { Log.d(full(t), msg) }
    fun i(t: String, msg: String) { Log.i(full(t), msg) }
    fun w(t: String, msg: String) { Log.w(full(t), msg) }
    fun e(t: String, msg: String, err: Throwable? = null) { Log.e(full(t), msg, err) }
}