package com.taplus.enhance.ui

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.taplus.enhance.config.Config
import com.taplus.enhance.hooks.PortalStorageHook
import java.io.File
import java.io.FileNotFoundException
import java.io.OutputStream

/** Local staging always runs under the portal UID. Only an explicit copy/share needs a grant. */
internal object ShareCache {
    val bridge = Uri.parse("content://io.github.peacegm365.TaplusEnhance.share-cache")
    private val extensionPattern = Regex("[a-zA-Z0-9]{1,12}")
    private val cacheName = Regex("Taplus_[0-9]+[.][a-zA-Z0-9]{1,12}")
    private fun directory(ctx: Context): File {
        check(ctx.packageName == Config.HOST)
        return File(ctx.cacheDir, "taplus-share")
    }

    fun file(ctx: Context, name: String): File {
        require(cacheName.matches(name))
        val dir = directory(ctx)
        val file = File(dir, name)
        require(file.canonicalFile == File(dir.canonicalFile, name))
        return file
    }

    fun localFile(ctx: Context, uri: Uri): File? {
        if (uri.scheme != "file" || !uri.authority.isNullOrEmpty()) return null
        val name = uri.lastPathSegment?.takeIf(cacheName::matches) ?: return null
        return file(ctx, name).takeIf { it.absolutePath == uri.path }
    }

    fun stage(ctx: Context, extension: String, write: (OutputStream) -> Unit): Uri =
        stageCapture(ctx, extension, null, write)

    fun stageCapture(ctx: Context, extension: String, name: String?, write: (OutputStream) -> Unit): Uri {
        require(extensionPattern.matches(extension))
        if (name != null) require(name.length in 1..255 && name.none { it == '/' || it == '\\' || it.isISOControl() })
        val dir = directory(ctx)
        check(dir.isDirectory || dir.mkdirs() || dir.isDirectory)
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        dir.listFiles()?.forEach { if (cacheName.matches(it.name) && it.lastModified() < cutoff) it.delete() }
        val file = File.createTempFile("Taplus_", ".$extension", dir)
        try {
            file.outputStream().buffered().use(write)
            val uri = Uri.fromFile(file)
            return if (name == null) uri else uri.buildUpon().appendQueryParameter("displayName", name).build()
        } catch (error: Throwable) {
            file.delete()
            throw error
        }
    }

    fun discard(ctx: Context, uri: Uri) {
        localFile(ctx, uri)?.delete()
    }

    fun external(ctx: Context, uri: Uri): Uri {
        if (uri.scheme == "content") return uri
        val file = requireNotNull(localFile(ctx, uri))
        check(file.isFile && file.length() > 0)
        val publicUri = Uri.Builder().scheme("content").authority("io.github.peacegm365.TaplusEnhance.share")
            .appendPath("share").appendPath(file.name).encodedQuery(uri.encodedQuery).build()
        checkNotNull(ctx.contentResolver.call(bridge, "grant", publicUri.toString(), PortalStorageHook.handle(ctx)))
        return publicUri
    }

    fun sharedName(uri: Uri): String {
        val parts = uri.pathSegments
        require(uri.scheme == "content" && uri.authority == "io.github.peacegm365.TaplusEnhance.share" &&
            parts.size == 2 && parts[0] == "share" && cacheName.matches(parts[1]))
        return parts[1]
    }
}

/** Grant the portal one transferable read URI without copying the file into this app. */
class ShareCacheProvider : ContentProvider() {
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        check(callingPackage == Config.HOST && (method == "grant" || method == "connect"))
        PortalStorage.attach(requireNotNull(extras?.getBinder(PortalStorage.CONNECT)))
        if (method == "connect") return Bundle.EMPTY
        val uri = Uri.parse(requireNotNull(arg))
        ShareCache.sharedName(uri)
        val identity = Binder.clearCallingIdentity()
        try {
            requireNotNull(context).grantUriPermission(Config.HOST, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            return Bundle.EMPTY
        } finally { Binder.restoreCallingIdentity(identity) }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

/** Non-exported. Android checks the individual URI grant before delivering an external read. */
class SharedFileProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Read only")
        val name = ShareCache.sharedName(uri)
        return PortalStorage.open(requireNotNull(context), name) ?: throw FileNotFoundException(name)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val name = ShareCache.sharedName(uri)
        val supported = listOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val columns = projection?.filter { it in supported } ?: supported
        val cursor = MatrixCursor(columns.toTypedArray(), 1)
        val size = try { openFile(uri, "r").use { it.statSize } } catch (_: FileNotFoundException) { return cursor }
        cursor.addRow(columns.map { if (it == OpenableColumns.SIZE) size else uri.getQueryParameter("displayName") ?: name })
        return cursor
    }

    override fun getType(uri: Uri): String {
        val extension = ShareCache.sharedName(uri).substringAfterLast('.').lowercase()
        if (extension == "apng") return "image/apng"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
