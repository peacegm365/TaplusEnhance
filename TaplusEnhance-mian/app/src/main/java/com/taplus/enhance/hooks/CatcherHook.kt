package com.taplus.enhance.hooks

import android.content.Context
import android.os.IInterface
import android.provider.Settings
import com.taplus.enhance.config.Config
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject

/** Keeps the host's pick jobs enabled and fills missing native page configuration. */
object CatcherHook {
    private const val SVC = "com.miui.contentcatcher.ContentCatcherService"
    private const val CFG_A = "com.miui.contentcatcher.service.config.a"
    private const val JOB_TEXT = "text_pick"
    private const val JOB_IMAGE = "image_pick"
    private val PICK_FEATURES = setOf("pick_mode", "image_pick_mode")

    @Volatile private var installed = false

    fun install(api: XposedInterface, cl: ClassLoader) {
        if (installed) return
        installed = true

        val svc = cl.cls(SVC) ?: run { L.w("Catcher", "$SVC missing"); return }

        val contextField = svc.field("b")
        val cfgClass = cl.cls(CFG_A)
        svc.methodsAny("getPageConfig").filter { it.parameterCount == 1 }.forEach { m ->
            api.hook(m).intercept { chain ->
                val ctx = runCatching { contextField?.get(chain.getThisObject()) as? Context }.getOrNull()
                    ?: chain.ctxFromArg()
                if (!Config.get(ctx, Config.CATCHER_JOBS)) return@intercept chain.proceed()
                val templates = cfgClass?.let(::armHostJobs).orEmpty()
                val result = chain.proceed()
                if (ctx == null || templates.isEmpty() || result == null) {
                    val token = chain.getArg(0)
                    L.w("Catcher", "page configuration: package=${token.callNoArgs("getPkgName")} " +
                        "context=${ctx != null} templates=${templates.size} nativeConfig=${result != null}")
                }
                runCatching {
                    val available = templates.ifEmpty { cfgClass?.let(::armHostJobs).orEmpty() }
                    completePageConfig(ctx, chain.getArg(0), m.returnType, result, available)
                }
                    .onFailure { L.w("Catcher", "page fallback failed: ${it.javaClass.simpleName}") }
                    .getOrDefault(result)
            }
            L.i("Catcher", "getPageConfig hooked")
        }

        svc.methodsAny("onContentCatched").filter { it.parameterCount == 1 }.forEach { m ->
            api.hook(m).intercept { chain ->
                runCatching {
                    val content = chain.getArg(0) ?: return@runCatching
                    val keys = (content.fieldDeep("mResultMap")?.get(content) as? Map<*, *>)?.keys.orEmpty()
                    val text = "${Config.HOST}#$JOB_TEXT#pick_mode" in keys
                    val image = "${Config.HOST}#$JOB_IMAGE#image_pick_mode" in keys
                    if (text || image) {
                        val token = content.callNoArgs("getInjectorToken")
                        L.i("Catcher", "native pick ${token.callNoArgs("getPkgName")}/${token.callNoArgs("getActivityName")}: text=$text image=$image")
                    }
                }
                chain.proceed()
            }
        }

        svc.methodsAny("updateClientConfig").forEach { m ->
            api.hook(m).intercept { chain ->
                if (m.parameterCount == 3 && chain.getArg(2) == false && chain.getArg(0) == Config.HOST &&
                    Config.get(runCatching { contextField?.get(chain.getThisObject()) as? Context }.getOrNull()
                        ?: chain.ctxFromArg(), Config.CATCHER_JOBS)) {
                    val job = chain.getArg(1)
                    if (job == JOB_TEXT || job == JOB_IMAGE) {
                        L.d("Catcher", "updateClientConfig($job, false) -> true")
                        return@intercept chain.proceed(
                            arrayOf<Any>(Config.HOST, job, true),
                        )
                    }
                }
                chain.proceed()
            }
            L.i("Catcher", "updateClientConfig hooked")
        }
    }

    /** Snapshot registrations under the registry's lock, then notify without holding the hub lock. */
    internal fun refreshInjectedPages(cl: ClassLoader) {
        runCatching {
            val hubClass = requireNotNull(cl.cls("w.a"))
            val hub = hubClass.field("f")?.get(null) ?: return
            val registry = requireNotNull(hubClass.field("b")?.get(hub))
            val callbacks = requireNotNull(registry.javaClass.method("c")).invoke(registry) as List<*>
            val callbackType = requireNotNull(cl.cls("miui.contentcatcher.sdk.injector.IContentDecorateCallback"))
            val paramType = requireNotNull(cl.cls("miui.contentcatcher.sdk.DecorateContentParam"))
            val update = requireNotNull(callbackType.method("updateContent", paramType))
            var notified = 0
            for (callback in callbacks.filterIsInstance<IInterface>().distinctBy { it.asBinder() }) {
                runCatching { update.invoke(callback, null) }
                    .onSuccess { notified++ }
                    .onFailure { L.w("Catcher", "AES page refresh skipped: ${(it.cause ?: it).javaClass.simpleName}") }
            }
            L.i("Catcher", "requested refresh of $notified existing AES page callbacks")
        }.onFailure { L.w("Catcher", "AES refresh failed: $it") }
    }

