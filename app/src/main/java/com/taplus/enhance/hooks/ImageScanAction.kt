package com.taplus.enhance.hooks

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Parcelable
import android.widget.Toast
import com.taplus.enhance.util.L

/** Launches image actions for the big card, keeping the scanner's bitmap independent of the card. */
internal object ImageScanAction {
    const val QR = 0
    const val OBJECT = 17
    private const val SCANNER = "com.xiaomi.scanner"
    private const val DESCRIPTOR = "com.xiaomi.scanner.IScannerInterface"

    fun launch(ctx: Context, code: Int, bitmap: () -> Bitmap?): Boolean {
        var snapshot: Bitmap? = null
        return runCatching {
            val image = bitmap()?.takeUnless { it.isRecycled }
                ?: return toast(ctx, "没有可识别的选区图片")
            // The scanner reads this binder after cancelTask has recycled the host bitmap.
            val copy = checkNotNull(image.copy(Bitmap.Config.ARGB_8888, false))
            snapshot = copy
            val detect = Bundle().apply {
                putBinder("image", ScanImage(copy))
                putInt("type", code)
            }
            ctx.startActivity(Intent("miui.intent.action.screenscanner").setPackage(SCANNER)
                .putExtra("detectBundle", detect).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrElse { error ->
            snapshot?.recycle()
            L.w("Popup", "image action launch failed: ${error.javaClass.simpleName}")
            toast(ctx, "无法打开小米扫一扫")
        }
    }

    private class ScanImage(private val bitmap: Bitmap) : Binder() {
        init { attachInterface(null, DESCRIPTOR) }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != IBinder.FIRST_CALL_TRANSACTION || reply == null) {
                return super.onTransact(code, data, reply, flags)
            }
            data.enforceInterface(DESCRIPTOR)
            reply.writeNoException()
            reply.writeInt(1)
            bitmap.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
            return true
        }
    }

    private fun toast(ctx: Context, text: String): Boolean {
        Toast.makeText(ctx, text, Toast.LENGTH_LONG).show()
        return false
    }
}
