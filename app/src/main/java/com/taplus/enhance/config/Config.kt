package com.taplus.enhance.config

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.MotionEvent
import java.util.concurrent.ConcurrentHashMap

/** 设置页一行：key + 标题 + 副标题 + 默认值。 */
data class SwitchMeta(
    val key: String,
    val title: String,
    val summary: String,
    val default: Boolean,
)

/**
 * 模块开关。
 *
 * 值存放在 Settings.Global：宿主 com.miui.contentextension（持 WRITE_SECURE_SETTINGS）与
 * com.miui.contentcatcher（system uid）读的是同一份，不需要跨进程共享文件，也不需要 root。
 *
 * 每个进程各自缓存一份，并对每个 key 注册 ContentObserver —— 任一侧改动后另一侧缓存失效，
 * 下一次读取就是新值（catcher 侧在下一个页面 onResume 时生效，不需要重启手机）。
 */
object Config {
    const val TAG = "TaplusEnhance"
    const val MODULE = "io.github.peacegm365.TaplusEnhance"
    const val HOST = "com.miui.contentextension"
    const val CATCHER = "com.miui.contentcatcher"

    private const val PREFIX = "taplus_enh_"

    const val LONG_PRESS_DRAG = PREFIX + "long_press_drag"
    fun dragEnabled(ctx: Context) = globalString(ctx, LONG_PRESS_DRAG) == "true"

    const val SCREEN_HOLD = PREFIX + "screen_hold"
    const val SUPPRESS_APP_HOLD = PREFIX + "suppress_app_hold"
    const val AES_SUPPRESS_APP_HOLD = PREFIX + "aes_suppress_app_hold"
    const val LAYOUT_CAPTURE = PREFIX + "layout_capture"
    const val CATCHER_JOBS = PREFIX + "catcher_jobs"
    const val INVOKE_KEEPALIVE = PREFIX + "invoke_keepalive"
    const val BLACKLIST_OFF = PREFIX + "blacklist_off"
    const val PAGE_CONFIG = PREFIX + "page_config"
    const val VALID_AREA = PREFIX + "valid_area"
    const val KEYBOARD_GUARD = PREFIX + "keyboard_guard"
    const val TASK_QUEUE = PREFIX + "task_queue"
    const val PC_MODE = PREFIX + "pc_mode"
    const val FLIP_TINY = PREFIX + "flip_tiny"
    const val CTA_BYPASS = PREFIX + "cta_bypass"
    const val ANALYTICS_OFF = PREFIX + "analytics_off"
    const val SINGLE_HAN = PREFIX + "single_han"
    /** 内置 PP-OCRv5 引擎开关；与其它开关一样存在 Settings.Global。 */
    const val PP_OCR = PREFIX + "pp_ocr"
    /** 当前外部文字 OCR 引擎 id（OcrEngine.id）；空/unset 表示用内置 PP-OCRv5。 */
    const val OCR_ENGINE = PREFIX + "ocr_engine"
    const val CAPTURE_MOUSE_BUTTON = PREFIX + "capture_mouse_button"
    const val DRAG_MOUSE_BUTTON = PREFIX + "drag_mouse_button"
    val MOUSE_BUTTONS = listOf(MotionEvent.BUTTON_PRIMARY, MotionEvent.BUTTON_TERTIARY, MotionEvent.BUTTON_SECONDARY)
    const val DRAG_HOLD_DELAY = PREFIX + "drag_hold_delay"
    const val NATIVE_HOLD_DELAY = PREFIX + "native_hold_delay"
    val NATIVE_HOLD_CHOICES = (200..2000 step 50).toList()
    private const val NATIVE_HOLD_DEFAULT = 200
    const val SIDE_SLIDE_DELAY = "SideSlideHoldDelay"
    const val SIDE_SLIDE_DEFAULT = 1000
    val SIDE_SLIDE_CHOICES = 0..1000 step 100
    fun sideSlideDelay(ms: Int) = ms.takeIf { it in SIDE_SLIDE_CHOICES } ?: SIDE_SLIDE_DEFAULT
    const val FORCE_HOLD_EXTRA = PREFIX + "force_hold_extra"
    val FORCE_HOLD_EXTRA_CHOICES = (50..500 step 50).toList()
    private const val FORCE_HOLD_EXTRA_DEFAULT = 100
    const val RULE_MIRROR_ENABLED = PREFIX + "rule_mirror_enabled"
    const val RULE_MIRROR_URL = PREFIX + "rule_mirror_url"
    const val TAP_MODE = PREFIX + "tap_mode"
    const val SINGLE_HOLD = 1
    const val TWO_HOLD = 2
    const val DOUBLE_TAP = 4
    const val TRIPLE_TAP = 8
    const val TAPS = DOUBLE_TAP or TRIPLE_TAP
    const val HOLDS = SINGLE_HOLD or TWO_HOLD
    const val TAP_INTERVAL = PREFIX + "tap_interval"
    const val DOUBLE_PRESS_INTERVAL = PREFIX + "double_press_interval"
    private const val DOUBLE_PRESS_DEFAULT = 200
    val DOUBLE_PRESS_CHOICES = listOf(100, 150, 200, 300, 400)

