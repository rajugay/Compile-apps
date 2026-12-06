package ai.antigem.ui.components.pet

import ai.antigem.data.attention.AgentNotifier
import ai.antigem.i18n.L
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue

/**
 * The pets' side of the chats' attention feed (AgentNotifier): a badge with the number of chats waiting for the user,
 * and a reaction when a chat (not the one on screen) needs them, finishes or fails. Only Settings → Pets' "react to
 * the agent" turns it on. Costs nothing between events: the pet redraws once per change.
 */
@Composable
internal fun PetAttentionEffects(sim: PetSim, agentReact: Boolean) {
    val waiting by AgentNotifier.waitingChats.collectAsState()
    LaunchedEffect(waiting, agentReact) { sim.setWaiting(waiting) }
    LaunchedEffect(sim) {
        AgentNotifier.petEvents.collect { e ->
            when (e.cue) {
                AgentNotifier.PetCue.NEEDS_YOU -> shortTitle(e.chatTitle).let { t -> sim.onChatNeedsYou(sim.lines.waiting(t, L.attention.pet.needsYouValue(t))) }
                AgentNotifier.PetCue.DONE -> sim.onChatDone()
                AgentNotifier.PetCue.FAILED -> sim.onChatFailed(sim.lines.failed(L.attention.pet.chatFailed))
            }
        }
    }
}

/** A chat title short enough for the pet's speech bubble. */
private fun shortTitle(t: String): String = if (t.length <= 26) t else t.take(25).trimEnd() + "…"
