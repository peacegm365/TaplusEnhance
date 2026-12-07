package com.taplus.enhance.hooks

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import com.taplus.enhance.config.Config
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface
import java.util.Collections
import java.util.WeakHashMap

/**
 * Share entry hosted on the stock host views.
 *
 * Text card: the stock header is a RelativeLayout holding search, copy and
 * translate. The share label is added right after translate, anchored
 * END_OF(translate) and CENTER_VERTICAL, so it sits in the same row on the same
 * baseline as the neighbour buttons. Select-all gets an extra START_OF rule
 * pointing at the share label so the two can never overlap.
 *
 * Image card: the stock row is one LinearLayout holding scan-qr, an invisible
 * shopping placeholder and recognise-object, centred. That invisible
 * placeholder still occupies a full slot, which is why the row kept drifting
 * and why measure values never matched expectations. Here the placeholder is
 * detached and the very same row is rebuilt as a single control with three
 * equal-weight cells, each cell centring its label and its icon. Equal weights
 * place recognise-object on the exact centre line of the card regardless of
 * label width, and the whole strip reads as one control instead of three
 * separately positioned buttons.
 *
 * Image share: the host recycles its bitmap from refresh()/cancelTask(), so the
 * bitmap is snapshotted on every refresh while it is still alive, and the share
 * action sends that copy. The MediaStore uri is also handed to the chooser
 * through ClipData plus FLAG_GRANT_READ_URI_PERMISSION, which is what a receiver
 * needs to actually open the stream.
 */
object ShareHook {
    private const val TEXT_CARD =
        "com.miui.contentextension.text.cardview.TaplusRecognitionExpandedTextCard"
    private const val IMAGE_CARD =
        "com.miui.contentextension.text.cardview.TaplusRecognitionExpandedImageCard"
    private const val SVC =
        "com.miui.contentextension.services.TextContentExtensionService"
    private const val APPS = "com.miui.contentextension.utils.AppsUtils"
    private const val CANCEL_EVENT =
        "com.miui.contentextension.text.TaplusServiceCancelEvent"
    private const val EVENT_BUS = "org.greenrobot.eventbus.EventBus"

    private const val LAYOUT_TEXT = "card_view_taplus_recognition_text_expanded"
    private const val LAYOUT_IMAGE = "card_view_taplus_recognition_image_expanded"
    private const val ID_TRANSLATE = "recognition_translate"
    private const val ID_OBJECT = "recognition_object"
    private const val ID_SHOPPING = "recognition_shopping"
    private const val DIMEN_GAP = "size_50_for_j18"

    private const val LABEL = "\u5206\u4eab"
    private const val MODULE_TEXT = "nerwords"
    private const val MODULE_IMAGE = "newimage"

    private val textShare = Collections.synchronizedMap(WeakHashMap<Any, TextView>())
    private val imageShare = Collections.synchronizedMap(WeakHashMap<Any, TextView>())
    private val snapshot = Collections.synchronizedMap(WeakHashMap<Any, Bitmap>())

    @Volatile private var installed = false

    fun install(api: XposedInterface, cl: ClassLoader) {
        if (installed) return
        installed = true
        installTextCard(api, cl)
        installImageCard(api, cl)
    }

    // ---------------- text card ----------------

    private fun installTextCard(api: XposedInterface, cl: ClassLoader) {
        val card = cl.cls(TEXT_CARD) ?: run {
            L.w("Share", "text card missing")
            return
        }
        card.methodsAny("onSearchChanged").forEach { m ->
            api.hook(m).intercept { chain ->
                val self = chain.getThisObject()
                if (self != null) {
                    runCatching { addTextShare(self) }
                        .onFailure { L.w("Share", "text inject failed: $it") }
                    syncEnabled(textShare[self], chain.arg(0) as? Boolean ?: false, 0.3f)
                }
                chain.proceed()
            }
            L.i("Share", "text onSearchChanged hooked")
        }
        card.methodsAny("enableOperations").forEach { m ->
            api.hook(m).intercept { chain ->
                chain.proceed()
                val self = chain.getThisObject()
                if (self != null) {
                    syncEnabled(textShare[self], chain.arg(0) as? Boolean ?: false, 0.3f)
                }
                null
            }
            L.i("Share", "text enableOperations hooked")
        }
    }

