package ai.antigem.ui.settings

import ai.antigem.i18n.L
import ai.antigem.theme.AppTheme
import ai.antigem.theme.BuiltInThemes
import ai.antigem.theme.ChatWallpaper
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.theme.themeArtPreview
import ai.antigem.theme.themeHasWallpaper
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay

/**
 * Once per install: tells that themes can have a wallpaper now, with previews of the ones for the side on screen (dark
 * worlds in dark mode, light ones in light mode). Tapping one uses it at once (the app changes behind the dialog);
 * Keep it keeps it, Not now puts back the theme from before. Says that a wallpaper can make some text harder to read,
 * and where to turn it off.
 *
 * [free]: no other dialog is open (MainActivity: the last of the start-up notices). It opens a moment after that and is
 * marked as shown when it opens, so it never comes back, even if the app is closed with it open.
 */
@Composable
fun WallpaperThemesIntro(free: Boolean) {
    var open by remember { mutableStateOf(false) }
    var done by remember { mutableStateOf(!ChatWallpaper.introDue) }
    LaunchedEffect(free, done) {
        if (free && !done && !open) {
            // a calm moment after start-up (and after the dialog before it closed)
            delay(2500)
            if (ChatWallpaper.introDue) {
                ChatWallpaper.markIntroShown()
                open = true
            } else {
                done = true
            }
        }
    }
    if (!open) return

    val dark = isAppInDarkTheme()
    val themes = remember(dark) { BuiltInThemes.all.filter { it.dark == dark && themeHasWallpaper(it) } }
    // what was in use when it opened: Not now puts it back
    val before = remember { ThemeManager.themeFor(dark) }
    val modeBefore = remember { ChatWallpaper.mode }
    var picked by remember { mutableStateOf<AppTheme?>(null) }

    fun close(keep: Boolean) {
        if (!keep) {
            ThemeManager.select(before, switchMode = false)
            ChatWallpaper.select(modeBefore)
        }
        open = false
        done = true
    }

    Dialog(
        onDismissRequest = { close(keep = picked != null) },
        // a stray tap outside must not close it: it is shown only once
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)
    ) {
        Card(
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp),
            modifier = Modifier.fillMaxWidth(0.92f)
        ) {
            Column(Modifier.padding(vertical = 20.dp)) {
                Column(Modifier.padding(horizontal = 20.dp)) {
                    Text(
                        L.settings.wallpaperIntro.title,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { heading() }
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        L.settings.wallpaperIntro.body,
                        fontSize = 13.5.sp,
                        lineHeight = 19.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
                    )
                }
                Spacer(Modifier.height(14.dp))

                // the previews: tap one to try it
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(themes, key = { it.id }) { t ->
                        val selected = picked?.id == t.id
                        val shape = RoundedCornerShape(14.dp)
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier
                                .width(96.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .selectable(selected = selected, role = Role.RadioButton) {
                                    picked = t
                                    ThemeManager.select(t, switchMode = false)
                                    // the theme's wallpaper shows only on "Theme's" (Settings → Themes → Chat wallpaper)
                                    ChatWallpaper.select(ChatWallpaper.Mode.THEME)
                                }
                                .padding(3.dp)
                        ) {
                            Spacer(
                                Modifier
                                    .width(90.dp)
                                    .height(160.dp)
                                    .clip(shape)
                                    .themeArtPreview(t)
                                    .border(
                                        if (selected) 2.5.dp else 1.dp,
                                        if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f),
                                        shape
                                    )
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                t.name,
                                fontSize = 12.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))
                // fair warning: a wallpaper can make some text harder to read
                Row(Modifier.padding(horizontal = 20.dp), verticalAlignment = Alignment.Top) {
                    Icon(Icons.Outlined.Info, null, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), modifier = Modifier.size(16.dp).padding(top = 1.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        L.settings.wallpaperIntro.readabilityNote,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                    )
                }

                Spacer(Modifier.height(16.dp))
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = { close(keep = false) }) {
                        Text(L.settings.wallpaperIntro.notNow, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f))
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { close(keep = true) }, enabled = picked != null, shape = RoundedCornerShape(12.dp)) {
                        Text(L.settings.wallpaperIntro.keepIt, color = if (picked != null) MaterialTheme.colorScheme.onPrimary else Color.Unspecified)
                    }
                }
            }
        }
    }
}
