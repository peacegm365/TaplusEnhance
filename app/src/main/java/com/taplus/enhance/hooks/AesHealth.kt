package com.taplus.enhance.hooks

import android.app.Activity
import android.os.Handler
import android.os.IInterface
import android.os.Process
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.random.Random

/** Checks the AES client attached to the settings Activity by the system. */
internal object AesHealth {
    data class Status(
        val moduleVersion: String?,
        val service: String,
        val aesVersion: String?,
        val clientLoaded: Boolean,
        val dexVersion: String?,
    ) {
        val summary: String get() = when {
            service != "可连接" -> "AES 服务异常"
            !clientLoaded -> "附加 DEX 未加载"
            else -> "运行正常"
        }

        fun details(): String = listOf(
            "传送门增强模块版本：${moduleVersion ?: "无法读取"}",
            "AES 服务：$service",
            "AES 版本：${aesVersion ?: "无法读取"}",
            "附加 DEX：${if (clientLoaded) "已加载" else "未确认加载"}",
            "附加 DEX 版本：${dexVersion ?: if (clientLoaded) "当前版本未提供" else "无法读取"}",
        ).joinToString("\n")
    }

    private val proxies = WeakHashMap<Activity, WeakReference<Any>>()
    private val observers = WeakHashMap<Activity, (Status) -> Unit>()
    private var proxyClass: Class<*>? = null

    fun install(api: XposedInterface, loader: ClassLoader) {
        val cls = loader.cls("miui.contentcatcher.InterceptorProxy") ?: return
        proxyClass = cls
        val activityRef = cls.field("mActivityRef") ?: return
        val resume = cls.method("notifyActivityResume") ?: return
        api.hook(resume).intercept { chain ->
            val result = chain.proceed()
            val proxy = chain.getThisObject() ?: return@intercept result
            val activity = runCatching { (activityRef.get(proxy) as? WeakReference<*>)?.get() as? Activity }
                .getOrNull() ?: return@intercept result
            activity.runOnUiThread {
                proxies[activity] = WeakReference(proxy)
                refresh(activity)
            }
            result
        }
    }

    fun observe(activity: Activity, observer: (Status) -> Unit) {
        observers[activity] = observer
        refresh(activity)
    }

    private fun refresh(activity: Activity) {
        val observer = observers[activity] ?: return
        val cls = proxyClass
        val proxy = proxies[activity]?.get()
        val worker = if (proxy == null) null else runCatching {
            cls?.field("mHandler")?.get(proxy) as? Handler
        }.getOrNull()
        val check = Runnable {
            val interceptor = checkClient(activity, cls, proxy, worker)
            val status = Status(
                moduleVersion(activity),
                checkService(cls?.classLoader),
                aesVersion(activity),
                interceptor != null,
                interceptor?.let(::dexVersion),
            )
            activity.runOnUiThread {
                if (!activity.isDestroyed && proxies[activity]?.get() === proxy && observers[activity] === observer) {
                    observer(status)
                }
            }
        }
        if (worker == null || !worker.post(check)) Thread(check, "TaplusAesHealth").start()
    }

    private fun checkService(loader: ClassLoader?): String = runCatching {
        val manager = Class.forName("miui.contentcatcher.sdk.ContentCatcherManager", false, loader)
        val instance = manager.getMethod("getInstance").invoke(null)
        val service = manager.getDeclaredMethod("getContentCatcherService")
            .apply { isAccessible = true }.invoke(instance) as? IInterface
        if (service?.asBinder()?.pingBinder() == true) "可连接" else "不可连接"
    }.getOrElse {
        L.w("AesHealth", "AES service check: ${it.cause ?: it}")
        "检查失败"
    }

    @Suppress("DEPRECATION")
    private fun moduleVersion(activity: Activity): String? = runCatching {
        activity.packageManager.getPackageInfo("io.github.peacegm365.TaplusEnhance", 0)
            .versionName?.takeIf { it.isNotBlank() }
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun aesVersion(activity: Activity): String? = runCatching {
        val info = activity.packageManager.getPackageInfo("com.miui.contentcatcher", 0)
        val code = if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        info.versionName?.takeIf { it.isNotBlank() }?.let { "$it ($code)" } ?: code.toString()
    }.onFailure { L.w("AesHealth", "AES package version: ${it.cause ?: it}") }.getOrNull()

    private fun dexVersion(interceptor: Any): String? = runCatching {
        val loader = interceptor.javaClass.classLoader
        val helper = Class.forName("com.taplus.inject.ClientHealth", false, loader)
        if (helper.classLoader !== loader) return null
        (helper.getMethod("version").invoke(null) as? String)?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun checkClient(activity: Activity, cls: Class<*>?, proxy: Any?, worker: Handler?): Any? {
        if (cls == null || proxy == null || worker == null || activity.isDestroyed) return null
        return runCatching {
            val get = cls.getMethod("getInterceptor")
            if (get.invoke(proxy) == null) {
                val state = cls.field("mState")?.get(proxy) ?: return null
                // Use the same initializer as the native gesture, on the AES worker thread.
                val ensure = worker.javaClass.methodsAny("ensureInterceptorCreatedAndReplayState")
                    .singleOrNull { it.parameterCount == 3 } ?: return null
                ensure.invoke(worker, proxy, activity, state)
            }
            val interceptor = get.invoke(proxy) ?: return null
            val method = interceptor.javaClass.getDeclaredMethod("taplusHealth", java.lang.Long.TYPE)
            val challenge = Random.nextLong()
            interceptor.takeIf { method.invoke(it, challenge) == (challenge xor Process.myPid().toLong()) }
        }.getOrElse {
            L.w("AesHealth", "Client DEX check: ${it.cause ?: it}")
            null
        }
    }
}
