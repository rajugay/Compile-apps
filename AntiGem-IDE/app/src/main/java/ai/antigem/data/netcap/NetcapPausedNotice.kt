package ai.antigem.data.netcap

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
import org.json.JSONObject

/**
 * A request or response waits at a breakpoint while no AntiGem window is on screen: a heads-up notification with
 * Continue, Drop and Open, so it isn't missed (the app under test waits until the breakpoint's time runs out). The
 * engine tells the app on the control channel (`{"type":"paused","count":N,"items":[…]}`, newest first).
 */
object NetcapPausedNotice {
    private const val CHANNEL = "netcap_breakpoints"
    private const val NOTIF_ID = 7311
    const val ACTION_CONTINUE = "ai.antigem.netcap.PAUSED_CONTINUE"
    const val ACTION_DROP = "ai.antigem.netcap.PAUSED_DROP"
    const val EXTRA_ID = "id"

    data class Item(val id: String, val phase: String, val method: String, val url: String, val app: String)

    @Volatile private var last: List<Item> = emptyList()

    /** From the engine's "paused" message. */
    fun onMessage(context: Context, m: JSONObject) {
        val arr = m.optJSONArray("items")
        val items = (0 until (arr?.length() ?: 0)).mapNotNull { i ->
            val o = arr?.optJSONObject(i) ?: return@mapNotNull null
            Item(o.optString("id"), o.optString("phase"), o.optString("method"), o.optString("url"), o.optString("app"))
        }
        // sound/heads-up only for a newly paused item, not when one was resolved
        val fresh = items.any { n -> last.none { it.id == n.id } }
        last = items
        update(context, m.optInt("count", items.size), alert = fresh)
    }

    /** Shows / updates / removes the notification; nothing while an AntiGem window shows the page itself. */
    fun update(context: Context, count: Int = last.size, alert: Boolean = false) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val first = last.firstOrNull()
        if (count <= 0 || first == null || ai.antigem.ui.netcap.NetFloating.anyWindowVisible()) {
            nm.cancel(NOTIF_ID)
            return
        }
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, L.netcap.ui.pausedChannel, NotificationManager.IMPORTANCE_HIGH))
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        fun act(action: String, code: Int) = PendingIntent.getBroadcast(
            context, code, Intent(context, NetcapPausedReceiver::class.java).setAction(action).putExtra(EXTRA_ID, first.id), flags
        )
        // Open: that paused item in the window used last
        val open = PendingIntent.getActivity(context, 33, ai.antigem.ui.netcap.NetFloating.openIntent(context, pausedId = first.id), flags)
        val title = if (first.phase == "response") L.netcap.ui.pausedResponse else L.netcap.ui.pausedRequest
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notif_antigem)
            .setContentTitle(if (count > 1) L.netcap.ui.pausedNoticeMany(count) else title)
            .setContentText("${first.method} ${first.url}".trim())
            .setStyle(NotificationCompat.BigTextStyle().bigText("${first.method} ${first.url}".trim() +
                (if (first.app.isNotEmpty()) "\n" + first.app else "")))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setOnlyAlertOnce(!alert)
            .setAutoCancel(true)
            .setContentIntent(open)
            .addAction(0, L.netcap.ui.continueButton, act(ACTION_CONTINUE, 31))
            .addAction(0, L.netcap.ui.drop, act(ACTION_DROP, 32))
            .addAction(0, L.netcap.ui.openShort, open)
            .build()
        runCatching { nm.notify(NOTIF_ID, n) }
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
    }
}

/** The notification's Continue / Drop: resolves that paused item in the engine. */
class NetcapPausedReceiver : BroadcastReceiver() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(NetcapPausedNotice.EXTRA_ID) ?: return
        val action = when (intent.action) {
            NetcapPausedNotice.ACTION_CONTINUE -> "continue"
            NetcapPausedNotice.ACTION_DROP -> "drop"
            else -> return
        }
        val pending = goAsync()
        scope.launch {
            try {
                runCatching { NetcapApi.post("/v1/ui/paused/resolve", JSONObject().put("id", id).put("action", action)) }
                runCatching { NetStore.loadPaused() }
            } finally {
                pending.finish()
            }
        }
    }
}
