package ai.antigem.ui.vscreen

import android.content.Intent
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.vscreen.VScreen
import ai.antigem.i18n.L
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.settings.Amber
import ai.antigem.ui.settings.Hint
import ai.antigem.ui.settings.StepCard

/** Settings → Android Automation → 4. Virtual screen (Android 11+; docs/vscreen/04-preview-ui.md). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VScreenSettingsCard(cardBg: Color, cardBorder: BorderStroke, accessReady: Boolean) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(VScreen.isEnabled(context)) }
    var size by remember { mutableStateOf(VScreen.size(context)) }
    var idle by remember { mutableIntStateOf(VScreen.idleMinutes(context)) }
    val state by VScreen.state.collectAsState()

    StepCard(4, L.vscreen.settingsCard.title, if (state.running) L.vscreen.settingsCard.running else if (enabled) L.common.on else L.common.optional,
        cardBg, cardBorder, badgeColor = if (enabled) QuotaGreen else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)) {
        Hint(L.vscreen.settingsCard.hint)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(L.vscreen.settingsCard.useVirtualScreen, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Switch(
                checked = enabled,
                // needs shell access to turn on; turning off always works
                enabled = enabled || accessReady,
                onCheckedChange = { on -> VScreen.setEnabled(context, on); enabled = on }
            )
        }
        if (!accessReady) Text(L.vscreen.settingsCard.needsShellAccess, fontSize = 12.sp, color = Amber)
        if (!enabled) return@StepCard

        Text(L.vscreen.settingsCard.size, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            VScreen.Size.entries.forEach { s ->
                val (w, h, _) = remember(s) { VScreen.pixelsFor(context, s) }
                val label = when (s) {
                    VScreen.Size.LIGHT -> L.vscreen.settingsCard.light
                    VScreen.Size.BALANCED -> L.vscreen.settingsCard.balanced
                    VScreen.Size.SHARP -> L.vscreen.settingsCard.sharp
                }
                FilterChip(
                    selected = s == size,
                    onClick = { VScreen.setSize(context, s); size = s },
                    label = { Text("$label · $w × $h", fontSize = 12.5.sp) }
                )
            }
        }
        if (state.running && VScreen.pixelsFor(context, size).first != state.width) Hint(L.vscreen.settingsCard.sizeNextStart)

        Text(L.vscreen.settingsCard.stopAfterIdle, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(5, 10, 30, 0).forEach { m ->
                FilterChip(
                    selected = m == idle,
                    onClick = { VScreen.setIdleMinutes(context, m); idle = m },
                    label = { Text(if (m == 0) L.vscreen.settingsCard.never else L.vscreen.settingsCard.minutes(m), fontSize = 12.5.sp) }
                )
            }
        }
        if (Build.VERSION.SDK_INT < 34) Text(L.vscreen.settingsCard.olderAndroidNote, fontSize = 12.sp, color = Amber)
        Hint(if (state.running) L.vscreen.settingsCard.runningOn(state.displayId, state.logicalWidth, state.logicalHeight) else L.vscreen.settingsCard.offUntilUsed)
        state.message?.takeIf { !state.running }?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
        Button(onClick = {
            context.startActivity(Intent(context, VScreenActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }) { Text(L.vscreen.settingsCard.openVirtualScreen) }
    }
}
