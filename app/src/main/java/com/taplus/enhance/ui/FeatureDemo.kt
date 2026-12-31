package com.taplus.enhance.ui

import android.content.Context
import android.graphics.*
import android.util.Base64
import android.widget.ImageView
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.airbnb.lottie.LottieAnimationView
import com.airbnb.lottie.LottieComposition
import com.airbnb.lottie.LottieCompositionFactory
import com.taplus.enhance.config.Config
import com.taplus.enhance.halo.HaloRoutes
import com.taplus.enhance.halo.HaloDock
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.ByteArrayOutputStream

private enum class Guide(val title: String, val source: String = "one_finger") {
    Hold("单指长按抓取"), TwoFinger("双指长按抓取", "double_finger"),
    DoubleTap("双击抓取"), TripleTap("三击抓取"),
    Drag("长按拖拽"), Layout("布局捕获"), Copy("复制直达", "copy"),
}

@Composable
internal fun FeatureDemo(route: String, modes: Int) {
    val pages = remember(route, modes) {
        if (route != "传送门功能") listOf(Guide.Copy) else buildList {
            if (modes and Config.SINGLE_HOLD != 0) add(Guide.Hold)
            if (modes and Config.TWO_HOLD != 0) add(Guide.TwoFinger)
            if (modes and Config.DOUBLE_TAP != 0) add(Guide.DoubleTap)
            if (modes and Config.TRIPLE_TAP != 0) add(Guide.TripleTap)
            add(Guide.Drag)
            add(Guide.Layout)
        }
    }
    val pager = rememberPagerState { pages.size }
    val scope = rememberCoroutineScope()
    val colors = MiuixTheme.colorScheme
    AppCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(top = 16.dp)) {
            HorizontalPager(state = pager, modifier = Modifier.fillMaxWidth(), beyondViewportPageCount = 1) { page ->
                val guide = pages[page]
                val settled = !pager.isScrollInProgress
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.fillMaxWidth().height(288.dp), contentAlignment = Alignment.Center) {
                        key(guide, isSystemInDarkTheme()) {
                            GuidePlayback(guide, settled, pager.settledPage == page, pages.size == 1) {
                                if (pages.size > 1) scope.launch { pager.animateScrollToPage((page + 1) % pages.size) }
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(guide.title, fontSize = 13.sp, color = colors.onSurfaceVariantSummary)
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 14.dp), horizontalArrangement = Arrangement.Center) {
                if (pages.size > 1) repeat(pages.size) { i ->
                    Box(Modifier.padding(horizontal = 3.dp).size(6.dp).background(
                        colors.onSurface.copy(alpha = if (i == pager.currentPage) .75f else .2f), CircleShape))
                }
            }
        }
    }
}

@Composable
private fun GuidePlayback(guide: Guide, settled: Boolean, active: Boolean, loop: Boolean, done: () -> Unit) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val asset = "${guide.source}_phone_${if (dark) "dark" else "light"}.json"
    val result by produceState<Result<LottieComposition>?>(null, guide, asset) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val host = context.packageManager.getResourcesForApplication(Config.HOST)
                val json = host.assets.open(asset).bufferedReader().use { JSONObject(it.readText()) }
                json.put("fr", json.getDouble("fr") * .9)
                when (guide) {
                    Guide.DoubleTap, Guide.TripleTap -> {
                        val layers = json.layers()
                        val touch = layers.first { it.getString("nm") == "touch 4" }.transform()
                        // End the last tap at the host bubble's entrance (frame 105).
                        val starts = if (guide == Guide.DoubleTap) listOf(80, 97) else listOf(63, 80, 97)
                        json.put("ip", starts.first() - 12)
                        touch.put("o", motion(*starts.flatMap {
                            listOf(it to v(0), it + 3 to v(100), it + 6 to v(100), it + 8 to v(0))
                        }.toTypedArray()))
                        touch.put("s", motion(*starts.flatMap {
                            listOf(it to v(130,130,100), it + 4 to v(95,95,100), it + 8 to v(115,115,100))
                        }.toTypedArray()))
                        layers.first { it.getString("nm") == "circle 3" }.put("hd", true)
                    }
                    Guide.Drag -> json.dragScene(context)
                    Guide.Layout -> json.layoutScene(dark)
                    else -> Unit
                }
                val parsed = LottieCompositionFactory.fromJsonStringSync(json.toString(), null)
                parsed.value ?: error(parsed.exception.toString())
            }.onFailure { android.util.Log.w("TaplusGuide", asset, it) }
        }
    }
    val composition = result?.getOrNull() ?: run {
        if (result != null) Text("演示动画暂不可用")
        return
    }
    val view = remember(composition) { LottieAnimationView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        setComposition(composition)
    } }
    AndroidView(factory = { view }, modifier = Modifier.fillMaxHeight().aspectRatio(392f / 772f, true))
    // Let Compose own the playhead. Freeze the outgoing frame while the pager moves.
    LaunchedEffect(settled, active, composition) {
        if (!settled) return@LaunchedEffect
        if (!active) {
            view.progress = 0f
            return@LaunchedEffect
        }
        do {
            val start = withFrameMillis { it } - (view.progress * composition.duration).toLong()
            do {
                val progress = withFrameMillis { (it - start) / composition.duration.toFloat() }.coerceIn(0f, 1f)
                view.progress = progress
            } while (progress < 1f)
            if (loop) view.progress = 0f
        } while (loop)
        done()
    }
}

