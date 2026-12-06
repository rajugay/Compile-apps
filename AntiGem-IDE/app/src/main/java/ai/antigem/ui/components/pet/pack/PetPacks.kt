package ai.antigem.ui.components.pet.pack

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A pack as Settings and pet_mcp list it. */
data class PackInfo(
    val id: String,
    val name: String,
    val author: String,
    val license: String,
    val source: String,
    val about: String,
    val emoji: String,
    val pixelArt: Boolean,
    val animations: Int,
    val frames: Int,
    val cells: Int,
    /** Decoded size of every baked picture (what loading it all would take). */
    val bakedBytes: Long,
    val diskBytes: Long,
    /** dsh-Go states it has an animation of its own for. */
    val states: Set<String>,
    val reactions: Set<String>,
    val warnings: List<String>,
    val thumb: File?,
    /** "dsh", "codex", "mcp" or "zip". */
    val origin: String,
    val importedAt: Long,
    val looks: List<String>,
    val specialName: String,
    val treat: String,
    /** Installed from the Pet Store: the source's key, the store version and the zip's SHA-256 (for Update). */
    val storeSource: String = "",
    val storeVersion: String = "",
    val storeSha: String = ""
)

/** A pack ready to draw: its manifest and the bake in use (swapped when a better-sized one is ready). */
internal class LoadedPack(val id: String, val dir: File, val manifest: PackManifest, @Volatile var index: BakedIndex)

/*
 * The picture pets on this phone: files/pets/packs/<id>/ with source/ (pack.json and the sheets as imported: what export
 * shares and what is baked again), bake-<unit>/ (atlas pages + index.json + thumb.png) and meta.json. One import or bake
 * at a time.
 */
object PetPacks {
    private const val TAG = "PetPacks"
    private var app: Context? = null
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()

    private val _packs = MutableStateFlow<List<PackInfo>>(emptyList())
    val packs: StateFlow<List<PackInfo>> = _packs.asStateFlow()

