package ai.antigem.data.files

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import ai.antigem.i18n.L

enum class SortBy(private val labelText: () -> String) { NAME({ L.files.explorerPrefs.name }), DATE({ L.files.explorerPrefs.dateModified }), SIZE({ L.files.explorerPrefs.size }), TYPE({ L.files.explorerPrefs.type });
    val label: String get() = labelText()
}

/** [SHARE] is never remembered as a file type's default: it sends the file, it does not open it. */
enum class OpenChoice(private val labelText: () -> String) { IDE({ L.files.explorerPrefs.codeEditor }), EXTERNAL({ L.files.explorerPrefs.otherApp }), PREVIEW({ L.files.explorerPrefs.preview }), SHARE({ L.files.explorerPrefs.share });
    val label: String get() = labelText()
}

/** A file or folder the user starred in the Files screen; [side] is where [path] lives (the phone or the bridge's machine). */
data class FavoriteItem(val side: ExplorerSide, val path: String, val isDir: Boolean) {
    val name: String get() = path.trimEnd('/').substringAfterLast('/').ifBlank { path }
}

data class ExplorerSettings(
    val sortBy: SortBy = SortBy.NAME,
    val descending: Boolean = false,
    val foldersFirst: Boolean = true,
    val showHidden: Boolean = false,
    val grid: Boolean = false,
    val thumbnails: Boolean = true
)

/** Files screen preferences, kept in memory and on disk. */
object ExplorerPrefs {
    private var prefs: SharedPreferences? = null
    private val _settings = MutableStateFlow(ExplorerSettings())
    val settings: StateFlow<ExplorerSettings> = _settings.asStateFlow()

