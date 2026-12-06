package ai.antigem.data.netcap

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * What the privacy report looks for in the traffic: this phone's real identifiers (advertising ID, each app's Android
 * ID, model and build), plus the installed apps' names (to spot an "installed apps" list being sent). Gathered only
 * when the report is made and handed to the engine over the control channel; the engine keeps them in memory, never
 * on disk, in logs, MCP or the report (the report names the kind of data, never its value).
 */
object NetcapDeviceFacts {

    /** Sends the facts to the engine. [withRoot]: also each captured app's own Android ID (needs root). */
    suspend fun send(context: Context, apps: List<String>, withRoot: Boolean) {
        val facts = collect(context, apps, withRoot)
        runCatching { NetcapManager.send(facts.put("type", "device_facts")) }
    }

    suspend fun collect(context: Context, apps: List<String>, withRoot: Boolean): JSONObject = withContext(Dispatchers.IO) {
        val o = JSONObject()
        advertisingId(context)?.let { o.put("ad_id", it) }
        val ids = JSONObject()
        // before Android 8 every app saw the same Android ID; since then each app (signing key) gets its own
        if (Build.VERSION.SDK_INT < 26) {
            @Suppress("HardwareIds")
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)?.let { id -> apps.forEach { ids.put(it, id) } }
        } else if (withRoot) {
            ssaids(apps).forEach { (pkg, id) -> ids.put(pkg, id) }
        }
        if (ids.length() > 0) o.put("android_ids", ids)
        o.put("model", Build.MODEL).put("brand", Build.BRAND).put("manufacturer", Build.MANUFACTURER)
            .put("device", Build.DEVICE).put("fingerprint", Build.FINGERPRINT)
        val pkgs = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getInstalledApplications(0).map { it.packageName }
        }.getOrDefault(emptyList())
        o.put("packages", JSONArray(pkgs))
        o
    }

    /**
     * The Google advertising ID, read straight from Play services' service (the same call its client library makes);
     * null without Play services, when the user deleted it, or when it doesn't answer in 3 s.
     */
    private suspend fun advertisingId(context: Context): String? = withTimeoutOrNull(3_000) {
        val q = LinkedBlockingQueue<IBinder>(1)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) { service?.let { q.offer(it) } }
            override fun onServiceDisconnected(name: ComponentName?) {}
        }
        val intent = Intent("com.google.android.gms.ads.identifier.service.START").setPackage("com.google.android.gms")
        val bound = runCatching { context.bindService(intent, conn, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
        if (!bound) return@withTimeoutOrNull null
        try {
            val binder = q.poll(3, TimeUnit.SECONDS) ?: return@withTimeoutOrNull null
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken("com.google.android.gms.ads.identifier.internal.IAdvertisingIdService")
                binder.transact(1, data, reply, 0)
                reply.readException()
                reply.readString()?.takeIf { it.isNotBlank() && !it.all { ch -> ch == '0' || ch == '-' } }
            } finally {
                data.recycle(); reply.recycle()
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { context.unbindService(conn) }
        }
    }

    /** Each app's own Android ID (Android 8+), from the system's settings_ssaid.xml: needs root. */
    private fun ssaids(apps: List<String>): Map<String, String> {
        if (apps.isEmpty()) return emptyMap()
        val cmd = "f=/data/system/users/0/settings_ssaid.xml; if command -v abx2xml >/dev/null 2>&1; then abx2xml \"\$f\" - 2>/dev/null || cat \"\$f\"; else cat \"\$f\"; fi"
        val out = runCatching {
            val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            if (!p.waitFor(20, TimeUnit.SECONDS)) p.destroy()
            text
        }.getOrDefault("")
        val want = apps.toSet()
        val found = HashMap<String, String>()
        Regex("<setting [^>]*>").findAll(out).forEach { m ->
            val tag = m.value
            val pkg = Regex("package=\"([^\"]+)\"").find(tag)?.groupValues?.get(1) ?: return@forEach
            val value = Regex(" value=\"([^\"]+)\"").find(tag)?.groupValues?.get(1) ?: return@forEach
            if (pkg in want) found[pkg] = value
        }
        return found
    }
}
