package com.taplus.enhance.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.taplus.enhance.hooks.BackTapHook

class ScreenSelectionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
        sendBroadcast(Intent(BackTapHook.OPEN_SELECTION).setPackage("android")
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND))
    }
}
