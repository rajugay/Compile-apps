package ai.antigem.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import ai.antigem.data.local.LocalPtySession
import ai.antigem.data.rea.ReaManager
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.LocalTerminalContent
import ai.antigem.i18n.L

/**
 * Settings → REA: the setup terminal ([ReaManager.terminal]) over the page, full screen, with what runs (or how it
 * ended) above it. It is the app's own terminal, so the user can type in it, e.g. to fix what made a step fail.
 * Closing it only hides it: the install goes on, and the page's "Show terminal" brings it back.
 */
@Composable
fun ReaTerminalDialog(session: LocalPtySession, state: ReaManager.State, onDismiss: () -> Unit) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnClickOutside = false
        )
    ) {
        Column(Modifier.fillMaxSize().background(AppColors.terminalBg)) {
            Row(
                Modifier.fillMaxWidth().background(AppColors.editorPanel).statusBarsPadding()
                    .padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val message = state.message
                val (status, color) = when {
                    state.busy -> (state.progress ?: L.common.starting) to AppColors.editorText
                    message != null -> message to (if (state.isError) AppColors.danger else AppColors.success)
                    else -> L.settings.reaTerminal.nothingIsRunningYouCan to AppColors.editorMuted
                }
                when {
                    state.busy -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = AppColors.info)
                    message != null && state.isError -> Icon(Icons.Outlined.ErrorOutline, null, tint = AppColors.danger, modifier = Modifier.size(20.dp))
                    message != null -> Icon(Icons.Outlined.CheckCircle, null, tint = AppColors.success, modifier = Modifier.size(20.dp))
                    else -> Icon(Icons.Outlined.Terminal, null, tint = AppColors.editorMuted, modifier = Modifier.size(20.dp))
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(L.rea.setupTerminal.reaSetup, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = AppColors.editorText)
                    Text(status, fontSize = 11.5.sp, color = color, maxLines = 3, overflow = TextOverflow.Ellipsis, lineHeight = 15.sp)
                }
                if (state.busy) {
                    TextButton(onClick = ReaManager::stop) { Text(L.common.stop, color = AppColors.danger, fontWeight = FontWeight.SemiBold) }
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, L.common.close, tint = AppColors.editorText)
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                LocalTerminalContent(
                    onClose = onDismiss,
                    customSession = session,
                    showFloatingPill = false,
                    showSessionHeader = false,
                    focusScreenMode = null,
                    showKeyboardOnOpen = false
                )
            }
        }
    }
}