private fun fixed(value: Any) = JSONObject().put("a", 0).put("k", value)
private fun v(vararg values: Number) = JSONArray(values.toList())
private fun motion(vararg frames: Pair<Int, JSONArray>) = JSONObject().put("a", 1).put("k", JSONArray().apply {
    frames.forEach { (time, value) ->
        put(JSONObject().put("t", time).put("s", value)
            .put("o", JSONObject().put("x", .33).put("y", 0))
            .put("i", JSONObject().put("x", .67).put("y", 1)))
    }
})
private fun JSONObject.layers() = getJSONArray("layers").let { a -> List(a.length()) { a.getJSONObject(it) } }
private fun JSONObject.transform() = getJSONObject("ks")
private fun JSONObject.image(id: String, bitmap: Bitmap) {
    val bytes = ByteArrayOutputStream().apply { bitmap.compress(Bitmap.CompressFormat.PNG, 100, this) }
    getJSONArray("assets").put(JSONObject().put("id", id).put("w", bitmap.width).put("h", bitmap.height)
        .put("u", "").put("p", "data:image/png;base64," + Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)))
}
private fun sprite(index: Int, id: String, pos: JSONObject, start: Int, end: Int, scale: JSONObject = fixed(v(50,50))) =
    JSONObject().put("ind", index).put("ty", 2).put("nm", id).put("refId", id).put("ip", start).put("op", end)
        .put("st", 0).put("sr", 1).put("ks", JSONObject().put("p", pos).put("s", scale).put("o", fixed(100)))

private fun artwork(w: Int, h: Int, draw: Canvas.() -> Unit): Bitmap =
    Bitmap.createBitmap(w * 2, h * 2, Bitmap.Config.ARGB_8888).also { Canvas(it).apply { scale(2f,2f); draw() } }

private suspend fun JSONObject.dragScene(ctx: Context) {
    val text = "传送门"
    val routes = HaloRoutes(ctx, ctx.packageName, text, null, {}, {}, {})
    val pins = routes.pins()
    val placeholder = artwork(46, 46) {
        drawRoundRect(0f, 0f, 46f, 46f, 11f, 11f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.GRAY })
    }
    val rail = withContext(Dispatchers.Main) {
        HaloDock(ctx, PointF(), text, null, pins, {}, {}).apply {
            setApps(List(4) { HaloDock.Item("", placeholder) {} })
        }.previewRail()
    }
    image("rail", rail)
    val y = 386 - rail.height / 4
    val target = 386 + rail.height / 4 - 36 // centre of the pinned Copy slot
    val out = JSONArray()
    val source = layers()
    val content = source.first { it.getString("nm") == "icon" }
    for (layer in source) when (layer.getString("nm")) {
        "bottom 2" -> out.put(layer)
        "touch 4" -> {
            val start = layer.transform().getJSONObject("p").getJSONArray("k")
            val path = motion(0 to start, 105 to start, 178 to v(313,target,0))
            layer.transform().put("p",path)
                .put("o", motion(0 to v(0), 8 to v(100), 189 to v(100), 202 to v(0)))
            out.put(layer)
            // Lift the exact host text row, anchored at the press. Only scale changes independently.
            val lifted = JSONObject(content.toString()).put("ind",1001).put("nm","Dragged text")
                .put("ip",96).put("op",202)
            lifted.put("shapes",JSONArray().put(content.getJSONArray("shapes").getJSONObject(1)))
            lifted.transform().put("a",fixed(start)).put("p",path)
                .put("s",motion(96 to v(100,100),105 to v(56,56),178 to v(28,28),202 to v(0,0)))
            out.put(lifted)
            val dock = sprite(1002,"rail",motion(105 to v(302,y),127 to v(280,y)),105,230)
            dock.transform().put("o",motion(105 to v(0),127 to v(100),207 to v(100),230 to v(0)))
            out.put(dock)
        }
        "circle 3" -> out.put(layer.put("op",106))
        "icon" -> out.put(layer)
    }
    put("layers",out).put("op",240)
}

