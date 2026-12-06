package ai.antigem.ui.components.pet

import ai.antigem.data.attention.AgentNotifier
import ai.antigem.data.attention.AttentionHub
import ai.antigem.data.homescreen.HomeIcons
import ai.antigem.i18n.L
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/*
 * The glance over other apps (long-press on the pet): the chats that need the user or work right now, without leaving
 * the app they are in. Chips switch between chats (waiting ones first); the selected one shows its status, its step
 * and what it waits for, with Approve / Deny or a simple question's answers, and Open chat, Float and Stop. The fun menu
 * stays underneath. Built from what the app already knows (AttentionHub): nothing is read or polled for it, and it
 * only exists while it is open.
 */

private val Ink = Color(0xFF2E2A6B)
private val InkText = Color(0xFF1B1840)
private val Muted = Color(0xFF5E5A80)
private val Line = Color(0xFFE6E4F2)
private val Waiting = Color(0xFFF5A524)
private val Working = Color(0xFF5B6CF0)
private val Done = Color(0xFF2EAD64)
private val Failed = Color(0xFFD9443B)

/**
 * [onTouch]: the user did something here (keeps it open). [funMenu] draws the pet's own menu below; its argument is
 * true when no chat is shown (the menu then also offers Open chat / Float for the chat that needs the user most).
 */
@Composable
internal fun PetGlancePanel(
    onTouch: () -> Unit,
    onAnswer: (AttentionHub.ChatState, AttentionHub.Item, String, String?) -> Unit,
    onOpen: (AttentionHub.ChatState, Boolean) -> Unit,
    onStop: (AttentionHub.ChatState) -> Unit,
    funMenu: @Composable (Boolean) -> Unit
) {
    val chats by AttentionHub.chats.collectAsState()
    val list = remember(chats) { AgentNotifier.glanceChats(chats) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    val selected = list.firstOrNull { it.chat.id == selectedId } ?: list.firstOrNull()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (selected != null) {
            GlanceCard(list, selected, onSelect = { onTouch(); selectedId = it }, onAnswer = onAnswer, onOpen = onOpen, onStop = onStop)
        }
        funMenu(selected == null)
    }
}

@Composable
private fun GlanceCard(
    list: List<AgentNotifier.GlanceChat>,
    selected: AgentNotifier.GlanceChat,
    onSelect: (String) -> Unit,
    onAnswer: (AttentionHub.ChatState, AttentionHub.Item, String, String?) -> Unit,
    onOpen: (AttentionHub.ChatState, Boolean) -> Unit,
    onStop: (AttentionHub.ChatState) -> Unit
) {
    // "2m" labels move on while it is open (a tick every 15 s, only then)
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(15_000)
            value = System.currentTimeMillis()
        }
    }
    val c = selected.chat
    val shape = RoundedCornerShape(18.dp)
    Column(
        Modifier
            .width(296.dp)
            .shadow(8.dp, shape)
            .background(Color.White, shape)
            .border(1.5.dp, Ink, shape)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        if (list.size > 1) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                list.forEach { g -> ChatChip(g, g.chat.id == c.id) { onSelect(g.chat.id) } }
            }
            Spacer(Modifier.height(8.dp))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                selected.title, color = InkText, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            Text(HomeIcons.agentLabel(c.agent), color = Muted, fontSize = 11.5.sp, maxLines = 1)
        }
        Spacer(Modifier.height(2.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor(c)))
            Spacer(Modifier.width(6.dp))
            Text(statusLine(c, now), color = InkText, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
        val item = c.waiting.firstOrNull()
        when {
            item != null -> {
                Spacer(Modifier.height(8.dp))
                Text(AgentNotifier.describe(item), color = InkText, fontSize = 13.5.sp, lineHeight = 18.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
                item.detail.takeIf { it.isNotBlank() && it != item.text }?.let {
                    Text(it, color = Muted, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (c.waiting.size > 1) Text(L.attention.notifier.moreWaiting(c.waiting.size - 1), color = Muted, fontSize = 12.sp)
                Spacer(Modifier.height(8.dp))
                if (AttentionHub.canAnswerOutside(c, item)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)) {
                        if (AttentionHub.isYesNo(item)) {
                            Pill(if (item.kind == AttentionHub.PLAN) L.attention.agentNotifier.keepPlanning else L.attention.notifier.deny, Color(0xFFF1F0F7), InkText) { onAnswer(c, item, "deny", null) }
                            Pill(L.attention.notifier.approve, Ink, Color.White) { onAnswer(c, item, "approve", null) }
                        } else {
                            item.options.take(3).forEach { o -> Pill(o, Ink, Color.White) { onAnswer(c, item, "answer", o) } }
                        }
                    }
                } else {
                    Text(L.attention.glance.answerInChat, color = Muted, fontSize = 12.sp)
                }
            }
            c.state == AttentionHub.WORKING -> c.step?.let { stepLine(it) }?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, color = Muted, fontSize = 12.5.sp, lineHeight = 17.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            else -> (if (c.state == AttentionHub.FAILED) c.error else c.final).takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, color = Muted, fontSize = 12.5.sp, lineHeight = 17.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.height(8.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(Line))
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            Pill("💬 " + L.attention.pet.openChat, Color.Transparent, Ink) { onOpen(c, false) }
            Pill("🪟 " + L.attention.pet.float, Color.Transparent, Ink) { onOpen(c, true) }
            Spacer(Modifier.weight(1f))
            if (c.state == AttentionHub.WORKING && !c.isWaiting) Pill("■ " + L.attention.glance.stop, Color.Transparent, Failed) { onStop(c) }
        }
    }
}