    private fun armHostJobs(cfg: Class<*>): List<Any> = runCatching {
        val instance = cfg.getDeclaredField("g").apply { isAccessible = true }.get(null)
            ?: return emptyList()
        val jobs = instance.fieldDeep("c")?.get(instance) as? Iterable<*> ?: return emptyList()
        buildList {
            for (job in jobs) {
                if (job == null || job.fieldText("b") != Config.HOST) continue
                val tag = job.fieldText("c")
                if (tag != JOB_TEXT && tag != JOB_IMAGE) continue
                job.fieldDeep("a")?.setBoolean(job, true)
                val features = job.fieldDeep("g")?.get(job) as? Iterable<*> ?: continue
                for (feature in features) {
                    if (feature == null || feature.fieldText("name") !in PICK_FEATURES) continue
                    feature.javaClass.getField("enable").setBoolean(feature, true)
                    add(feature)
                }
            }
        }
    }.onFailure { L.w("Catcher", "arm jobs failed: ${it.javaClass.simpleName}") }.getOrDefault(emptyList())

    private fun completePageConfig(
        ctx: Context?, token: Any?, type: Class<*>, original: Any?, templates: List<Any>,
    ): Any? {
        if (ctx == null || templates.isEmpty()) return original
        val pkg = (token.callNoArgs("getPkgName") as? String)?.takeIf(String::isNotBlank) ?: return original
        val activity = token.callNoArgs("getActivityName") as? String ?: return original
        // Preserve the native launcher/assistant exclusions and per-user opt-outs.
        if (pkg == "com.miui.home" || pkg == "com.miui.personalassistant") return original
        val list = Settings.Global.getString(ctx.contentResolver, "taplus_blacklist")
        if (!list.isNullOrBlank()) {
            val blocked = JSONObject(list).getJSONArray("taplus_blacklist")
            if ((0 until blocked.length()).any { blocked.optString(it) == pkg }) return original
        }
        val features = (original.callNoArgs("getFeatures") as? List<*>).orEmpty().filterNotNull().toMutableList()
        val added = mutableListOf<String>()
        for (template in templates) {
            val name = template.fieldText("name") ?: continue
            if (!allowsPage(template, pkg, activity)) continue
            val target = template.fieldText("target") ?: continue
            val job = template.fieldText("jobTag") ?: continue
            val existing = features.indexOfFirst {
                it.fieldText("target") == target && it.fieldText("jobTag") == job && it.fieldText("name") == name
            }
            if (existing >= 0) {
                val native = features[existing]
                if (native.javaClass.getField("enable").getBoolean(native)) continue
                features[existing] = copyFeature(native, fromTemplate = false)
            } else {
                features.add(copyFeature(template, fromTemplate = true))
            }
            added += name
        }
        if (added.isEmpty()) return original
        val catchers = (original.callNoArgs("getCatchers") as? List<*>).orEmpty()
        val complete = type.getConstructor(ArrayList::class.java, ArrayList::class.java)
            .newInstance(ArrayList(features), ArrayList(catchers))
        L.i("Catcher", "page fallback $pkg/$activity: ${added.joinToString()}")
        return complete
    }

    private fun allowsPage(feature: Any, pkg: String, activity: String): Boolean {
        val page = "$pkg/$activity"
        val denied = feature.callNoArgs("getBlackList") as? Set<*>
        if (denied?.contains(pkg) == true || denied?.contains(page) == true) return false
        val allowed = feature.callNoArgs("getWhiteList") as? Set<*>
        return allowed.isNullOrEmpty() || pkg in allowed || page in allowed
    }

    private fun copyFeature(source: Any, fromTemplate: Boolean): Any {
        val type = source.javaClass
        val copy = type.getConstructor().newInstance()
        for (name in listOf("name", "target", "jobTag")) {
            type.getField(name).let { it.set(copy, it.get(source)) }
        }
        val params = type.getField("mParams")
        val copied = HashMap(params.get(source) as Map<*, *>)
        // Keep native reflection info for this page, but never reuse a template's across pages.
        if (fromTemplate) copied.remove("reflectioninfo")
        params.set(copy, copied)
        type.getField("enable").setBoolean(copy, true)
        return copy
    }

    private fun Any.fieldText(name: String): String? = fieldDeep(name)?.get(this) as? String
}