    val APP_HOLD = SwitchMeta(AES_SUPPRESS_APP_HOLD, "屏蔽手势", "传送门接受双指长按时，取消当前应用的长按动作", false)
    val LAYOUT = SwitchMeta(LAYOUT_CAPTURE, "捕获布局", "唤醒传送门时抓取当前窗口的控件，并在控件页显示选框", true)
    val FORMAT_CONVERSION = SwitchMeta(PREFIX + "aes_format_conversion", "格式转换", "将抓取的动图和视频转换为 GIF，用于复制、分享和保存", true)
    val STICKER_FRAME_CAPTURE = SwitchMeta(PREFIX + "aes_sticker_frame_capture", "逐帧抓取表情", "抓取不到动图原图时逐帧录制并合成动图", false)

    /** 设置页显示顺序即这里的顺序。 */
    val SWITCHES: List<SwitchMeta> = listOf(
        SwitchMeta(SCREEN_HOLD, "强制抓取", "普通抓取未取得内容时，识别长按位置的屏幕内容", false),
        SwitchMeta(SUPPRESS_APP_HOLD, "屏蔽手势", "仅在双指长按时取消仍在进行的应用长按；单指长按不拦截", false),
        SwitchMeta(SINGLE_HAN, "汉字单字选择", "开启时逐字选择汉字，关闭时按词选择；链接保持完整", true),
        SwitchMeta(PP_OCR, "PP-OCRv5 引擎", "使用内置模型，在设备上识别中英文；关闭时使用系统 OCR", false),
        SwitchMeta(
            CATCHER_JOBS,
            "抓取任务常开",
            "保持文字和图片抓取任务启用，并为未配置的页面添加手势监听",
            true,
        ),
        SwitchMeta(
            INVOKE_KEEPALIVE,
            "呼出订阅保活",
            "注册服务时重新启用文字和图片订阅，并记录触发情况",
            true,
        ),
        SwitchMeta(
            BLACKLIST_OFF,
            "禁用云控黑名单",
            "禁用云控黑名单",
            true,
        ),
        SwitchMeta(
            PAGE_CONFIG,
            "禁用云控限制",
            "忽略云控配置对应用、页面及触发方式的限制",
            true,
        ),
        SwitchMeta(
            VALID_AREA,
            "解除展示禁区",
            "忽略屏幕上下区域的触发限制",
            true,
        ),
        SwitchMeta(
            KEYBOARD_GUARD,
            "键盘弹出也可呼出",
            "键盘显示时也允许触发传送门",
            true,
        ),
        SwitchMeta(
            TASK_QUEUE,
            "解除任务占用",
            "识别进行中时仍允许新的触发请求",
            true,
        ),
        SwitchMeta(
            PC_MODE,
            "平板桌面模式下也允许呼出",
            "桌面模式下允许触发传送门",
            true,
        ),
        SwitchMeta(
            FLIP_TINY,
            "旁路翻盖小屏判定",
            "允许在翻盖设备的小屏上触发传送门",
            true,
        ),
        SwitchMeta(
            CTA_BYPASS,
            "跳过 CTA / 隐私弹窗",
            "已同意过的设备不需要它；打开后不再弹 CTA 与隐私页",
            true,
        ),
        SwitchMeta(
            ANALYTICS_OFF,
            "关闭埋点上报",
            "吞掉 Analy 的 track* 上报",
            true,
        ),
    )

    val EDIT_CLIPBOARD = SwitchMeta(PREFIX + "edit_clipboard", "编辑复制内容", "复制文本后显示编辑入口", true)
    private val defaults: Map<String, Boolean> = (SWITCHES + EDIT_CLIPBOARD + APP_HOLD + FORMAT_CONVERSION).associate { it.key to it.default }
    private val cache = ConcurrentHashMap<String, Boolean>()

