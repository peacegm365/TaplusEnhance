// HyperHalo routes adapted for a Taplus host process. See NOTICE.md (GPL-3.0).
package com.taplus.enhance.halo

import android.app.ActivityOptions
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.ContentValues
import android.content.Intent
import android.content.ActivityNotFoundException
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import android.widget.Toast
import com.taplus.enhance.storage.ShareCache
import com.taplus.enhance.action.ImageScanAction
import com.taplus.enhance.config.Config
import kotlin.math.roundToInt

internal class HaloRoutes(
    private val ctx: Context,
    source: String,
    private val text: String?,
    private val image: Bitmap?,
    private val portal: () -> Unit,
    private val share: (ComponentName) -> Unit,
    private val background: (() -> Unit) -> Unit,
) {
    private val pm = ctx.packageManager
    private val mime = if (image == null) "text/plain" else "image/png"
    private val payload = PortalPayload(if (image == null) PayloadType.TEXT else PayloadType.IMAGE, text.orEmpty(), sourcePackage = source)
    private fun toast(message: String) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show() }
    }

    private fun px(dp: Int) = (dp * ctx.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)

    fun pins(): List<HaloDock.Item> {
        val dark = ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        return listOf(
            HaloDock.Item("传送门", HaloIcons.round(pm.getApplicationIcon(Config.HOST), px(44)), drop = portal),
            HaloDock.Item("复制", HaloIcons.copyIcon(px(44), dark)) { copy(text) }
        )
    }

    fun items(closed: () -> Boolean): List<HaloDock.Item> {
        val send = Intent(Intent.ACTION_SEND).setType(mime)
        val shares = pm.queryIntentActivities(send, 0).filter { it.activityInfo.exported && it.activityInfo.packageName != ctx.packageName }
            .distinctBy { it.activityInfo.packageName }.associateBy { it.activityInfo.packageName }
        val packages = pm.getInstalledApplications(0).mapTo(mutableSetOf()) { it.packageName } + shares.keys
        val routes = IntentRouter.matchLocal(payload, packages, onlyInstalled = true).toMutableList()
        if (image == null && !closed()) {
            ProcessTextScanner.scanAvailableServices(ctx).forEach {
                routes.add(RouteMatch(it.toRouteRule(), text.orEmpty(), 0f, it.label))
            }
        }
        val size = px(48)
        val qrActions = if (image != null && "com.tencent.mm" in packages && !closed()) {
            SecondaryActions.wechatQrActions(HaloQrDecoder.decode(image), packages)
        } else emptyList()
        val result = mutableListOf<Pair<String, HaloDock.Item>>()
        val seen = mutableSetOf<String>()
        if (image != null && "com.xiaomi.scanner" in packages) {
            seen.add("com.xiaomi.scanner")
            result += "com.xiaomi.scanner" to HaloDock.Item("识别二维码", HaloIcons.round(pm.getApplicationIcon("com.xiaomi.scanner"), size)) {
                ImageScanAction.launch(ctx, ImageScanAction.QR) { image }
            }
        }
        for (match in routes) {
            if (closed()) return emptyList()
            val rule = match.rule
            if (rule.id in setOf("taplus_portal", "copy") || !rule.enabled) continue
            val pkg = if (rule.id == "browser") HaloIcons.defaultBrowser(ctx) else rule.packageName
            val sendTo = shares[pkg]?.activityInfo
            val directShare = rule.schemeTemplate == "action://share" ||
                (image != null && sendTo != null && rule.schemeTemplate != "action://save_gallery")
            val secondary = if (SecondaryActions.isWeChatRule(rule)) qrActions
                else SecondaryActions.resolve(match, payload, null, packages)
            if (directShare && sendTo == null && secondary.isEmpty()) continue
            if (pkg.isNotBlank() && !seen.add(pkg)) continue
            val icon = HaloIcons.loadRoundedIcon(ctx, rule, size)
            result += pkg to HaloDock.Item(rule.name, icon, secondary) {
                when {
                    directShare && sendTo != null -> share(ComponentName(pkg, sendTo.name))
                    directShare -> execute(secondary.first())
                    else -> execute(match)
                }
            }
        }
        for ((pkg, info) in shares) {
            if (closed()) return emptyList()
            if (!seen.add(pkg)) continue
            val component = ComponentName(pkg, info.activityInfo.name)
            val actions = if (pkg == "com.tencent.mm") qrActions else emptyList()
            result += pkg to HaloDock.Item("分享至 " + info.loadLabel(pm), HaloIcons.round(info.loadIcon(pm), size), actions) { share(component) }
        }
        val counts = usage(ctx).all
        return result.sortedByDescending { (pkg, _) -> counts[pkg] as? Int ?: 0 }.map { it.second }
    }

    fun execute(action: SubAction) {
        action.copyBeforeLaunch?.let(::copy)
        execute(action.match)
        action.copyToast?.let(::toast)
    }

    fun execute(match: RouteMatch) {
        val rule = match.rule
        val query = match.queryText.ifBlank { text.orEmpty() }
        val intent = when (rule.schemeTemplate) {
            "action://wechat_scan" -> {
                val shortcut = Intent("com.tencent.mm.ui.ShortCutDispatchAction")
                    .setClassName("com.tencent.mm", "com.tencent.mm.ui.ShortCutDispatchActivity")
                    .putExtra("LauncherUI.Shortcut.LaunchType", "launch_type_scan_qrcode")
                shortcut.takeIf { pm.resolveActivity(it, 0)?.activityInfo?.exported == true }
                    ?: checkNotNull(pm.getLaunchIntentForPackage("com.tencent.mm"))
                        .putExtra("LauncherUI.From.Scaner.Shortcut", true)
            }
            "action://copy_text" -> return copy(query)
            "action://taplus" -> return portal()
            "action://save_gallery" -> return saveImage()
            "action://dial_phone" -> Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", query, null))
            "action://save_contact" -> Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI).apply {
                type = ContactsContract.Contacts.CONTENT_TYPE
                putExtra(ContactsContract.Intents.Insert.PHONE, query)
            }
            "action://create_calendar_event" -> calendar(query)
            "action://process_text" -> Intent(Intent.ACTION_PROCESS_TEXT).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_PROCESS_TEXT, query)
                putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
                rule.activityName?.let { setClassName(rule.packageName, it) } ?: setPackage(rule.packageName)
            }
            "action://jd_search" -> Intent(Intent.ACTION_VIEW, Uri.parse("https://so.m.jd.com/ware/search.action?keyword=" + Uri.encode(query))).setPackage(rule.packageName)
            else -> {
                val link = if (rule.id == "qr_wechat") query
                    else IntentRouter.buildTargetUri(rule, query, match.extractedGroups, match.manualSelection)
                val uri = Uri.parse(link)
                require(uri.scheme != null && uri.scheme !in setOf("file", "content", "javascript", "intent"))
                Intent(Intent.ACTION_VIEW, uri).apply {
                    if (rule.packageName.isNotBlank() && rule.id != "browser") setPackage(rule.packageName)
                }
            }
        }
        launch(ctx, intent, rule.openInFreeform != false)
    }

    private fun calendar(query: String): Intent {
        val event = CalendarEventExtractor.extract(query)
        return Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI).apply {
            putExtra(CalendarContract.Events.TITLE, event?.title ?: query)
            putExtra(CalendarContract.Events.DESCRIPTION, event?.description ?: query)
            event?.beginTimeMillis?.let { putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, it) }
            event?.endTimeMillis?.let { putExtra(CalendarContract.EXTRA_EVENT_END_TIME, it) }
            event?.location?.let { putExtra(CalendarContract.Events.EVENT_LOCATION, it) }
            putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, event?.allDay == true)
        }
    }

    private fun copy(value: String?) {
        val clipboard = requireNotNull(ctx.getSystemService(ClipboardManager::class.java))
        if (value != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("Taplus", value))
        } else if (image != null) background {
            val local = ShareCache.stage(ctx, "png") { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            try {
                clipboard.setPrimaryClip(ClipData.newUri(ctx.contentResolver, "图片", ShareCache.external(ctx, local)))
            } catch (e: Exception) { ShareCache.discard(ctx, local); throw e }
        }
    }

    private fun saveImage() {
        val bitmap = image ?: return
        background {
            val resolver = ctx.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "Taplus_${System.currentTimeMillis()}.png")
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Taplus")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
            try {
                checkNotNull(resolver.openOutputStream(uri)).use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                values.clear(); values.put(MediaStore.Images.Media.IS_PENDING, 0)
                check(resolver.update(uri, values, null, null) > 0)
                toast("已保存到相册")
            } catch (e: Exception) { resolver.delete(uri, null, null); throw e }
        }
    }

    companion object {
        private fun usage(ctx: Context) = ctx.getSharedPreferences("taplus_halo_usage", Context.MODE_PRIVATE)

        fun launch(ctx: Context, intent: Intent, small: Boolean) {
            val pkg = intent.component?.packageName ?: intent.`package`
            start(ctx, intent, small, pkg)
            if (pkg != null) {
                val prefs = usage(ctx)
                synchronized(prefs) {
                    prefs.edit().putInt(pkg, prefs.getInt(pkg, 0) + 1).apply()
                }
            }
        }

        private fun start(ctx: Context, intent: Intent, small: Boolean, pkg: String?) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!small) {
                ctx.startActivity(intent)
                return
            }
            val target = pkg ?: intent.resolveActivity(ctx.packageManager)?.packageName
            if (target != null) {
                val native = miuiOptions(ctx, target)
                if (native != null && tryLaunch(ctx, intent, native)) return
            }
            val fallback = runCatching {
                val opts = ActivityOptions.makeBasic()
                ActivityOptions::class.java.getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType).invoke(opts, 5)
                val dm = ctx.resources.displayMetrics
                val w = (dm.widthPixels * 0.78f).toInt()
                val h = (dm.heightPixels * 0.56f).toInt()
                val x = (dm.widthPixels - w) / 2
                val y = (dm.heightPixels * 0.14f).toInt()
                opts.launchBounds = Rect(x, y, x + w, y + h)
                opts
            }.getOrNull()
            if (fallback == null || !tryLaunch(ctx, intent, fallback)) ctx.startActivity(intent)
        }

        // HyperHalo's MIUI/HyperOS API variants, before the AOSP fallback.
        private fun miuiOptions(ctx: Context, pkg: String): ActivityOptions? {
            val type = runCatching { Class.forName("android.util.MiuiMultiWindowUtils") }.getOrNull() ?: return null
            val bool = Boolean::class.javaPrimitiveType
            fun get(vararg flags: Boolean): ActivityOptions? = runCatching {
                val signature = arrayOf(Context::class.java, String::class.java, *Array(flags.size) { bool })
                val args = arrayOf<Any>(ctx, pkg, *flags.toTypedArray())
                type.getMethod("getActivityOptions", *signature).invoke(null, *args) as? ActivityOptions
            }.getOrNull()
            return get(true) ?: get(true, false) ?: get()
        }

        private fun tryLaunch(ctx: Context, intent: Intent, options: ActivityOptions): Boolean = try {
            ctx.startActivity(intent, options.toBundle())
            true
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: ActivityNotFoundException) {
            false
        }
    }
}
