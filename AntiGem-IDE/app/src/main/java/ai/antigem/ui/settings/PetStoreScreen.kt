package ai.antigem.ui.settings

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.i18n.L
import ai.antigem.ui.components.PetSession
import ai.antigem.ui.components.pet.PetKind
import ai.antigem.ui.components.pet.PetSettings
import ai.antigem.ui.components.pet.pack.PackInfo
import ai.antigem.ui.components.pet.pack.PetPacks
import ai.antigem.ui.components.pet.pack.PetStore
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.InputChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/*
 * Settings → Pets → Pet Store: pets published on GitHub (the AntiGem Pets repository, plus any repository the user adds
 * by link). Tabs All / Installed / Updates (swipe between them); a pet is downloaded once with Get, then Use; Update
 * appears when the store has a newer zip than the one installed from it.
 */

private const val TAB_ALL = 0
private const val TAB_INSTALLED = 1
private const val TAB_UPDATES = 2

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun PetStoreScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember(context) { AuthPreferences(context) }
    val petJson by prefs.petSettingsJson.collectAsState(initial = null)
    val settings = remember(petJson) { petJson?.let { PetSettings.fromJson(it) } }
    val sources by PetStore.sources.collectAsState()
    val catalogs by PetStore.catalogs.collectAsState()
    val busy by PetStore.busy.collectAsState()
    val packs by PetPacks.packs.collectAsState()
    var sourceFilter by rememberSaveable { mutableStateOf("") }
    var tab by rememberSaveable { mutableStateOf(TAB_ALL) }
    val pager = rememberPagerState(initialPage = tab) { 3 }
    var detail by remember { mutableStateOf<PetStore.Entry?>(null) }
    var adding by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    LaunchedEffect(Unit) {
        PetStore.init(context)
        refreshing = true
        PetStore.refresh()
        refreshing = false
    }
    LaunchedEffect(pager.currentPage) { tab = pager.currentPage }
    LaunchedEffect(tab) { if (pager.currentPage != tab) pager.animateScrollToPage(tab) }

    val shown = sources.filter { sourceFilter.isEmpty() || it.key == sourceFilter }
    val all = PetStore.all(catalogs, shown)
    val installed = all.filter { PetStore.stateOf(it, packs) != PetStore.State.GET }
    val updates = all.filter { PetStore.stateOf(it, packs) == PetStore.State.UPDATE }

    val usePet: (String) -> Unit = { id ->
        scope.launch {
            prefs.updatePetSettingsJson { old -> PetSettings.fromJson(old).withPack(id).toJson() }
            prefs.setGemmyEnabled(true)
            prefs.setHasSeenGemmyIntro(true)
            PetSession.hidden.value = false
        }
    }
    val get: (PetStore.Entry) -> Unit = { e ->
        scope.launch {
            PetStore.install(e)
                .onSuccess { r -> Toast.makeText(context, L.pets.packs.imported(r.info.name), Toast.LENGTH_SHORT).show() }
                .onFailure { x -> Toast.makeText(context, L.pets.store.failed(x.message ?: x.javaClass.simpleName), Toast.LENGTH_LONG).show() }
        }
    }
    val remove: (PetStore.Entry) -> Unit = { e ->
        scope.launch {
            PetPacks.delete(e.id)
            prefs.updatePetSettingsJson { old -> PetSettings.fromJson(old).let { if (it.kind == PetKind.PACK && it.packId == e.id) it.copy(kind = PetKind.GEMMY) else it }.toJson() }
        }
    }

    Column(Modifier.fillMaxSize()) {
        // ----- sources -----
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (sources.size > 1) FilterChip(selected = sourceFilter.isEmpty(), onClick = { sourceFilter = "" }, label = { Text(L.pets.store.allSources) })
            sources.forEach { s ->
                if (s.builtIn) {
                    FilterChip(selected = sourceFilter == s.key, onClick = { sourceFilter = if (sourceFilter == s.key) "" else s.key }, label = { Text(s.name) })
                } else {
                    InputChip(
                        selected = sourceFilter == s.key,
                        onClick = { sourceFilter = if (sourceFilter == s.key) "" else s.key },
                        label = { Text(s.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        trailingIcon = {
                            Text("✕", fontSize = 12.sp, modifier = Modifier.clickable {
                                if (sourceFilter == s.key) sourceFilter = ""
                                PetStore.removeSource(s.key)
                            }.padding(2.dp))
                        }
                    )
                }
            }
            TextButton(onClick = { adding = true }) { Text(L.pets.store.addSource) }
        }

        // ----- tabs (swipe) -----
        TabRow(selectedTabIndex = pager.currentPage) {
            Tab(selected = pager.currentPage == TAB_ALL, onClick = { tab = TAB_ALL }, text = { Text(L.pets.store.tabAll) })
            Tab(selected = pager.currentPage == TAB_INSTALLED, onClick = { tab = TAB_INSTALLED }, text = { Text(L.pets.store.tabInstalled(installed.size)) })
            Tab(selected = pager.currentPage == TAB_UPDATES, onClick = { tab = TAB_UPDATES }, text = { Text(L.pets.store.tabUpdates(updates.size)) })
        }
        HorizontalPager(state = pager, modifier = Modifier.weight(1f)) { page ->
            val list = when (page) {
                TAB_INSTALLED -> installed
                TAB_UPDATES -> updates
                else -> all
            }
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                contentPadding = PaddingValues(16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                item(span = { GridItemSpan(2) }) {
                    StoreStatus(shown, catalogs, refreshing, list.isEmpty(), page) {
                        scope.launch {
                            refreshing = true
                            PetStore.refresh()
                            refreshing = false
                        }
                    }
                }
                items(list, key = { it.key }) { e ->
                    StoreCard(
                        e = e,
                        state = PetStore.stateOf(e, packs),
                        inUse = settings?.kind == PetKind.PACK && settings.packId == e.id,
                        progress = busy[e.key],
                        onOpen = { detail = e },
                        onGet = { get(e) },
                        onUse = { usePet(e.id) }
                    )
                }
            }
        }
    }

    detail?.let { e ->
        StoreDetail(
            e = e,
            state = PetStore.stateOf(e, packs),
            info = packs.firstOrNull { it.id == e.id },
            inUse = settings?.kind == PetKind.PACK && settings.packId == e.id,
            progress = busy[e.key],
            onGet = { get(e) },
            onUse = { usePet(e.id); detail = null },
            onRemove = { remove(e); detail = null },
            onClose = { detail = null }
        )
    }
    if (adding) AddSourceDialog(onDismiss = { adding = false })
}

