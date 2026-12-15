package com.taplus.enhance.ui

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import android.util.AtomicFile
import com.taplus.enhance.config.Config
import org.json.JSONObject
import java.io.File

/** Keep the native launcher's existing ContentResolver contract. */
class HomeGestureProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        check(Binder.getCallingUid() == Process.SYSTEM_UID ||
            callingPackage in setOf("com.miui.home", "com.miui.securitycore", Config.HOST)) {
            "Unauthorized gesture configuration caller"
        }
        val change = when (method) {
            "load" -> null
            "set" -> requireNotNull(arg).let { if ('=' in it) it else "$it=${extras?.getString("value").orEmpty()}" }
            else -> error("Unknown gesture operation")
        }
        return PortalStorage.gestures(requireNotNull(context), change)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

/** Called only inside the portal, for both launcher and system shortcuts. */
internal object GestureStore {
    private val gestureKeys = listOf("SideSlideHold", "NavLongPress", "NavDoubleClick")
    private val shortcutKeys = listOf("back_double_tap", "back_triple_tap", "long_press_power_key")
    private val allKeys = gestureKeys + shortcutKeys
    private val delayKey = Config.SIDE_SLIDE_DELAY
    private fun portalAction(value: String?) = value == "TaplusPortal" || value == "TaplusIntentBall" ||
        value == "launch_taplus_enhance"

    private fun readValue(ctx: Context, key: String): String? = when (key) {
        "SideSlideHold" -> Settings.Global.getString(ctx.contentResolver, key)
        "NavLongPress", "NavDoubleClick", "back_double_tap", "back_triple_tap" ->
            Settings.Secure.getString(ctx.contentResolver, key)
        "long_press_power_key" -> Settings.System.getString(ctx.contentResolver, key)
        else -> null
    }

    @Synchronized
    fun access(ctx: Context, change: String?): Bundle {
        check(ctx.packageName == Config.HOST)
        val file = AtomicFile(File(ctx.filesDir, "home-gestures.json"))
        val exists = file.baseFile.exists()
        val data = if (exists) JSONObject(file.readFully().toString(Charsets.UTF_8)) else {
            JSONObject().apply {
                allKeys.forEach { key -> readValue(ctx, key)?.takeIf(::portalAction)?.let { put(key, it) } }
            }
        }
        if (change != null) {
            val key = change.substringBefore('=')
            require(key in allKeys || key == delayKey)
            val value = change.substringAfter('=')
            if (key == delayKey) {
                val delay = value.toIntOrNull()
                require(delay != null && delay in Config.SIDE_SLIDE_CHOICES)
                data.put(key, delay)
            } else if (portalAction(value)) data.put(key, value) else data.remove(key)
        }
        if (!exists || change != null) {
            val out = file.startWrite()
            try { out.write(data.toString().toByteArray()); file.finishWrite(out) }
            catch (error: Throwable) { file.failWrite(out); throw error }
        }
        return Bundle().apply {
            allKeys.forEach { putString(it, data.optString(it).takeIf(String::isNotEmpty)) }
            putInt(delayKey, Config.sideSlideDelay(data.optInt(delayKey, Config.SIDE_SLIDE_DEFAULT)))
        }
    }
}
