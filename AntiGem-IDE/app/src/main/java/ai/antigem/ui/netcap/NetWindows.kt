package ai.antigem.ui.netcap

import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.util.Rational
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.MainActivity
import ai.antigem.R
import ai.antigem.data.netcap.NetStore
import ai.antigem.data.netcap.NetcapCert
import ai.antigem.data.netcap.NetcapManager
import ai.antigem.data.netcap.NetcapVpnService
import ai.antigem.i18n.L
import ai.antigem.theme.AppColors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What the Interceptor window ([ai.antigem.InterceptorActivity]) asks of the main app: the IDE, the chat and Settings
 * live there. MainActivity takes the request when it is on screen.
 */
object NetHandoff {
    sealed interface Req {
        data class Ide(val path: String) : Req
        data class AskAi(val text: String) : Req
        /** Settings → Network Interceptor ([cert]: scrolled to the certificate). */
        data class Settings(val cert: Boolean = false) : Req
    }

    private val _req = MutableStateFlow<Req?>(null)
    val req: StateFlow<Req?> = _req.asStateFlow()

    fun consume() { _req.value = null }

    fun send(context: Context, r: Req) {
        _req.value = r
        runCatching {
            context.startActivity(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
    }
}

/** Settings → Network Interceptor opened to install the certificate: it scrolls there once. */
object NetSettingsJump {
    private val _cert = MutableStateFlow(false)
    val cert: StateFlow<Boolean> = _cert.asStateFlow()
    fun toCert() { _cert.value = true }
    fun consume() { _cert.value = false }
}

/** The picture-in-picture window: tall and narrow (like ProxyPin's), with Pause/Resume and Stop as its buttons. */
@RequiresApi(26)
fun netPipParams(activity: Activity, paused: Boolean, autoEnter: Boolean): PictureInPictureParams {
    val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    val pauseTitle = if (paused) L.netcap.ui.resume else L.common.pause
    val pause = RemoteAction(
        Icon.createWithResource(activity, if (paused) R.drawable.ic_pip_play else R.drawable.ic_pip_pause), pauseTitle, pauseTitle,
        PendingIntent.getService(activity, 21, Intent(activity, NetcapVpnService::class.java).setAction(NetcapVpnService.ACTION_PAUSE), flags)
    )
    val stop = RemoteAction(
        Icon.createWithResource(activity, R.drawable.ic_pip_stop), L.common.stop, L.common.stop,
        PendingIntent.getService(activity, 22, Intent(activity, NetcapVpnService::class.java).setAction(NetcapVpnService.ACTION_STOP), flags)
    )
    val b = PictureInPictureParams.Builder()
        .setAspectRatio(Rational(9, 19))
        .setActions(listOf(pause, stop))
    if (Build.VERSION.SDK_INT >= 31) {
        b.setAutoEnterEnabled(autoEnter)
        b.setSeamlessResizeEnabled(false)
    }
    return b.build()
}

/** Inside the picture-in-picture window: status, count, the latest requests (Android doesn't let it be touched). */
@Composable
fun NetPipContent() {
    val st by NetStore.state.collectAsState()
    val mgr by NetcapManager.state.collectAsState()
    val rows by NetStore.rows.collectAsState()
    val paused by NetStore.paused.collectAsState()
    val color = when {
        !mgr.capturing -> AppColors.textSecondary
        paused.isNotEmpty() -> AppColors.danger
        st.capture.paused -> AppColors.warning
        else -> AppColors.success
    }
    Column(Modifier.fillMaxSize().background(AppColors.background).padding(horizontal = 7.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(color))
            Spacer(Modifier.width(5.dp))
            Text(
                when {
                    !mgr.capturing -> L.netcap.screen.notCapturing
                    st.capture.paused -> L.netcap.ui.paused
                    else -> L.netcap.screen.capturing
                },
                color = AppColors.onBackground, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1
            )
        }
        Text("${st.sessionFlows}", color = AppColors.onBackground, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        Text(L.netcap.ui.requestsWord, color = AppColors.textSecondary, fontSize = 10.sp, maxLines = 1)
        if (paused.isNotEmpty()) {
            Text(L.netcap.ui.tabPausedCount(paused.size), color = AppColors.danger, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
        Spacer(Modifier.height(4.dp))
        HorizontalDivider(color = AppColors.border)
        rows.take(12).forEach { r ->
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (r.kind == "http") r.method.ifEmpty { "?" } else r.kind.uppercase(),
                    color = methodColor(r.method, r.kind), fontSize = 8.5.sp, fontWeight = FontWeight.Bold, fontFamily = Mono, maxLines = 1
                )
                Spacer(Modifier.width(3.dp))
                if (r.status > 0) {
                    Text("${r.status}", color = statusColor(r.status, r.error), fontSize = 8.5.sp, fontFamily = Mono, maxLines = 1)
                    Spacer(Modifier.width(3.dp))
                }
                Text(r.host, color = AppColors.onBackground, fontSize = 9.sp, fontFamily = Mono, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Whether to warn before a capture: no certificate anywhere, and the user hasn't said "don't ask again". */
fun certWarningNeeded(context: Context): Boolean =
    !NetcapManager.Prefs.certNoAsk(context) && !NetcapManager.Prefs.certAuto(context) &&
        NetcapCert.trust(context) == NetcapCert.Trust.NONE

/** A capture is starting without the certificate: HTTPS will show as "not decrypted". */
@Composable
fun CertMissingDialog(onInstall: () -> Unit, onStartAnyway: () -> Unit, onDismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var noAsk by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(L.netcap.cert.missingTitle) },
        text = {
            Column {
                Text(L.netcap.cert.missingText, fontSize = 14.sp)
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp)).clickable { noAsk = !noAsk },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(noAsk, { noAsk = it })
                    Text(L.netcap.cert.dontAskAgain, fontSize = 13.sp)
                }
            }
        },
        confirmButton = { TextButton(onClick = onInstall) { Text(L.netcap.cert.installCert) } },
        dismissButton = {
            Row {
                TextButton(onClick = onDismiss) { Text(L.common.cancel) }
                TextButton(onClick = {
                    if (noAsk) NetcapManager.Prefs.setCertNoAsk(context, true)
                    onStartAnyway()
                }) { Text(L.netcap.cert.startAnyway) }
            }
        }
    )
}