/** Where the lists come from, how fresh they are, errors, Refresh; and what an empty tab means. */
@Composable
private fun StoreStatus(
    sources: List<PetStore.Source>,
    catalogs: Map<String, PetStore.Catalog>,
    refreshing: Boolean,
    empty: Boolean,
    page: Int,
    onRefresh: () -> Unit
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(L.pets.store.intro, fontSize = 12.5.sp, lineHeight = 17.sp, color = muted, modifier = Modifier.weight(1f))
            if (refreshing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            else TextButton(onClick = onRefresh) { Text(L.pets.store.refresh) }
        }
        RepoCard()
        Spacer(Modifier.height(6.dp))
        sources.forEach { s ->
            catalogs[s.key]?.error?.let { err ->
                Text(L.pets.store.sourceError(s.name, err), fontSize = 12.sp, lineHeight = 16.sp, color = ai.antigem.theme.AppColors.warning)
            }
        }
        if (empty && !refreshing) {
            Spacer(Modifier.height(24.dp))
            Text(
                when (page) {
                    TAB_INSTALLED -> L.pets.store.emptyInstalled
                    TAB_UPDATES -> L.pets.store.emptyUpdates
                    else -> L.pets.store.emptyAll
                },
                fontSize = 13.sp, color = muted, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/** Where the store's pets live: the AntiGem Pets repository on GitHub, how to make and share your own pet there. */
@Composable
private fun RepoCard() {
    val context = LocalContext.current
    val accent = MaterialTheme.colorScheme.primary
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(accent.copy(alpha = 0.08f))
            .border(BorderStroke(1.dp, accent.copy(alpha = 0.25f)), shape)
            .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("🐾", fontSize = 22.sp)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(L.pets.store.shareTitle, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
            Text(L.pets.store.shareSub, fontSize = 12.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = {
            runCatching {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/${PetStore.DEFAULT_REPO}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }) { Text(L.pets.store.openGithub) }
    }
}

@Composable
private fun StorePicture(e: PetStore.Entry, modifier: Modifier) {
    val context = LocalContext.current
    val accent = MaterialTheme.colorScheme.primary
    Box(
        modifier.background(Brush.verticalGradient(listOf(accent.copy(alpha = 0.14f), accent.copy(alpha = 0.03f)))),
        contentAlignment = Alignment.Center
    ) {
        if (e.previewUrl.isNotEmpty()) {
            coil.compose.AsyncImage(
                model = coil.request.ImageRequest.Builder(context).data(e.previewUrl).crossfade(true).build(),
                contentDescription = e.name,
                contentScale = ContentScale.Fit,
                filterQuality = if (e.pixelArt) FilterQuality.None else FilterQuality.Low,
                modifier = Modifier.fillMaxSize().padding(8.dp)
            )
        } else {
            Text(e.emoji.ifEmpty { "🐾" }, fontSize = 40.sp)
        }
    }
}

@Composable
private fun StoreCard(
    e: PetStore.Entry,
    state: PetStore.State,
    inUse: Boolean,
    progress: Float?,
    onOpen: () -> Unit,
    onGet: () -> Unit,
    onUse: () -> Unit
) {
    val shape = RoundedCornerShape(16.dp)
    val accent = MaterialTheme.colorScheme.primary
    Column(
        Modifier
            .clip(shape)
            .background(ai.antigem.theme.AppColors.card)
            .border(if (inUse) BorderStroke(1.5.dp, accent) else BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)), shape)
            .clickable(onClick = onOpen)
            .padding(bottom = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        StorePicture(e, Modifier.fillMaxWidth().height(116.dp))
        Spacer(Modifier.height(6.dp))
        Text(
            (e.name + " " + e.emoji).trim(), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp)
        )
        Text(
            listOfNotNull(e.authors.firstOrNull(), sizeLabel(e.size)).joinToString(" · "), fontSize = 11.5.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 8.dp)
        )
        Spacer(Modifier.height(8.dp))
        StoreButton(state, inUse, progress, onGet, onUse, Modifier.padding(horizontal = 10.dp).fillMaxWidth())
    }
}

/** Get / downloading / Use / In use / Update / Replace (a pet with this id from somewhere else is installed). */
@Composable
private fun StoreButton(state: PetStore.State, inUse: Boolean, progress: Float?, onGet: () -> Unit, onUse: () -> Unit, modifier: Modifier) {
    val small = PaddingValues(horizontal = 12.dp, vertical = 0.dp)
    when {
        progress != null -> Column(modifier.height(34.dp), verticalArrangement = Arrangement.Center) {
            Text(L.pets.store.downloading((progress * 100).toInt()), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(4.dp))
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        }
        state == PetStore.State.GET -> Button(onClick = onGet, modifier = modifier.height(34.dp), contentPadding = small) { Text(L.pets.store.get, fontSize = 12.5.sp) }
        state == PetStore.State.UPDATE -> Button(onClick = onGet, modifier = modifier.height(34.dp), contentPadding = small) { Text(L.pets.store.update, fontSize = 12.5.sp) }
        state == PetStore.State.OTHER -> OutlinedButton(onClick = onGet, modifier = modifier.height(34.dp), contentPadding = small) { Text(L.pets.store.replace, fontSize = 12.5.sp) }
        inUse -> Box(modifier.height(34.dp), contentAlignment = Alignment.Center) {
            Text(L.pets.settings.inUse, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
        }
        else -> OutlinedButton(onClick = onUse, modifier = modifier.height(34.dp), contentPadding = small) { Text(L.pets.settings.use, fontSize = 12.5.sp) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StoreDetail(
    e: PetStore.Entry,
    state: PetStore.State,
    info: PackInfo?,
    inUse: Boolean,
    progress: Float?,
    onGet: () -> Unit,
    onUse: () -> Unit,
    onRemove: () -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text((e.name + " " + e.emoji).trim()) },
        text = {
            Column {
                StorePicture(e, Modifier.fillMaxWidth().height(170.dp).clip(RoundedCornerShape(16.dp)))
                Spacer(Modifier.height(10.dp))
                if (e.description.isNotBlank()) Text(e.description, fontSize = 13.sp, lineHeight = 18.sp)
                Spacer(Modifier.height(8.dp))
                val by = e.authors.joinToString(", ")
                if (by.isNotEmpty()) Text(L.pets.packs.by(by), fontSize = 12.5.sp, color = muted)
                Text(listOfNotNull(L.pets.store.version(e.version), e.license, sizeLabel(e.size)).filter { it.isNotBlank() }.joinToString(" · "), fontSize = 12.5.sp, color = muted)
                Text(L.pets.store.stats(e.animations, e.frames, e.states.size), fontSize = 12.5.sp, color = muted)
                if (info != null && info.storeVersion.isNotEmpty() && state == PetStore.State.UPDATE) {
                    Text(L.pets.store.installedVersion(info.storeVersion), fontSize = 12.5.sp, color = muted)
                }
                if (e.tags.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        e.tags.forEach { t ->
                            Text("#$t", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
                TextButton(
                    onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(e.link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } },
                    contentPadding = PaddingValues(0.dp)
                ) { Text(L.pets.store.viewSource(e.source.name), fontSize = 12.5.sp) }
                if (progress != null) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            when {
                progress != null -> {}
                state == PetStore.State.GET -> Button(onClick = onGet) { Text(L.pets.store.get) }
                state == PetStore.State.UPDATE -> Button(onClick = onGet) { Text(L.pets.store.update) }
                state == PetStore.State.OTHER -> Button(onClick = onGet) { Text(L.pets.store.replace) }
                inUse -> TextButton(onClick = onClose) { Text(L.common.close) }
                else -> Button(onClick = onUse) { Text(L.pets.settings.use) }
            }
        },
        dismissButton = {
            Row {
                if (state != PetStore.State.GET && progress == null) TextButton(onClick = onRemove) { Text(L.pets.packs.delete, color = ai.antigem.theme.AppColors.danger) }
                if (!(inUse && state == PetStore.State.INSTALLED)) TextButton(onClick = onClose) { Text(L.common.close) }
            }
        }
    )
}

@Composable
private fun AddSourceDialog(onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var link by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(L.pets.store.addTitle) },
        text = {
            Column {
                Text(L.pets.store.addSub, fontSize = 12.5.sp, lineHeight = 17.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = link,
                    onValueChange = { link = it; error = null },
                    singleLine = true,
                    placeholder = { Text("https://github.com/user/repo") },
                    isError = error != null,
                    supportingText = { error?.let { Text(it) } },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(enabled = link.isNotBlank() && !busy, onClick = {
                busy = true
                scope.launch {
                    PetStore.addSource(link)
                        .onSuccess { onDismiss() }
                        .onFailure { error = L.pets.store.addFailed(it.message ?: "?") }
                    busy = false
                }
            }) {
                if (busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp) else Text(L.pets.store.add)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(L.common.cancel) } }
    )
}

private fun sizeLabel(bytes: Long): String? = when {
    bytes <= 0 -> null
    bytes < 1024 * 1024 -> "${(bytes + 1023) / 1024} KB"
    else -> "%.1f MB".format(bytes / 1048576.0)
}