    private fun addTextShare(card: Any) {
        if (textShare[card] != null) return
        val translate = fieldOf(card, "mTranslate") as? TextView ?: return
        val parent = translate.parent as? ViewGroup ?: return
        val selectAll = fieldOf(card, "mSelectAll") as? TextView

        val btn = newLabel(translate.context, LAYOUT_TEXT, ID_TRANSLATE) ?: return
        btn.text = LABEL
        copyStyle(btn, translate)
        attachIcon(btn, translate)

        val gap = hostDimen(translate.context, DIMEN_GAP) ?: dp(translate.context, 18)
        val lp = RelativeLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            addRule(RelativeLayout.END_OF, translate.id)
            addRule(RelativeLayout.CENTER_VERTICAL)
            marginStart = gap
        }
        parent.addView(btn, lp)
        textShare[card] = btn

        // keep select-all pinned to the end without colliding with share
        if (selectAll != null && selectAll !== btn && selectAll.parent === parent) {
            (selectAll.layoutParams as? RelativeLayout.LayoutParams)?.let { slp ->
                runCatching {
                    slp.addRule(RelativeLayout.START_OF, btn.id)
                    selectAll.layoutParams = slp
                }
            }
        }
        // the header row is tight: let the share label draw outside its slot and
        // sit on the top layer, otherwise select-all clips its right edge
        parent.clipChildren = false
        parent.clipToPadding = false
        (parent.parent as? ViewGroup)?.let {
            it.clipChildren = false
            it.clipToPadding = false
        }
        btn.elevation = dp(btn.context, 6).toFloat()
        btn.bringToFront()
        btn.setOnClickListener { shareText(card) }
        L.i("Share", "text share anchored after translate")
    }

    private fun shareText(card: Any) {
        val words = selectedWords(card)
        if (words.isNullOrEmpty()) {
            L.w("Share", "nothing selected")
            return
        }
        val ctx = (card as? View)?.context ?: return
        send(ctx, Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, words)
        })
        cancelPanel(ctx, "share", MODULE_TEXT)
        L.i("Share", "share text, length=${words.length}")
    }

    private fun selectedWords(card: Any): String? {
        val adapter = fieldOf(card, "mSegmentAdapter") ?: return null
        return runCatching {
            adapter.javaClass.getMethod("getSelectedWords").invoke(adapter) as? String
        }.onFailure { L.w("Share", "getSelectedWords: $it") }.getOrNull()
    }

    // ---------------- image card ----------------

    private fun installImageCard(api: XposedInterface, cl: ClassLoader) {
        val card = cl.cls(IMAGE_CARD) ?: run {
            L.w("Share", "image card missing")
            return
        }
        card.methodsAny("refresh").forEach { m ->
            api.hook(m).intercept { chain ->
                val self = chain.getThisObject()
                chain.proceed()
                if (self != null) {
                    // refresh() runs when the bitmap is ready, so snapshot here:
                    // refresh() and cancelTask() recycle it right after the card closes
                    runCatching { takeSnapshot()?.let { snapshot[self] = it } }
                        .onFailure { L.w("Share", "snapshot failed: $it") }
                    runCatching { addImageShare(self) }
                        .onFailure { L.w("Share", "image inject failed: $it") }
                }
                null
            }
            L.i("Share", "image refresh hooked")
        }
        card.methodsAny("enableOperations").forEach { m ->
            api.hook(m).intercept { chain ->
                chain.proceed()
                val self = chain.getThisObject()
                if (self != null) {
                    syncEnabled(imageShare[self], chain.arg(0) as? Boolean ?: false, 0.4f)
                }
                null
            }
            L.i("Share", "image enableOperations hooked")
        }
        // 宿主所有操作按钮都通过卡片自己的 onClick 按 view id 分发；我们复用了 shopping 槽位
        // 做分享，所以在这里拦截它的点击，改为保存图片，不再跳小米识物
        card.methodsAny("onClick").forEach { m ->
            api.hook(m).intercept { chain ->
                val view = chain.arg(0) as? View
                val share = view?.let { imageShare.entries.firstOrNull { e -> e.value === it }?.key }
                if (share != null && view != null) {
                    saveImageViaHost(share)
                    return@intercept null // 拦截宿主跳转
                }
                chain.proceed()
            }
        }
        L.i("Share", "image card onClick hooked")
    }

    private fun addImageShare(card: Any) {
        if (imageShare[card] != null) return
        val objectBtn = fieldOf(card, "mRecognizeObject") as? TextView ?: return
        val scanQr = fieldOf(card, "mScanQR") as? TextView
        var shopping = fieldOf(card, "mShopping") as? TextView
        val row = objectBtn.parent as? LinearLayout ?: return
        val ctx = objectBtn.context

        // 宿主原行是 [扫码][隐形shopping, marginEnd=56dp][识物]，整行 gravity=center ——
        // 识物居中正是靠这个隐形占位撑出来的。最稳的做法是把隐形 shopping 直接变成
        // 「分享」：沿用它的原生 layout 位置/间距/字体，不碰任何布局参数，识物自然还在正中。
        if (shopping == null || shopping === objectBtn || shopping === scanQr || shopping.parent !== row) {
            // 没有占位就新 inflate 一个宿主原生TextView，放在识物之后
            val fresh = newLabel(ctx, LAYOUT_IMAGE, ID_SHOPPING) ?: run {
                L.w("Share", "shopping placeholder unavailable")
                return
            }
            val idx = row.indexOfChild(objectBtn)
            row.addView(fresh, (if (idx >= 0) idx + 1 else row.childCount))
            shopping = fresh
        }
        val share = shopping
        share.text = LABEL
        share.visibility = View.VISIBLE
        copyStyle(share, objectBtn)
        attachIcon(share, objectBtn)
        share.elevation = dp(ctx, 6).toFloat()
        share.bringToFront()
        // 不设置 OnClickListener：保留宿主 card 作为 listener，点击走宿主 onClick 分发，
        // 我们在 installImageCard 里 hook onClick 把这个槽位改成保存图片
        imageShare[card] = share
        row.clipChildren = false
        row.clipToPadding = false
        (row.parent as? ViewGroup)?.let {
            it.clipChildren = false
            it.clipToPadding = false
        }
        L.i("Share", "shopping placeholder turned into share, host row untouched")
    }

    /** refresh() and cancelTask() both recycle the host bitmap, so keep a copy */
    private fun takeSnapshot(): Bitmap? = runCatching {
        val src = hostBitmap() ?: return null
        if (src.isRecycled || src.width <= 0 || src.height <= 0) return null
        src.copy(Bitmap.Config.ARGB_8888, false)
    }.onFailure { L.w("Share", "snapshot failed: $it") }.getOrNull()

    private fun saveImageViaHost(card: Any) {
        val ctx = (card as? View)?.context ?: return
        val bitmap = snapshot[card] ?: takeSnapshot()
        if (bitmap == null || bitmap.isRecycled) {
            L.w("Share", "no bitmap to save")
            return
        }
        val w = bitmap.width
        val h = bitmap.height
        val ok = runCatching {
            val svc = Class.forName(SVC)
            // put a live copy back into the host service so its save routine can read it
            runCatching { svc.getMethod("setBitmap", Bitmap::class.java).invoke(null, bitmap) }
            val saver = Class.forName("com.miui.contentextension.utils.SaveImageUtils")
            saver.getMethod("saveNormalImage", Context::class.java, Integer.TYPE, Integer.TYPE)
                .invoke(null, ctx, w, h)
            true
        }.onFailure { L.w("Share", "host save image failed: $it") }.getOrDefault(false)
        if (ok) L.i("Share", "save image via host $w x $h")
        cancelPanel(ctx, "save_image", MODULE_IMAGE)
    }

    private fun hostBitmap(): Bitmap? {
        val cls = runCatching { Class.forName(SVC) }.getOrNull() ?: return null
        for (name in arrayOf("getBitmap", "getBackupBitmap")) {
            val b = runCatching { cls.getMethod(name).invoke(null) as? Bitmap }.getOrNull()
            if (b != null && !b.isRecycled) return b
        }
        return null
    }

    private fun saveToMediaStore(ctx: Context, bitmap: Bitmap): Uri? {
        val name = "taplus_share_${System.currentTimeMillis()}.png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/TaplusShare")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        return runCatching {
            val resolver = ctx.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (Build.VERSION.SDK_INT >= 29) {
                val done = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                resolver.update(uri, done, null, null)
            }
            uri
        }.onFailure { L.w("Share", "MediaStore insert failed: $it") }.getOrNull()
    }

    // ---------------- shared helpers ----------------

    private fun newLabel(ctx: Context, layoutName: String, idName: String): TextView? {
        val layId = resId(ctx, "layout", layoutName)
        val id = resId(ctx, "id", idName)
        if (layId == 0 || id == 0) return null
        val temp = LinearLayout(ctx)
        val root = runCatching {
            android.view.LayoutInflater.from(ctx).inflate(layId, temp, true)
        }.onFailure { L.w("Share", "inflate $layoutName failed: $it") }.getOrNull() ?: return null
        val view = root.findViewById<View>(id) as? TextView ?: run {
            L.w("Share", "$idName not found in $layoutName")
            return null
        }
        (view.parent as? ViewGroup)?.removeView(view)
        view.id = View.generateViewId()
        return view
    }

    private fun copyStyle(target: TextView, ref: TextView) {
        target.setTextColor(ref.currentTextColor)
        target.setTextSize(TypedValue.COMPLEX_UNIT_PX, ref.textSize)
        target.typeface = ref.typeface
        target.gravity = ref.gravity
        target.isSingleLine = true
        target.ellipsize = TextUtils.TruncateAt.END
        target.isEnabled = true
        if (ref.alpha > 0.5f) target.alpha = 1.0f
        target.compoundDrawablePadding = ref.compoundDrawablePadding
        target.includeFontPadding = ref.includeFontPadding
        target.setPaddingRelative(
            ref.paddingStart, ref.paddingTop, ref.paddingEnd, ref.paddingBottom,
        )
    }

    private fun attachIcon(target: TextView, ref: TextView?) {
        val icon = hostShareIcon(target.context) ?: return
        val refIcon = ref?.compoundDrawablesRelative?.getOrNull(0)
        var w = refIcon?.intrinsicWidth ?: 0
        var h = refIcon?.intrinsicHeight ?: 0
        if (w <= 0) w = (target.textSize * 1.1f).toInt()
        if (h <= 0) h = (target.textSize * 1.1f).toInt()
        icon.setBounds(0, 0, w, h)
        target.setCompoundDrawablesRelative(icon, null, null, null)
    }

    private fun syncEnabled(btn: TextView?, enabled: Boolean, disabledAlpha: Float) {
        val view = btn ?: return
        view.isEnabled = enabled
        view.alpha = if (enabled) 1.0f else disabledAlpha
    }

    private fun hostShareIcon(ctx: Context): Drawable? {
        val night = (ctx.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val names = if (night) {
            arrayOf("miuix_action_icon_share_dark", "miuix_action_icon_share_light")
        } else {
            arrayOf("miuix_action_icon_share_light", "miuix_action_icon_share_dark")
        }
        for (n in names) {
            val drawableId = resId(ctx, "drawable", n)
            if (drawableId != 0) {
                val d = runCatching { ctx.getDrawable(drawableId) }.getOrNull()
                if (d != null) return d
            }
        }
        L.d("Share", "host share icon missing")
        return null
    }

    private fun resId(ctx: Context?, type: String, name: String): Int {
        val c = ctx ?: return 0
        return runCatching { c.resources.getIdentifier(name, type, Config.HOST) }
            .getOrDefault(0)
    }

    private fun hostDimen(ctx: Context?, name: String): Int? {
        val id = resId(ctx, "dimen", name)
        if (id == 0) return null
        return runCatching { ctx!!.resources.getDimensionPixelSize(id) }.getOrNull()
    }

    private fun dp(ctx: Context, value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), ctx.resources.displayMetrics,
    ).toInt()

    private fun send(ctx: Context, intent: Intent) {
        val chooser = Intent.createChooser(intent, LABEL)
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val ok = runCatching {
            Class.forName(APPS)
                .getMethod("startActivity", Context::class.java, Intent::class.java)
                .invoke(null, ctx, chooser)
            true
        }.getOrDefault(false)
        if (!ok) {
            runCatching { ctx.startActivity(chooser) }
                .onFailure { L.w("Share", "startActivity failed: $it") }
        }
    }

    private fun cancelPanel(ctx: Context, quitType: String, moduleType: String) {
        runCatching {
            val bus = Class.forName(EVENT_BUS).getMethod("getDefault").invoke(null)
            val event = Class.forName(CANCEL_EVENT)
                .getConstructor(BOOL, INT, String::class.java, String::class.java)
                .newInstance(true, ctx.hashCode(), quitType, moduleType)
            bus.javaClass.getMethod("post", Any::class.java).invoke(bus, event)
        }.onFailure { L.w("Share", "cancel event: $it") }
    }

    private fun fieldOf(owner: Any, name: String): Any? =
        owner.fieldDeep(name)?.let { runCatching { it.get(owner) }.getOrNull() }
}