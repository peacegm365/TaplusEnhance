package com.taplus.enhance.hooks

import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import com.taplus.enhance.ui.GestureStore
import com.taplus.enhance.ui.PortalStorage
import com.taplus.enhance.ui.ShareCache
import com.taplus.enhance.util.L
import com.taplus.enhance.xposed.Runtime
import io.github.libxposed.api.XposedInterface

/** Supply a storage handle only to the module provider, including on cold reconnect. */
internal object PortalStorageHook {
    fun handle(ctx: Context) = Bundle().apply {
        putBinder(PortalStorage.CONNECT, Access(ctx.applicationContext))
    }

    fun install(api: XposedInterface, cl: ClassLoader) {
        val receive = cl.cls(PortalStorage.RECEIVER)?.method("onReceive", Context::class.java, Intent::class.java) ?: return
        api.hook(receive).intercept { chain ->
            val intent = chain.getArg(1) as? Intent
            if (intent?.action != PortalStorage.ACTION || !intent.getBooleanExtra(PortalStorage.CONNECT, false)) return@intercept chain.proceed()
            runCatching {
                val ctx = (chain.getArg(0) as Context).applicationContext
                checkNotNull(ctx.contentResolver.call(ShareCache.bridge, "connect", null, handle(ctx)))
            }.onFailure { L.w("Storage", "portal connection: ${it.javaClass.simpleName}") }
            null
        }
    }

    private class Access(private val app: Context) : Binder() {
        private val moduleUid = app.packageManager.getPackageUid("io.github.peacegm365.TaplusEnhance", 0)

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != PortalStorage.OPEN && code != PortalStorage.GESTURES) return super.onTransact(code, data, reply, flags)
            if (Runtime.retired || reply == null) return false
            if (getCallingUid() != moduleUid) throw SecurityException("Module access only")
            data.enforceInterface(PortalStorage.CONNECT)
            val argument = data.readString()
            val identity = clearCallingIdentity()
            try {
                if (code == PortalStorage.OPEN) {
                    val file = ShareCache.file(app, requireNotNull(argument))
                    val fd = try { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) }
                        catch (_: java.io.FileNotFoundException) { null }
                    reply.writeNoException()
                    reply.writeTypedObject(fd, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
                } else {
                    val result = GestureStore.access(app, argument)
                    reply.writeNoException()
                    reply.writeBundle(result)
                }
                return true
            } finally { restoreCallingIdentity(identity) }
        }
    }
}
