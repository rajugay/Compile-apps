package ai.antigem.ui.attention

import ai.antigem.data.attention.AgentNotifier
import ai.antigem.i18n.L
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.search.SearchableSetting
import ai.antigem.ui.settings.search.searchableSetting
import ai.antigem.ui.components.mergedIntoRow
import ai.antigem.ui.components.toggleRowSemantics
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat

/** Settings → Agents: notifications and the in-app banner when a chat needs you or finishes ([AgentNotifier]). */
@Composable
fun ChatAlertsSettings() {
    val context = LocalContext.current
    val on by AgentNotifier.notificationsOn.collectAsState()
    val needsYou by AgentNotifier.notifyNeedsYou.collectAsState()
    val finished by AgentNotifier.notifyFinished.collectAsState()
    val banner by AgentNotifier.inAppBanner.collectAsState()
    val allowed = NotificationManagerCompat.from(context).areNotificationsEnabled()
    val openSystem = {
        val intent = if (Build.VERSION.SDK_INT >= 26) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(android.net.Uri.parse("package:" + context.packageName))
        }
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        Unit
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            SearchableSetting(SettingsSection.AGENTS, L.attention.settings.chatNotifications, hint = L.attention.settings.chatNotificationsInfo, keywords = "alerts push notify") {
                AlertRow(L.attention.settings.chatNotifications, L.attention.settings.chatNotificationsInfo, on, AgentNotifier::setNotificationsOn)
            }
            if (on) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                if (!allowed) {
                    Text(
                        L.attention.settings.notificationsOff,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.fillMaxWidth().clickable(onClick = openSystem).padding(horizontal = 14.dp, vertical = 10.dp)
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                }
                SearchableSetting(SettingsSection.AGENTS, L.attention.settings.needsYou, hint = L.attention.settings.needsYouInfo, keywords = "approval question alert") {
                    AlertRow(L.attention.settings.needsYou, L.attention.settings.needsYouInfo, needsYou, AgentNotifier::setNotifyNeedsYou)
                }
                SearchableSetting(SettingsSection.AGENTS, L.attention.settings.finished, hint = L.attention.settings.finishedInfo, keywords = "done complete alert reply") {
                    AlertRow(L.attention.settings.finished, L.attention.settings.finishedInfo, finished, AgentNotifier::setNotifyFinished)
                }
                SearchableSetting(SettingsSection.AGENTS, L.attention.settings.banner, hint = L.attention.settings.bannerInfo, keywords = "in-app popup top notification") {
                    AlertRow(L.attention.settings.banner, L.attention.settings.bannerInfo, banner, AgentNotifier::setInAppBanner)
                }
                Column(
                    Modifier.searchableSetting(SettingsSection.AGENTS, L.attention.settings.soundAndPopUp, hint = L.attention.settings.soundAndPopUpInfo, keywords = "ringtone notification channel android")
                        .fillMaxWidth().clickable(onClick = openSystem).padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Text(L.attention.settings.soundAndPopUp, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(L.attention.settings.soundAndPopUpInfo, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun AlertRow(title: String, info: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.toggleRowSemantics(checked, onChange).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(info, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange, modifier = Modifier.mergedIntoRow())
    }
}