    @Volatile private var observerResolver: android.content.ContentResolver? = null
    private var observersRetired = false
    private val bindLock = Any()
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            cache.clear()
        }
    }

    /** 读开关：本进程缓存优先，取不到 Context 时按默认值走，绝不抛。 */
    fun get(ctx: Context?, key: String): Boolean {
        cache[key]?.let { return it }
        if (ctx == null) return defaults[key] ?: false
        val value = runCatching {
            Settings.Global.getString(ctx.contentResolver, key)?.toBooleanStrictOrNull()
        }.onFailure { Log.w(TAG, "read $key failed: $it") }.getOrNull() ?: (defaults[key] ?: false)
        cache[key] = value
        bindObservers(ctx)
        return value
    }

    fun mouseButton(ctx: Context, key: String): Int = globalString(ctx, key)?.toIntOrNull()
        ?.takeIf { it in MOUSE_BUTTONS }
        ?: if (key == DRAG_MOUSE_BUTTON) MotionEvent.BUTTON_SECONDARY else MotionEvent.BUTTON_PRIMARY

    fun nativeHoldDelay(ctx: Context): Int = globalString(ctx, NATIVE_HOLD_DELAY)?.toIntOrNull()
        ?.takeIf { it in NATIVE_HOLD_CHOICES } ?: NATIVE_HOLD_DEFAULT

    fun dragHoldDelay(ctx: Context): Int = globalString(ctx, DRAG_HOLD_DELAY)?.toIntOrNull()
        ?.takeIf { it in NATIVE_HOLD_CHOICES } ?: 800

    fun forceHoldExtra(ctx: Context): Int = globalString(ctx, FORCE_HOLD_EXTRA)?.toIntOrNull()
        ?.takeIf { it in FORCE_HOLD_EXTRA_CHOICES } ?: FORCE_HOLD_EXTRA_DEFAULT

    // The OEM catcher reads this setting when it creates its activity listener.
    fun syncNativeHold(ctx: Context) = runCatching {
        val key = "support_long_press_time_out"
        val resolver = ctx.contentResolver
        val delay = nativeHoldDelay(ctx)
        if (Settings.System.getInt(resolver, key, -1) != delay) {
            check(Settings.System.putInt(resolver, key, delay))
        }
    }.onFailure { Log.w(TAG, "native hold timing unavailable", it) }.let { Unit }

    fun set(ctx: Context?, key: String, value: Boolean): Boolean {
        if (!putGlobalString(ctx, key, value.toString())) return false
        cache[key] = value
        return true
    }

    /** 读宿主自己的开关（宿主没写过的 key 取默认值）。 */
    fun globalString(ctx: Context?, key: String): String? = ctx?.let {
        runCatching { Settings.Global.getString(it.contentResolver, key) }
            .onFailure { Log.w(TAG, "read $key failed: $it") }.getOrNull()
    }

    /**
     * 写 Settings.Global。宿主持 WRITE_SECURE_SETTINGS；catcher 是 system uid。
     * 失败只记日志（例如宿主被撤销该权限时），不影响其它开关。
     */
    fun putGlobalString(ctx: Context?, key: String, value: String): Boolean {
        val c = ctx ?: return false
        return runCatching { Settings.Global.putString(c.contentResolver, key, value) }.getOrElse {
            Log.e(TAG, "write $key failed: $it")
            false
        }
    }

    // Keep the native hold setting and the existing tap IDs independent.
    fun captureModes(ctx: Context): Int {
        val cr = ctx.contentResolver
        val hold = Settings.System.getInt(cr, "support_long_press_mode", SINGLE_HOLD)
        val tap = when (Settings.Global.getInt(cr, TAP_MODE, 0)) {
            3 -> DOUBLE_TAP
            4 -> TRIPLE_TAP
            else -> 0
        }
        return hold or tap
    }

    fun pressInterval(ctx: Context, key: String): Int {
        val raw = globalString(ctx, key) ?: return DOUBLE_PRESS_DEFAULT
        val saved = raw.toIntOrNull()
        if (saved != null && saved in DOUBLE_PRESS_CHOICES) return saved
        putGlobalString(ctx, key, DOUBLE_PRESS_DEFAULT.toString())
        return DOUBLE_PRESS_DEFAULT
    }

    // The boot framework changes only after a reboot. The client can be mounted later.
    private val addonFramework by lazy {
        runCatching {
            Class.forName("miui.contentcatcher.InterceptorFactory", false, android.app.Activity::class.java.classLoader)
                .getDeclaredField("taplusClient").type == java.lang.reflect.Constructor::class.java
        }.getOrDefault(false)
    }

    fun addonAvailable(): Boolean = addonFramework && runCatching {
        val client = java.io.File("/dev/taplus/client.jar")
        client.isFile && client.canRead() && java.util.zip.ZipFile(client).use {
            it.getEntry("classes.dex") != null && it.getEntry("classes2.dex") != null
        }
    }.getOrDefault(false)

    fun layoutCaptureEnabled(ctx: Context): Boolean = addonAvailable() && globalString(ctx, LAYOUT_CAPTURE) != "false"

    internal fun retireObservers() = synchronized(bindLock) {
        observerResolver?.unregisterContentObserver(observer)
        observerResolver = null
        observersRetired = true
        cache.clear()
    }

    private fun bindObservers(ctx: Context) {
        if (observerResolver != null) return
        synchronized(bindLock) {
            if (observersRetired || observerResolver != null) return
            val switches = if (addonAvailable()) SWITCHES + APP_HOLD else SWITCHES
            switches.forEach { s ->
                runCatching {
                    ctx.contentResolver.registerContentObserver(
                        Settings.Global.getUriFor(s.key), false, observer,
                    )
                }
            }
            observerResolver = ctx.contentResolver
        }
    }
}
