package com.taplus.enhance.accessibility

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.PointF
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.ResultReceiver
import android.os.SystemClock
import android.view.accessibility.AccessibilityManager
import com.taplus.enhance.config.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Only the portal requests a pick. Only system_server can forward it to the connected service. */
internal object CaptureRequest {
    const val CHECK = "${Config.MODULE}.CHECK_WINDOW"
    const val READ = "${Config.MODULE}.READ_TEXT"
    const val TIMEOUT_MS = 150L

    data class Hit(val text: String, val bounds: Rect, val row: Boolean)

    fun enabled(ctx: Context): Boolean = Build.VERSION.SDK_INT >= 34 &&
        ctx.getSystemService(AccessibilityManager::class.java)
            ?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            ?.any { it.resolveInfo.serviceInfo.packageName == Config.MODULE } == true

    // Run on the existing OCR worker. A disconnected or stalled provider must not block the UI.
    fun query(ctx: Context, target: ComponentName, points: List<PointF>, until: Long): Hit? {
        if (Build.VERSION.SDK_INT < 34 || points.isEmpty() || SystemClock.uptimeMillis() >= until || !enabled(ctx)) return null
        val done = CountDownLatch(1)
        var reply: Bundle? = null
        val callback = object : ResultReceiver(null) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                reply = resultData
                done.countDown()
            }
        }
        val intent = Intent(CHECK).setPackage("android").addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            .putExtra("target", target).putParcelableArrayListExtra("points", ArrayList(points))
            .putExtra("reply", callback).putExtra("until", until)
        ctx.sendBroadcast(intent, null, BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle())
        if (!done.await(until - SystemClock.uptimeMillis(), TimeUnit.MILLISECONDS) || SystemClock.uptimeMillis() >= until) return null
        val data = reply ?: return null
        val text = data.getString("text")?.takeIf { it.isNotBlank() } ?: return null
        val bounds = data.getParcelable("bounds", Rect::class.java) ?: return null
        return Hit(text, bounds, data.getBoolean("row"))
    }

    @android.annotation.TargetApi(34)
    fun gate(allowed: (ComponentName, List<PointF>) -> Boolean) = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            runCatching {
                if (sentFromPackage != Config.HOST || sentFromUid != context.packageManager.getPackageUid(Config.HOST, 0)) return
                val reply = intent.getParcelableExtra("reply", ResultReceiver::class.java) ?: return
                val target = intent.getParcelableExtra("target", ComponentName::class.java) ?: return
                val points = intent.getParcelableArrayListExtra("points", PointF::class.java) ?: return
                val until = intent.getLongExtra("until", 0)
                if (until - SystemClock.uptimeMillis() !in 1..TIMEOUT_MS || points.size !in 1..2 ||
                    !points.all { it.x.isFinite() && it.y.isFinite() } || !allowed(target, points)) {
                    reply.send(0, null)
                    return
                }
                context.sendBroadcast(Intent(READ).setPackage(Config.MODULE).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra("package", target.packageName).putParcelableArrayListExtra("points", points)
                    .putExtra("until", until).putExtra("reply", reply))
            }
        }
    }
}
