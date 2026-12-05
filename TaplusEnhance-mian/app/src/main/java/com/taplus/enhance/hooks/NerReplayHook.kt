package com.taplus.enhance.hooks

import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface

/**
 * 修复宿主「复制文本」小气泡的 NER 结果丢失（宿主自身的竞态 bug）。
 *
 * 宿主链路：
 *   ClipboardCardUtils.tryToGetNerResult(AsyncTask) → ContentExtentionNerUtils.getNerType
 *     → ClipboardMonitor.onNerReady(type) → TaplusSplashFloatView.onNerReady(type)
 *
 * 两个致命点：
 *   1 ClipboardMonitor.mNerListener 是 WeakReference。NER 在后台线程算，
 *     结果回来时 TaplusSplashFloatView 往往还没构造完、监听器为空，onNerReady 直接 return。
 *   2 TaplusSplashFloatView.onNerReady 里没有重试，丢了就永远不出 NER 气泡。
 *
 * 表现：「复制后只弹一个编辑剪贴板内容，点进传送门设置再复制才正常」。
 *
 * 这里只在该竞态发生时缓存类型，等气泡 inflate 完补发一次。
 * 宿主能自己送达时完全不做任何事，也不改宿主的任何返回值。
 */
object NerReplayHook {
    private const val MONITOR = "com.miui.contentextension.clipboard.ClipboardMonitor"
    private const val SPLASH = "com.miui.contentextension.text.floatview.TaplusSplashFloatView"

    /** 宿主算出的 NER 类型（1=LOC 2=URL 3=TEL 4=MAIL） */
    @Volatile private var lastNerType = -1

    /** 宿主没送达、需要补发 */
    @Volatile private var pending = false

    fun install(api: XposedInterface, cl: ClassLoader) {
        val monitor = cl.cls(MONITOR) ?: run {
            L.w("NerReplay", "ClipboardMonitor missing")
            return
        }

        // 1) 记录类型；顺便判断宿主这次有没有真正的监听者
        cl.cls("com.miui.contentextension.utils.ContentExtentionNerUtils")
            ?.method("getNerType", String::class.java)?.let { m ->
                api.hook(m).intercept { chain ->
                    val r = chain.proceed()
                    (r as? Int)?.takeIf { it > 0 }?.let { lastNerType = it }
                    r
                }
                L.i("NerReplay", "getNerType hooked")
            }

        // 2) 宿主 onNerReady：有活监听者说明送达成功，不用补；否则记 pending
        monitor.method("onNerReady", INT)?.let { m ->
            api.hook(m).intercept { chain ->
                val alive = runCatching {
                    val ref = monitor.field("mNerListener")?.get(null)
                    ref?.javaClass?.getMethod("get")?.invoke(ref)
                }.getOrNull()
                val result = chain.proceed()
                if (alive == null) {
                    pending = true
                    L.w("NerReplay", "ner=${chain.arg(0)} dropped (no listener), will replay")
                } else {
                    pending = false
                }
                result
            }
            L.i("NerReplay", "onNerReady hooked")
        }

        // 3) 气泡 inflate 完 → 补发一次
        cl.cls(SPLASH)?.method("showClipboardFloatView")?.let { m ->
            api.hook(m).intercept { chain ->
                val result = chain.proceed()
                val self = chain.getThisObject()
                if (self != null && pending) {
                    val type = lastNerType
                    val ready = self.fieldDeep("mIsNerReady")?.get(self) as? Boolean ?: true
                    if (!ready && type > 0) {
                        pending = false
                        runCatching {
                            self.javaClass.getMethod("onNerReady", INT).invoke(self, type)
                            L.i("NerReplay", "replayed onNerReady type=$type")
                        }.onFailure { L.w("NerReplay", "replay: ${it.message}") }
                    }
                }
                result
            }
            L.i("NerReplay", "showClipboardFloatView hooked")
        }

        // 4) 气泡销毁 → 清状态，避免串到下一次复制（onDestroy 声明在父类 BaseFloatView）
        cl.cls(SPLASH)?.methodDeep("onDestroy")?.let { (declaring, _) ->
            declaring.method("onDestroy")?.let { m ->
                api.hook(m).intercept { chain ->
                    pending = false
                    lastNerType = -1
                    chain.proceed()
                }
                L.i("NerReplay", "onDestroy hooked")
            }
        }
    }
}