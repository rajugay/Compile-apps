package ai.antigem.data.vscreen

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import ai.antigem.R
import ai.antigem.i18n.L
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * While the virtual screen exists: an ongoing, silent notification "AI is using a virtual screen · <app>" with Watch
 * and Stop, so a hidden screen is never secret (docs/vscreen/04-preview-ui.md).
 */
object VScreenNotice {
    private const val CHANNEL = "vscreen"
    private const val NOTIF_ID = 7411
    const val ACTION_STOP = "ai.antigem.vscreen.STOP"

    @Volatile private var lastApp: String? = null

    /** Shows, updates or removes the notification for the current state; [app] = the app in front there. */
    fun update(context: Context, app: String? = lastApp) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val s = VScreen.state.value
        if (!s.running) {
            lastApp = null
            nm.cancel(NOTIF_ID)
            return
        }
        lastApp = app
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, L.vscreen.notice.channel, NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            })
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val watch = PendingIntent.getActivity(context, 41, Intent(context, ai.antigem.ui.vscreen.VScreenActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags)
        val stop = PendingIntent.getBroadcast(context, 42, Intent(context, VScreenStopReceiver::class.java).setAction(ACTION_STOP), flags)
        val text = app?.let { appLabel(context, it) }?.let { L.vscreen.notice.inFront(it) } ?: L.vscreen.notice.noApp
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notif_antigem)
            .setContentTitle(L.vscreen.notice.title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(watch)
            .addAction(0, L.vscreen.notice.watch, watch)
            .addAction(0, L.vscreen.notice.stop, stop)
            .build()
        runCatching { nm.notify(NOTIF_ID, n) }
    }

    private fun appLabel(context: Context, pkg: String): String = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)
}

/** The notification's Stop. */
class VScreenStopReceiver : BroadcastReceiver() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != VScreenNotice.ACTION_STOP) return
        val pending = goAsync()
        scope.launch {
            try {
                VScreen.init(context)
                VScreen.stop()
            } finally {
                pending.finish()
            }
        }
    }
}
