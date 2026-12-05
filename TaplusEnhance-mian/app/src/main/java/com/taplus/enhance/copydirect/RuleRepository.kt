package com.taplus.enhance.copydirect

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

internal object RuleRepository {
    private const val REPO = "peacegm365/TaplusEnhance-modules"
    private const val API = "https://api.github.com/repos/$REPO"
    private const val RAW = "https://raw.githubusercontent.com/$REPO/"
    private const val MANIFEST = "manifest.json"
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private fun dir(ctx: Context) = File(ctx.filesDir, "repo").also { it.mkdirs() }

    /** 上次拉取留下的仓库缓存：进入页面先显示，不必等网络。 */
    fun cached(ctx: Context): List<RuleFormat.Entry> = cacheFiles(dir(ctx)).mapNotNull(::readCached)

    private fun cacheFiles(dir: File) = dir.listFiles().orEmpty()
        .filter { it.extension == "json" && it.name != MANIFEST }

    private fun readCached(file: File) = runCatching {
        AtomicFile(file).openRead().use { RuleFormat.decode(RuleFormat.readText(it)).single() }
            .also { require(it.id == file.nameWithoutExtension) }
    }.getOrNull()

    fun list(
        ctx: Context,
        onEntry: (RuleFormat.Entry) -> Unit,
        done: (Result<Unit>) -> Unit,
    ) = worker.submit {
        val result = runCatching {
            // List and download from the same snapshot, even if main moves mid-refresh.
            val commit = JSONObject(get("$API/commits/main") { it.bufferedReader().readText() }).getString("sha")
            val listing = JSONObject(get("$API/git/trees/$commit?recursive=1") { it.bufferedReader().readText() })
            check(!listing.getBoolean("truncated")) { "仓库文件列表不完整" }
            val tree = listing.getJSONArray("tree")
            val versioned = (0 until tree.length()).any { i ->
                tree.getJSONObject(i).let { it.getString("path") == "v1" && it.getString("type") == "tree" }
            }
            val dir = dir(ctx)
            check(dir.isDirectory) { "无法创建规则缓存目录" }
            val sections = CopyDirectCatalog.read(ctx).sections
            val seen = mutableSetOf<String>()
            var firstFailure: Exception? = null
            for (i in 0 until tree.length()) {
                if (Thread.currentThread().isInterrupted) return@submit
                val item = tree.getJSONObject(i)
                val path = item.getString("path")
                if (item.getString("type") != "blob" || !path.endsWith(".json", ignoreCase = true)) continue
                // Root-level files were the original v1 layout. Only use them before migration.
                if (versioned && !path.startsWith("v1/") || !versioned && '/' in path) continue
                try {
                    require(item.getLong("size") <= RuleFormat.LIMIT) { "JSON 超过 256 KB" }
                    val url = "$RAW$commit/" + path.split('/').joinToString("/") { Uri.encode(it) }
                    val candidate = get(url) { RuleFormat.decodeRepository(RuleFormat.readText(it)) }
                    CustomRules.pageKey(sections, candidate)
                    if (Thread.currentThread().isInterrupted) return@submit
                    val existing = readCached(File(dir, "${candidate.id}.json"))
                    val entry = RuleFormat.newer(existing, candidate)
                    if (entry !== existing) cache(dir, entry)
                    seen += entry.id
                    main.post { onEntry(entry) }
                } catch (e: Exception) {
                    if (firstFailure == null) firstFailure = IllegalStateException("$path: ${e.message}", e)
                }
            }
            if (Thread.currentThread().isInterrupted) return@submit
            // With an unreadable file, an absent UUID could be a rename with a bad update, not a deletion.
            firstFailure?.let { throw it }
            cacheFiles(dir).filter { it.nameWithoutExtension !in seen }.forEach { AtomicFile(it).delete() }
            AtomicFile(File(dir, MANIFEST)).delete()
        }
        main.post { done(result) }
    }

    private fun cache(dir: File, entry: RuleFormat.Entry) {
        val file = AtomicFile(File(dir, "${entry.id}.json"))
        val json = RuleFormat.encode(listOf(entry))
        val output = file.startWrite()
        try {
            output.write(json.toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
    }

    /** 两次尝试：宿主进程刚打开页面时网络状态常未就绪，本会话首次请求最容易失败。 */
    private fun <T> get(url: String, read: (java.io.InputStream) -> T): T {
        var last: Exception? = null
        repeat(2) {
            try {
                return open(url).use(read)
            } catch (e: Exception) {
                if (Thread.currentThread().isInterrupted) throw e
                last = e
            }
        }
        throw last ?: IllegalStateException("网络请求失败")
    }

    private fun open(url: String): java.io.InputStream {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "TaplusEnhance")
            setRequestProperty("Cache-Control", "no-cache")
        }
        Thread.interrupted() // drop a stale interrupt from a cancelled request
        return try {
            val code = conn.responseCode
            check(code in 200..299) { "服务器返回 $code" }
            conn.inputStream
        } catch (e: Exception) {
            conn.disconnect()
            throw e
        }
    }
}