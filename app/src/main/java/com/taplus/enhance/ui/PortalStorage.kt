package com.taplus.enhance.ui

import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import com.taplus.enhance.config.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The module forwards launcher settings and granted reads to the portal. No file data lives here. */
internal object PortalStorage {
    const val RECEIVER = "com.miui.contentextension.text.ContentCatcherReceiver"
    const val ACTION = "miui.intent.action.contentcatcher"
    const val CONNECT = "com.taplus.enhance.STORAGE"
    const val OPEN = IBinder.FIRST_CALL_TRANSACTION
    const val GESTURES = OPEN + 1
    @Volatile private var remote: IBinder? = null
    @Volatile private var pending: CountDownLatch? = null

    // Called by the authenticated provider on a separate Binder thread. Do not
    // take connect's lock here – the first reader may be waiting for us.
    fun attach(handle: IBinder) {
        remote = handle
        pending?.countDown()
    }

    // Only readers reopening a grant after process death and cold gesture
    // requests need a broadcast. A share registers the handle before granting.
    @Synchronized private fun connect(ctx: Context): IBinder? {
        remote?.takeIf { it.isBinderAlive }?.let { return it }
        val ready = CountDownLatch(1)
        pending = ready
        try {
            remote?.takeIf { it.isBinderAlive }?.let { return it }
            ctx.sendBroadcast(Intent(ACTION).setClassName(Config.HOST, RECEIVER)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND).putExtra(CONNECT, true))
            if (!ready.await(2, TimeUnit.SECONDS)) return null
            return remote
        } finally { pending = null }
    }

    private fun <T> request(ctx: Context, code: Int, argument: String?, read: (Parcel) -> T?): T? {
        val identity = Binder.clearCallingIdentity()
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            val target = connect(ctx) ?: return null
            data.writeInterfaceToken(CONNECT)
            data.writeString(argument)
            if (!target.transact(code, data, reply, 0)) {
                remote = null
                return null
            }
            reply.readException()
            return read(reply)
        } finally {
            data.recycle()
            reply.recycle()
            Binder.restoreCallingIdentity(identity)
        }
    }

    fun open(ctx: Context, name: String): ParcelFileDescriptor? = request(ctx, OPEN, name) {
        it.readTypedObject(ParcelFileDescriptor.CREATOR)
    }

    fun gestures(ctx: Context, change: String?): Bundle? = request(ctx, GESTURES, change) { it.readBundle() }
}