private fun JSONObject.layoutScene(dark: Boolean) {
    val out = JSONArray()
    val layers = layers()
    val icon = layers.first { it.getString("nm") == "icon" }
    val groups = icon.getJSONArray("shapes")
    val bounds = List(groups.length()) { i ->
        val shapes = groups.getJSONObject(i).getJSONArray("it")
        val center = shapes.getJSONObject(shapes.length()-1).getJSONObject("p").getJSONArray("k")
        val vertices = shapes.getJSONObject(0).getJSONObject("ks").getJSONObject("k").getJSONArray("v")
        val rect = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        repeat(vertices.length()) { n ->
            val pt = vertices.getJSONArray(n)
            rect.union((center.getDouble(0)+pt.getDouble(0)).toFloat(),(center.getDouble(1)+pt.getDouble(1)).toFloat())
        }
        rect
    }
    val press = layers.first { it.getString("nm") == "touch 4" }.transform().getJSONObject("p").getJSONArray("k")
    val initial = bounds.indexOfFirst { it.contains(press.getDouble(0).toFloat(), press.getDouble(1).toFloat()) }
    val next = bounds.indices.filter { it != initial }.minBy { bounds[it].centerY() }
    val accent = if (dark) 0xff83afff.toInt() else 0xff2674fa.toInt()
    for (selected in 0..1) {
        image("nodes$selected", artwork(392, 320) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f }
            bounds.forEachIndexed { i, rect ->
                p.color = if (i == (if (selected == 0) initial else next)) accent else Color.WHITE
                drawRect(rect,p)
            }
        })
        image("tabs$selected", artwork(270,52) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (dark) 0xff292a2e.toInt() else Color.WHITE }
            drawRoundRect(0f,0f,270f,52f,26f,26f,p)
            val x = 45f + 180f*selected
            p.color = (accent and 0xffffff) or 0x28000000
            drawRoundRect(x-41,4f,x+41,48f,22f,22f,p)
            p.textAlign = Paint.Align.CENTER; p.textSize = 16f
            listOf("文字识别","图片识别","全局控件").forEachIndexed { i, label ->
                p.color = if (i == selected*2) accent else if (dark) Color.WHITE else Color.DKGRAY
                drawText(label,45f+90*i,32f,p)
            }
        })
    }
    for (layer in layers) {
        when (layer.getString("nm")) {
            "touch 6" -> {
                // The host's third tap now selects the layout tab instead of dismissing the card.
                layer.transform().put("p", fixed(v(286,676)))
                out.put(layer)
                val pick = JSONObject(layer.toString()).put("ind",1010).put("ip",302).put("st",302)
                pick.transform().put("p",fixed(v(bounds[next].centerX(),bounds[next].centerY())))
                for (key in listOf("s","o")) {
                    val frames = pick.transform().getJSONObject(key).getJSONArray("k")
                    repeat(frames.length()) { i -> frames.getJSONObject(i).apply { put("t",getInt("t")+57) } }
                }
                out.put(pick)
                val nav = motion(195 to v(61,954),220 to v(61,650),349 to v(61,650),374 to v(61,954))
                out.put(sprite(1001,"tabs0",nav,195,269)).put(sprite(1002,"tabs1",nav,269,375))
            }
            "Upper level", "Grey" -> {
                val sheet = layer.getString("nm") == "Upper level"
                if (sheet) repeat(2) { layer.getJSONArray("shapes").remove(0) }
                val frames = layer.transform().getJSONObject(if (sheet) "p" else "o").getJSONArray("k")
                frames.getJSONObject(2).put("t",349); frames.getJSONObject(3).put("t",374)
                layer.put("op",380)
            }
            "mask 3", "bottom 2", "icon" -> layer.put("op",380)
        }
        if (layer.getString("nm") == "Grey") {
            // Insert above the dimmed content, not between the sheet and its matte.
            out.put(sprite(1003,"nodes0",fixed(v(0,0)),269,325))
            out.put(sprite(1004,"nodes1",fixed(v(0,0)),325,350))
        }
        out.put(layer)
    }
    put("layers",out).put("op",380)
}