    /** Bumped whenever a pack is added, replaced or removed (pets showing it rebuild). */
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    private val loaded = ConcurrentHashMap<String, LoadedPack>()
    private val baking = ConcurrentHashMap<String, Float>()

    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
        scope.launch { refresh() }
    }

    private fun root(): File? = app?.filesDir?.let { File(it, "pets/packs").apply { mkdirs() } }
    internal fun dirOf(id: String): File? = root()?.let { File(it, id) }

    fun info(id: String): PackInfo? = _packs.value.firstOrNull { it.id == id }

    // ------------------------------------------------------------------------------------------------ listing

    private suspend fun refresh() = withContext(Dispatchers.IO) {
        val r = root() ?: return@withContext
        val list = r.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.mapNotNull { d -> runCatching { infoOf(d) }.getOrNull() }
            ?.sortedBy { it.importedAt }.orEmpty()
        _packs.value = list
    }

    private fun infoOf(dir: File): PackInfo? {
        val src = File(dir, "source/pack.json")
        if (!src.isFile) return null
        val m = PackParser.parse(src.readText())
        val meta = runCatching { JSONObject(File(dir, "meta.json").readText()) }.getOrNull()
        val bake = bakes(dir).firstNotNullOfOrNull { BakedIndex.read(it) }
        val raw = runCatching { JSONObject(src.readText()) }.getOrNull()
        return PackInfo(
            id = dir.name,
            name = m.name,
            author = m.author,
            license = m.license,
            source = m.source,
            about = m.ext.about.ifEmpty { raw?.optString("description", "").orEmpty().take(400) },
            emoji = m.ext.emoji,
            pixelArt = m.pixelArt,
            animations = m.animations.size,
            frames = m.frameCount,
            cells = bake?.cells ?: 0,
            bakedBytes = bake?.bytes ?: 0L,
            diskBytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() },
            states = PackStates.ALL.filter { !m.states[it].isNullOrEmpty() }.toSet(),
            reactions = PackStates.REACTIONS.filter { !m.reactions[it].isNullOrEmpty() }.toSet(),
            warnings = meta?.optJSONArray("warnings")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty(),
            thumb = bake?.let { File(it.dir, "thumb.png") }?.takeIf { it.isFile },
            origin = meta?.optString("origin", "zip") ?: "zip",
            importedAt = meta?.optLong("importedAt", dir.lastModified()) ?: dir.lastModified(),
            looks = m.ext.looks.map { it.name },
            specialName = m.ext.specialName,
            treat = m.ext.treat,
            storeSource = meta?.optJSONObject("store")?.optString("source").orEmpty(),
            storeVersion = meta?.optJSONObject("store")?.optString("version").orEmpty(),
            storeSha = meta?.optJSONObject("store")?.optString("sha256").orEmpty()
        )
    }

    private fun bakes(dir: File): List<File> =
        dir.listFiles()?.filter { it.isDirectory && it.name.startsWith("bake-") }?.sortedByDescending { it.lastModified() }.orEmpty()

    private fun bakeDirName(u: Float) = "bake-v${PackBaker.VERSION}-u" + (Math.round(u * 100f))

    // ------------------------------------------------------------------------------------------------ loading

    /** The pack ready to draw (cached), or null when it is missing or broken. Reads files the first time: ~ms. */
    internal fun load(id: String): LoadedPack? {
        loaded[id]?.let { return it }
        val dir = dirOf(id) ?: return null
        val m = runCatching { PackParser.parse(File(dir, "source/pack.json").readText()) }.onFailure { Log.w(TAG, "pack $id: ${it.message}") }.getOrNull() ?: return null
        val idx = bakes(dir).firstNotNullOfOrNull { BakedIndex.read(it) }
        if (idx == null) {
            // never baked with this app version: bake now in the background, the pet appears when it's done
            requestBake(id, PackBaker.bakeUnit(m, PackBaker.drawScale(m, defaultBodyPx())))
            return null
        }
        return LoadedPack(id, dir, m, idx).also { loaded[id] = it }
    }

    /** The contentBox height on screen at size 1 (2.2 body radii: as big as the code-drawn pets). */
    internal fun defaultBodyPx(): Float = BODY_R * 24f * (app?.resources?.displayMetrics?.density ?: 2.75f)
    internal const val BODY_R = 2.2f

    /**
     * Makes sure a bake at [u] exists for [id], in the background; then the pack switches to it ([version] is not
     * bumped: the pets showing it just pick the new pages up, see SpritePetArt).
     */
    internal fun requestBake(id: String, u: Float) {
        if (baking[id] == u) return
        baking[id] = u
        scope.launch {
            try {
                lock.withLock { bakeLocked(id, u) }
            } catch (e: Throwable) {
                Log.w(TAG, "bake $id: ${e.message}")
            } finally {
                baking.remove(id, u)
            }
        }
    }

    private fun bakeLocked(id: String, u: Float) {
        val dir = dirOf(id) ?: return
        val target = File(dir, bakeDirName(u))
        val existing = BakedIndex.read(target)
        val m = PackParser.parse(File(dir, "source/pack.json").readText())
        val idx = existing ?: run {
            val tmp = File(dir, ".bake-tmp")
            val (idx, _) = PackBaker.bake(File(dir, "source"), m, u, tmp)
            target.deleteRecursively()
            if (!tmp.renameTo(target)) throw PackError("storage", "could not save the bake")
            BakedIndex.read(target) ?: idx
        }
        target.setLastModified(System.currentTimeMillis())
        val lp = loaded[id]
        if (lp != null) {
            val old = lp.index
            lp.index = idx
            android.os.Handler(android.os.Looper.getMainLooper()).post { if (old.dir != idx.dir) PackAtlas.forget(old.dir) }
        } else {
            loaded[id] = LoadedPack(id, dir, m, idx)
            _version.value++ // a pet waiting for its first bake can now be drawn
        }
        // keep this bake and the one before; older ones go
        bakes(dir).drop(2).forEach { it.deleteRecursively() }
        scope.launch { refresh() }
    }

    // ------------------------------------------------------------------------------------------------ import

    class ImportResult(val info: PackInfo, val warnings: List<String>, val replaced: Boolean)

    /** Imports a zip (dsh-Go pack or Codex pet). Throws [PackError] with what is wrong. */
    suspend fun importZip(zip: File, origin: String? = null, store: JSONObject? = null): ImportResult = withContext(Dispatchers.IO) {
        lock.withLock {
            val r = root() ?: throw PackError("storage", "the app is not ready yet")
            val staging = File(r, ".import-${System.nanoTime()}")
            try {
                val src = File(staging, "source")
                val staged = PackImport.fromZip(zip, src)
                installLocked(staging, staged.json, origin ?: staged.origin, staged.notes, store)
            } finally {
                staging.deleteRecursively()
            }
        }
    }

    /** Imports a zip the user picked (content:// from the file picker). */
    suspend fun importUri(context: Context, uri: Uri): ImportResult = withContext(Dispatchers.IO) {
        val tmp = File(context.cacheDir, "pet-import-${System.nanoTime()}.zip")
        try {
            val input = context.contentResolver.openInputStream(uri) ?: throw PackError("storage", "could not open the file")
            input.use { i ->
                tmp.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = i.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > PackLimits.ZIP_BYTES) throw PackError("pack-size", "the zip is over 64 MB")
                        o.write(buf, 0, n)
                    }
                }
            }
            importZip(tmp)
        } finally {
            tmp.delete()
        }
    }

    /** Installs a folder made by pet_mcp ([sourceDir]: pack.json + sheets). */
    internal suspend fun importFolder(sourceDir: File, json: JSONObject, origin: String): ImportResult = withContext(Dispatchers.IO) {
        lock.withLock {
            val r = root() ?: throw PackError("storage", "the app is not ready yet")
            val staging = File(r, ".import-${System.nanoTime()}")
            try {
                val src = File(staging, "source")
                src.mkdirs()
                val m = PackParser.parse(json)
                for (sheet in m.animations.values.map { it.sheet }.distinct()) {
                    val f = File(sourceDir, sheet)
                    if (!f.isFile) throw PackError("sheet-missing", sheet)
                    f.copyTo(File(src, sheet), overwrite = true)
                }
                installLocked(staging, json, origin, emptyList())
            } finally {
                staging.deleteRecursively()
            }
        }
    }

    /** [staging]/source holds the sheets; writes pack.json, bakes, then swaps the folder in. */
    private fun installLocked(staging: File, json0: JSONObject, origin: String, notes: List<String>, store: JSONObject? = null): ImportResult {
        val r = root() ?: throw PackError("storage", "the app is not ready yet")
        val id = PackParser.safeId(json0.optString("id"))
        val json = JSONObject(json0.toString()).put("id", id)
        val m = PackParser.parse(json)
        val src = File(staging, "source")
        File(src, "pack.json").writeText(json.toString(2))
        val u = PackBaker.bakeUnit(m, PackBaker.drawScale(m, defaultBodyPx()))
        val (_, bakeWarnings) = PackBaker.bake(src, m, u, File(staging, bakeDirName(u)))
        val warnings = notes + m.warnings + bakeWarnings
        File(staging, "meta.json").writeText(
            JSONObject().put("origin", origin).put("importedAt", System.currentTimeMillis()).put("warnings", JSONArray(warnings))
                .apply { if (store != null) put("store", store) }.toString()
        )
        val target = File(r, id)
        val replaced = target.exists()
        val old = File(r, ".old-${System.nanoTime()}")
        if (replaced && !target.renameTo(old)) target.deleteRecursively()
        if (!staging.renameTo(target)) throw PackError("storage", "could not save the pack")
        old.deleteRecursively()
        loaded.remove(id)?.let { lp -> android.os.Handler(android.os.Looper.getMainLooper()).post { PackAtlas.forget(lp.index.dir) } }
        val info = infoOf(target) ?: throw PackError("storage", "the pack could not be read back")
        _packs.value = (_packs.value.filter { it.id != id } + info).sortedBy { it.importedAt }
        _version.value++
        return ImportResult(info, warnings, replaced)
    }

    // ------------------------------------------------------------------------------------------------ export / delete

    /** The pack as a zip anyone can import (here or in dsh-Go): pack.json and its sheets. */
    suspend fun exportZip(id: String, out: OutputStream) = withContext(Dispatchers.IO) {
        val dir = dirOf(id) ?: throw PackError("storage", "the app is not ready yet")
        val src = File(dir, "source")
        val json = File(src, "pack.json")
        if (!json.isFile) throw PackError("not-found", "no pack \"$id\"")
        val m = PackParser.parse(json.readText())
        ZipOutputStream(out).use { z ->
            z.putNextEntry(ZipEntry("pack.json"))
            z.write(json.readBytes())
            z.closeEntry()
            for (sheet in m.animations.values.map { it.sheet }.distinct()) {
                val f = File(src, sheet)
                if (!f.isFile) continue
                z.putNextEntry(ZipEntry(sheet))
                f.inputStream().use { it.copyTo(z) }
                z.closeEntry()
            }
        }
    }

    suspend fun delete(id: String): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            val dir = dirOf(id) ?: return@withLock false
            if (!dir.exists()) return@withLock false
            loaded.remove(id)?.let { lp -> android.os.Handler(android.os.Looper.getMainLooper()).post { PackAtlas.forget(lp.index.dir) } }
            dir.deleteRecursively()
            _packs.value = _packs.value.filter { it.id != id }
            _version.value++
            true
        }
    }

    /** The source pack.json (to read or change). */
    internal fun sourceJson(id: String): JSONObject? = dirOf(id)?.let { File(it, "source/pack.json") }?.takeIf { it.isFile }?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }
    internal fun sourceDir(id: String): File? = dirOf(id)?.let { File(it, "source") }?.takeIf { it.isDirectory }
}