@Composable
private fun ChatChip(g: AgentNotifier.GlanceChat, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier
            .clip(shape)
            .background(if (selected) Color(0xFFE9E7FA) else Color(0xFFF5F4FA))
            .then(if (selected) Modifier.border(1.dp, Ink, shape) else Modifier)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(dotColor(g.chat)))
        Spacer(Modifier.width(5.dp))
        Text(
            g.title, color = InkText, fontSize = 12.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = ChipTitleMax)
        )
    }
}

/** Chips are this wide at most: several fit next to each other, the rest scroll. */
private val ChipTitleMax = 92.dp

@Composable
private fun Pill(text: String, bg: Color, fg: Color, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Box(
        Modifier
            .clip(shape)
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text, color = fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private fun dotColor(c: AttentionHub.ChatState): Color = when {
    c.isWaiting -> Waiting
    c.state == AttentionHub.WORKING -> Working
    c.state == AttentionHub.FAILED -> Failed
    else -> Done
}

private fun statusLine(c: AttentionHub.ChatState, now: Long): String = when {
    c.isWaiting -> L.attention.glance.waitingForYouValue(ago(now - c.waiting.minOf { it.since }))
    c.state == AttentionHub.WORKING -> L.attention.glance.workingValue(ago(now - c.started))
    c.state == AttentionHub.FAILED -> L.attention.notifier.stoppedWithError
    c.state == AttentionHub.STOPPED -> L.attention.glance.stopped
    else -> L.attention.glance.finishedAgoValue(ago(now - c.ended))
}

/** What it does now, in words ("Running the tests", "Editing App.kt"); null when there is nothing to say. */
private fun stepLine(s: AttentionHub.Step): String? {
    val t = s.text.takeIf { it.isNotBlank() } ?: return null
    return when (s.kind) {
        "run" -> L.attention.glance.stepRun(t)
        "read" -> L.attention.glance.stepRead(t)
        "edit" -> L.attention.glance.stepEdit(t)
        "search" -> L.attention.glance.stepSearch(t)
        "web" -> L.attention.glance.stepWeb(t)
        "agent" -> L.attention.glance.stepAgent(t)
        "plan" -> t
        else -> L.attention.glance.stepTool(t)
    }
}

/** A short time: "40s", "12m", "2h 5m". */
private fun ago(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return when {
        s < 60 -> "${s}s"
        s < 3600 -> "${s / 60}m"
        else -> "${s / 3600}h ${(s % 3600) / 60}m"
    }
}
