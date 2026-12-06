package ai.antigem.ui.teams

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.teams.Member
import ai.antigem.data.teams.MemberLook
import ai.antigem.ui.components.PetPreview
import ai.antigem.ui.components.pet.PetKind
import ai.antigem.ui.components.pet.PetLook

/** A member's state as its face's ring shows it (docs/teams/02-runtime.md § Member states). */
enum class FaceState { READY, WORKING, CANT_WORK, PAUSED }

/** The kinds a member can wear (picture pets come later: their art is heavy for a list). */
val MEMBER_PETS = listOf(PetKind.GEMMY, PetKind.KITSU, PetKind.FROST, PetKind.BEEP, PetKind.MOCHI, PetKind.CINDER, PetKind.MIST, PetKind.LOTL)

/** A still face: the member's pet holding one pose (no frames), or its emoji on its colour. Decoration only for TalkBack. */
@Composable
fun MemberFace(member: Member, size: Dp, state: FaceState = FaceState.READY, modifier: Modifier = Modifier) {
    val ring = when (state) {
        FaceState.WORKING -> MaterialTheme.colorScheme.primary
        FaceState.CANT_WORK -> Color(0xFF9CA3AF)
        FaceState.PAUSED -> Color(0xFF9CA3AF).copy(alpha = 0.5f)
        FaceState.READY -> Color.Transparent
    }
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(2.dp, ring, CircleShape)
            .clearAndSetSemantics { },
        contentAlignment = Alignment.Center
    ) {
        FaceArt(member.look, size, member.name)
        if (state == FaceState.CANT_WORK) {
            Box(Modifier.align(Alignment.BottomEnd).size(size / 3.2f).clip(CircleShape).background(Color(0xFFF59E0B)), contentAlignment = Alignment.Center) {
                Text("!", fontSize = (size.value / 5).sp, color = Color.White)
            }
        }
    }
}

@Composable
fun FaceArt(look: MemberLook, size: Dp, name: String) {
    if (look.kind == "emoji" && look.emoji.isNotBlank()) {
        Text(look.emoji, fontSize = (size.value * 0.5f).sp)
        return
    }
    val kind = remember(look.pet) { runCatching { PetKind.valueOf(look.pet) }.getOrDefault(PetKind.GEMMY) }
    if (kind == PetKind.PACK) {
        Text(name.take(1).uppercase(), fontSize = (size.value * 0.45f).sp)
        return
    }
    PetPreview(
        kind = kind,
        look = PetLook(palette = look.colorSet),
        modifier = Modifier.size(size),
        // the pet is drawn at a fixed size: small faces (the chat list's 19 dp) zoom out to keep the 30 dp framing
        zoom = if (size < 30.dp) 1.25f * size.value / 30f else 1.25f,
        interactive = false,
        showBubble = false,
        haptics = false,
        live = false
    )
}

fun faceStateOf(memberId: String, paused: Boolean, working: Boolean, healthOk: Boolean) = when {
    paused -> FaceState.PAUSED
    working -> FaceState.WORKING
    !healthOk -> FaceState.CANT_WORK
    else -> FaceState.READY
}