    /** Last folder per explorer instance key (e.g. "screen", "picker"), so each reopens where it was left. */
    private val lastPaths = mutableMapOf<String, String>()

    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences("file_explorer", Context.MODE_PRIVATE)
        prefs = p
        _settings.value = ExplorerSettings(
            sortBy = runCatching { SortBy.valueOf(p.getString("sort_by", SortBy.NAME.name)!!) }.getOrDefault(SortBy.NAME),
            descending = p.getBoolean("descending", false),
            foldersFirst = p.getBoolean("folders_first", true),
            showHidden = p.getBoolean("show_hidden", false),
            grid = p.getBoolean("grid", false),
            thumbnails = p.getBoolean("thumbnails", true)
        )
        p.all.forEach { (k, v) -> if (k.startsWith("last_path_") && v is String) lastPaths[k.removePrefix("last_path_")] = v }
        _favorites.value = runCatching {
            val a = JSONArray(p.getString("favorites", "[]"))
            (0 until a.length()).mapNotNull { i ->
                val o = a.getJSONObject(i)
                val side = runCatching { ExplorerSide.valueOf(o.getString("side")) }.getOrNull() ?: return@mapNotNull null
                FavoriteItem(side, o.getString("path"), o.optBoolean("dir", true))
            }
        }.getOrDefault(emptyList())
    }

    fun update(transform: (ExplorerSettings) -> ExplorerSettings) {
        val s = transform(_settings.value)
        _settings.value = s
        prefs?.edit()
            ?.putString("sort_by", s.sortBy.name)
            ?.putBoolean("descending", s.descending)
            ?.putBoolean("folders_first", s.foldersFirst)
            ?.putBoolean("show_hidden", s.showHidden)
            ?.putBoolean("grid", s.grid)
            ?.putBoolean("thumbnails", s.thumbnails)
            ?.apply()
    }

    fun lastPath(key: String): String? = lastPaths[key]

    fun setLastPath(key: String, path: String) {
        lastPaths[key] = path
        prefs?.edit()?.putString("last_path_$key", path)?.apply()
    }

    // ----- tabs of the Files screen -----

    /** The saved tabs ([side name] to [folder]) and which one was open. */
    fun tabs(key: String): Pair<List<Pair<String, String>>, Int> {
        val raw = prefs?.getString("tabs_$key", null) ?: return emptyList<Pair<String, String>>() to 0
        return runCatching {
            val arr = org.json.JSONArray(raw)
            (0 until arr.length()).map { arr.getJSONObject(it).let { o -> o.getString("side") to o.getString("path") } }
        }.getOrDefault(emptyList()) to (prefs?.getInt("tabs_active_$key", 0) ?: 0)
    }

    fun setTabs(key: String, tabs: List<Pair<String, String>>, active: Int) {
        val arr = org.json.JSONArray(tabs.map { (s, p) -> org.json.JSONObject().put("side", s).put("path", p) })
        prefs?.edit()?.putString("tabs_$key", arr.toString())?.putInt("tabs_active_$key", active)?.apply()
    }

    /** Phone-only mode: tabs turned on with the toolbar button (server / PC mode always has them). */
    fun tabMode(key: String): Boolean = prefs?.getBoolean("tab_mode_$key", false) ?: false

    fun setTabMode(key: String, on: Boolean) {
        prefs?.edit()?.putBoolean("tab_mode_$key", on)?.apply()
    }

    // ----- "Always open .ext with …" -----

    fun rememberedChoice(ext: String): OpenChoice? =
        prefs?.getString("open_with_${ext.lowercase()}", null)?.let { runCatching { OpenChoice.valueOf(it) }.getOrNull() }

    fun rememberChoice(ext: String, choice: OpenChoice) {
        prefs?.edit()?.putString("open_with_${ext.lowercase()}", choice.name)?.apply()
    }

    fun rememberedExtensions(): List<Pair<String, OpenChoice>> =
        prefs?.all.orEmpty().mapNotNull { (k, v) ->
            if (!k.startsWith("open_with_") || v !is String) null
            else runCatching { k.removePrefix("open_with_") to OpenChoice.valueOf(v) }.getOrNull()
        }.sortedBy { it.first }

    fun forgetChoices() {
        val p = prefs ?: return
        val e = p.edit()
        p.all.keys.filter { it.startsWith("open_with_") }.forEach { e.remove(it) }
        e.apply()
    }

    // ----- recent folders -----

    fun recentFolders(): List<String> =
        runCatching { JSONArray(prefs?.getString("recent_folders", "[]")).let { a -> (0 until a.length()).map { a.getString(it) } } }
            .getOrDefault(emptyList())

    fun addRecentFolder(path: String) {
        if (path.isBlank()) return
        val list = (listOf(path) + recentFolders().filter { it != path }).take(8)
        prefs?.edit()?.putString("recent_folders", JSONArray(list).toString())?.apply()
    }

    // ----- favorites (Places sheet, newest first) -----

    private val _favorites = MutableStateFlow<List<FavoriteItem>>(emptyList())
    val favorites: StateFlow<List<FavoriteItem>> = _favorites.asStateFlow()

    fun isFavorite(side: ExplorerSide, path: String): Boolean = _favorites.value.any { it.side == side && it.path == path }

    /** Stars [path] on [side], or unstars it when it is already a favorite. Returns true when it is a favorite now. */
    fun toggleFavorite(side: ExplorerSide, path: String, isDir: Boolean): Boolean {
        val now = !isFavorite(side, path)
        saveFavorites(if (now) listOf(FavoriteItem(side, path, isDir)) + _favorites.value else _favorites.value.filterNot { it.side == side && it.path == path })
        return now
    }

    fun removeFavorite(item: FavoriteItem) = saveFavorites(_favorites.value.filterNot { it.side == item.side && it.path == item.path })

    private fun saveFavorites(list: List<FavoriteItem>) {
        _favorites.value = list
        val a = JSONArray(list.map { org.json.JSONObject().put("side", it.side.name).put("path", it.path).put("dir", it.isDir) })
        prefs?.edit()?.putString("favorites", a.toString())?.apply()
    }
}
