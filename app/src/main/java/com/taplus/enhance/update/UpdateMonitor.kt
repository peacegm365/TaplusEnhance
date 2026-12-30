package com.taplus.enhance.update

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.pm.PackageInfoCompat
import com.taplus.enhance.R
import com.taplus.enhance.config.Config
import com.taplus.enhance.compose.forModuleCompose
import com.taplus.enhance.util.L
import com.taplus.enhance.runtime.HostWorkers
import com.taplus.enhance.runtime.Runtime

/** The portal already owns network/notification permissions and a long-lived service process. */
internal object UpdateMonitor {
    const val EXTRA_PAGE = "com.taplus.enhance.CHECK_UPDATES"
    const val EXTRA_SETTINGS = "com.taplus.enhance.UPDATE_SETTINGS"
    private const val TESTING = "taplus_enh_update_prerelease"
    private const val CHANNEL = "taplus_module_updates"
    private const val NOTICE = 0x544155
    private const val INTERVAL = 6 * 60 * 60 * 1000L
    private val main = Handler(Looper.getMainLooper())
    private val worker = HostWorkers.Worker()
    private var app: Context? = null
    private var inFlight = false
    private var lastAttempt = 0L
    private var lastChannel: Boolean? = null
    var checking by mutableStateOf(false)
        private set
    var release by mutableStateOf<ReleaseUpdates.Release?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    private val periodic = object : Runnable {
        override fun run() {
            if (Runtime.retired) return
            app?.let { check(it) }
            main.postDelayed(this, INTERVAL)
        }
    }

    fun acceptsTesting(ctx: Context): Boolean = Config.globalString(ctx, TESTING) == "true"

    fun setAcceptsTesting(ctx: Context, enabled: Boolean): Boolean {
        if (!Config.putGlobalString(ctx, TESTING, enabled.toString())) return false
        android.util.Log.i("TaplusUpdateChannel", "refresh")
        release = release?.takeIf { enabled || !it.testing }
        ctx.getSystemService(NotificationManager::class.java).cancel(NOTICE)
        check(ctx, force = true)
        return true
    }

    @Suppress("DEPRECATION")
    fun installedVersionCode(ctx: Context): Long? = runCatching {
        PackageInfoCompat.getLongVersionCode(ctx.packageManager.getPackageInfo(Config.MODULE, 0))
    }.getOrNull()

    fun isNewer(candidate: ReleaseUpdates.Release, current: Long?): Boolean =
        current != null && candidate.versionCode > current

    fun pageIntent(ctx: Context): Intent = Intent().setClassName(Config.HOST,
        "com.miui.contentextension.setting.activity.MainSettingsActivity")
        .putExtra(EXTRA_PAGE, true)

    fun start(ctx: Context) {
        if (Runtime.retired) return
        if (app == null) {
            app = ctx.applicationContext
            main.post(periodic)
        }
    }

    fun retire() { main.removeCallbacksAndMessages(null); app = null }

    fun check(ctx: Context, force: Boolean = false) {
        if (Runtime.retired || inFlight) return
        val testing = acceptsTesting(ctx)
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && lastChannel == testing && now - lastAttempt < INTERVAL) return
        lastAttempt = now
        lastChannel = testing
        inFlight = true
        checking = true
        error = null
        val context = ctx.applicationContext
        worker.execute {
            val result = runCatching { ReleaseUpdates.fetch(testing) }
            main.post {
                if (Runtime.retired) return@post
                inFlight = false
                checking = false
                if (acceptsTesting(context) != testing) {
                    check(context, force = true)
                    return@post
                }
                result.onSuccess { candidate ->
                    release = candidate
                    if (candidate != null && isNewer(candidate, installedVersionCode(context))) {
                        runCatching { notifyUpdate(context, candidate) }
                            .onFailure { L.w("Updates", "notification: $it") }
                    } else context.getSystemService(NotificationManager::class.java).cancel(NOTICE)
                }.onFailure {
                    lastChannel = null
                    error = if (it is IllegalStateException && it.message?.startsWith("更新") == true) it.message
                        else context.forModuleCompose().getString(R.string.update_check_failed)
                    L.w("Updates", "check: $it")
                }
            }
        }
    }

    fun notification(ctx: Context, candidate: ReleaseUpdates.Release): Notification {
        val manager = ctx.getSystemService(NotificationManager::class.java)
        val resources = ctx.forModuleCompose()
        manager.createNotificationChannel(NotificationChannel(CHANNEL,
            resources.getString(R.string.update_channel), NotificationManager.IMPORTANCE_DEFAULT))
        val target = PendingIntent.getActivity(ctx, NOTICE, pageIntent(ctx),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(Icon.createWithResource(ctx, android.R.drawable.stat_sys_download_done))
            .setContentTitle(resources.getString(R.string.update_notification_title, candidate.version))
            .setContentText(resources.getString(R.string.update_notification_summary))
            .setContentIntent(target).setAutoCancel(true).setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_RECOMMENDATION).build()
    }

    private fun notifyUpdate(ctx: Context, candidate: ReleaseUpdates.Release) {
        val manager = ctx.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        val prefs = ctx.getSharedPreferences(CHANNEL, Context.MODE_PRIVATE)
        if (prefs.getLong("notifiedCode", 0L) == candidate.versionCode) return
        val notice = notification(ctx, candidate)
        if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return
        manager.notify(NOTICE, notice)
        prefs.edit().putLong("notifiedCode", candidate.versionCode).apply()
    }
}
