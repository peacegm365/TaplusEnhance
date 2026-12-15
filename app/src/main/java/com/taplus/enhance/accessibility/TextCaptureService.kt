package com.taplus.enhance.accessibility

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PointF
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.ResultReceiver
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.taplus.enhance.util.L

/** No event subscription. The receiver exists only while the user has enabled the service. */
@android.annotation.TargetApi(34)
class TextCaptureService : AccessibilityService() {
    private var worker: HandlerThread? = null

    override fun onServiceConnected() {
        if (worker != null) return
        setCacheEnabled(false)
        val thread = HandlerThread("TaplusText").apply { start() }
        worker = thread
        registerReceiver(receiver, IntentFilter(CaptureRequest.READ), null, Handler(thread.looper), RECEIVER_NOT_EXPORTED)
    }

    override fun onUnbind(intent: Intent): Boolean {
        if (worker != null) unregisterReceiver(receiver)
        worker?.quit()
        worker = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val reply = intent.getParcelableExtra("reply", ResultReceiver::class.java) ?: return
            val until = intent.getLongExtra("until", 0)
            val result = runCatching {
                if (SystemClock.uptimeMillis() >= until ||
                    getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false ||
                    getSystemService(PowerManager::class.java)?.isInteractive != true) return@runCatching null
                val pkg = intent.getStringExtra("package") ?: return@runCatching null
                val points = intent.getParcelableArrayListExtra("points", PointF::class.java) ?: return@runCatching null
                val root = getRootInActiveWindow(0) ?: return@runCatching null
                if (root.packageName?.toString() != pkg) return@runCatching null
                NodeSearch(pkg, points, until, 6 * resources.displayMetrics.density).find(root)
            }.onFailure { L.w("Capture", "query unavailable: ${it.javaClass.simpleName}") }.getOrNull()
            reply.send(0, result?.takeIf { SystemClock.uptimeMillis() < until })
        }
    }
}

@android.annotation.TargetApi(34)
private class NodeSearch(
    val pkg: String, val points: List<PointF>, val until: Long, val slop: Float,
) {
    private val center = PointF(points.map { it.x }.average().toFloat(), points.map { it.y }.average().toFloat())
    private var remaining = 128
    private var blocked = false
    private var best: Bundle? = null
    private var bestRank = Int.MAX_VALUE
    private var bestArea = Long.MAX_VALUE

    fun find(root: AccessibilityNodeInfo): Bundle? {
        visit(root, Rect().also(root::getBoundsInScreen), null, 0)
        return best.takeUnless { blocked || remaining < 0 }
    }

    private fun visit(node: AccessibilityNodeInfo, bounds: Rect, parent: Rect?, depth: Int) {
        if (depth > 32 || bounds.isEmpty || !node.isVisibleToUser) return
        fun contains(point: PointF) = bounds.contains(point.x.toInt(), point.y.toInt())
        val rank = when {
            contains(center) -> 0
            points.any(::contains) -> 1
            center.x >= bounds.left - slop && center.x < bounds.right + slop &&
                center.y >= bounds.top - slop && center.y < bounds.bottom + slop -> 2
            else -> return
        }
        if (node.isPassword || node.isAccessibilityDataSensitive || node.packageName?.toString() != pkg) {
            if (rank < 2) blocked = true
            return
        }
        // A group can expose one multiline label and separate controls in the opposite column.
        // Collect only geometry for siblings. Never fetch a subtree just to score its parent.
        val controls = if (node.childCount > 0 && !node.isScrollable &&
            node.contentDescription?.contains('\n') == true) mutableListOf<Rect>() else null
        for (i in 0 until node.childCount) {
            if (blocked || remaining-- <= 0 || SystemClock.uptimeMillis() >= until) return
            val child = node.getChild(i, 0) ?: continue
            val rect = Rect().also(child::getBoundsInScreen)
            if (controls != null && child.isVisibleToUser && child.isClickable && !child.isPassword &&
                !child.isAccessibilityDataSensitive && child.packageName?.toString() == pkg && !rect.isEmpty) controls.add(rect)
            visit(child, rect, bounds, depth + 1)
        }
        if (blocked || rank > bestRank || depth == 0 || node.isShowingHintText || node.isScrollable ||
            node.className == "android.widget.ImageView" || node.className == "android.widget.ImageButton") return
        val value = node.text?.takeUnless { it.isBlank() }
        val raw = value ?: node.contentDescription?.takeUnless { it.isBlank() } ?: return
        if (raw.length > 32768) return
        val row = controls != null && value == null
        val text = if (row) {
            if (parent == null || controls.size != node.childCount) return
            LabelRows.at(raw.toString(), bounds, parent, controls, center) ?: return
        } else raw.toString()
        val area = bounds.width().toLong() * bounds.height()
        if (rank == bestRank && area >= bestArea) return
        bestRank = rank
        bestArea = area
        best = Bundle().apply {
            putString("text", text)
            putParcelable("bounds", bounds)
            putBoolean("row", row)
        }
    }
}
