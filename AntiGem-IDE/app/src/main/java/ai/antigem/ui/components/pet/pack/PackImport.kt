package ai.antigem.ui.components.pet.pack

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/*
 * Reading a pack from a zip: dsh-Go packs (pack.json + sheets, at the root or in one folder) and Codex pets (pet.json +
 * one 8-column atlas, converted to schema 1 here). Nothing is extracted by its archive path: only pack.json and the
 * sheets it names are copied, each with a size cap that counts real bytes (a lying zip header can't get past it).
 */
internal object PackImport {

    /** What a zip held, copied into [into] (pack.json + sheets); [origin] "dsh" / "codex". */
    class Staged(val json: JSONObject, val origin: String, val notes: List<String>)

    fun fromZip(zip: File, into: File): Staged {
        if (zip.length() > PackLimits.ZIP_BYTES) throw PackError("pack-size", "the zip is over 64 MB")
        val zf = try {
            ZipFile(zip)
        } catch (e: Exception) {
            throw PackError("archive-invalid", "not a zip file")
        }
        zf.use { z ->
            val entries = z.entries().toList()
            if (entries.size > PackLimits.ENTRIES) throw PackError("archive-entries", "more than ${PackLimits.ENTRIES} files")
            var declared = 0L
            val files = HashMap<String, ZipEntry>()
            for (e in entries) {
                val n = e.name
                if (n.startsWith("/") || n.contains("\\") || n.contains('\u0000') || n.split('/').any { it == ".." || it == "." && n != "./" }) {
                    throw PackError("archive-path", n)
                }
                if (e.isDirectory) continue
                if (e.size > 0) declared += e.size
                if (declared > PackLimits.EXPANDED_BYTES) throw PackError("archive-expanded-size", "over 96 MB unpacked")
                // macOS adds __MACOSX/ copies: never the pack
                if (n.startsWith("__MACOSX/") || n.substringAfterLast('/').startsWith("._")) continue
                files[n] = e
            }
            fun manifests(name: String) = files.keys.filter { k ->
                val parts = k.split('/')
                (parts.size == 1 && parts[0] == name) || (parts.size == 2 && parts[1] == name)
            }
            into.mkdirs()
            val packs = manifests("pack.json")
            if (packs.size > 1) throw PackError("archive-pack-count", "more than one pack.json")
            if (packs.size == 1) {
                val path = packs[0]
                val prefix = path.removeSuffix("pack.json")
                val text = read(z, files.getValue(path), PackLimits.JSON_BYTES.toLong()).toString(Charsets.UTF_8)
                val json = try {
                    JSONObject(text.removePrefix("﻿"))
                } catch (e: Exception) {
                    throw PackError("json-invalid", e.message ?: "")
                }
                val m = PackParser.parse(json) // throws for a broken pack: never falls back to pet.json
                for (sheet in m.animations.values.map { it.sheet }.distinct()) {
                    val e = files[prefix + sheet] ?: throw PackError("sheet-missing", sheet)
                    copy(z, e, File(into, sheet), PackLimits.SHEET_BYTES)
                }
                return Staged(json, "dsh", emptyList())
            }
            val pets = manifests("pet.json")
            if (pets.size > 1) throw PackError("codex-manifest", "more than one pet.json")
            if (pets.size == 1) return codex(z, files, pets[0], into)
            throw PackError("archive-no-pack", "no pack.json (or Codex pet.json) at the top of the zip or in one folder")
        }
    }

    private fun read(z: ZipFile, e: ZipEntry, max: Long): ByteArray {
        z.getInputStream(e).use { return readCapped(it, max, e.name) }
    }

    fun readCapped(input: InputStream, max: Long, name: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > max) throw PackError("archive-member-size", "$name is too big")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun copy(z: ZipFile, e: ZipEntry, to: File, max: Long) {
        z.getInputStream(e).use { input ->
            to.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > max) throw PackError("sheet-size", "${e.name} is over 12 MB")
                    out.write(buf, 0, n)
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------------ Codex pets

    private class Track(val frames: List<Pair<Int, Int>>, val loop: Boolean = true) {
        val duration get() = frames.sumOf { it.second }
    }

    private fun defaultTracks(): LinkedHashMap<String, Track> {
        fun row(row: Int, count: Int, ms: Int, lastMs: Int) = Track((0 until count).map { c -> row * 8 + c to (if (c == count - 1) lastMs else ms) })
        val t = linkedMapOf(
            "idle" to Track(listOf(0 to 1680, 1 to 660, 2 to 660, 3 to 840, 4 to 840, 5 to 1920)),
            "running-right" to row(1, 8, 120, 220),
            "running-left" to row(2, 8, 120, 220),
            "waving" to row(3, 4, 140, 280),
            "jumping" to row(4, 5, 140, 280),
            "failed" to row(5, 8, 140, 240),
            "waiting" to row(6, 6, 150, 260),
            "running" to row(7, 6, 120, 220),
            "review" to row(8, 6, 150, 280)
        )
        return t
    }

    /**
     * Codex CLI pet.json (spriteVersionNumber 1: 1536×1872, 8×9 cells of 192×208; 2: 1536×2288, 8×11) → schema 1, bound
     * to the pet's states as dsh-Go does (thinking/notification → waiting, working → running, attention → review...).
     */
    private fun codex(z: ZipFile, files: Map<String, ZipEntry>, path: String, into: File): Staged {
        val prefix = path.removeSuffix("pet.json")
        val meta = try {
            JSONObject(read(z, files.getValue(path), PackLimits.JSON_BYTES.toLong()).toString(Charsets.UTF_8).removePrefix("﻿"))
        } catch (e: PackError) {
            throw e
        } catch (e: Exception) {
            throw PackError("codex-metadata", e.message ?: "")
        }
        val version = meta.optInt("spriteVersionNumber", 1)
        if (version != 1 && version != 2) throw PackError("codex-version", "spriteVersionNumber $version")
        val sheetName = meta.optString("spritesheetPath", "").trim().ifEmpty { "spritesheet.webp" }
        if (!safeSheetName(sheetName)) throw PackError("codex-sheet-name", sheetName)
        val e = files[prefix + sheetName] ?: throw PackError("sheet-missing", sheetName)
        copy(z, e, File(into, sheetName), PackLimits.SHEET_BYTES)
        val atlasH = if (version == 1) 1872 else 2288
        var fw = 192
        var fh = 208
        var cols = 8
        var rows = if (version == 1) 9 else 11
        meta.optJSONObject("frame")?.let { f ->
            if (version == 2) throw PackError("codex-frame-version", "frame")
            fw = f.optInt("width", fw); fh = f.optInt("height", fh); cols = f.optInt("columns", cols); rows = f.optInt("rows", rows)
            if (fw <= 0 || fh <= 0 || cols <= 0 || rows <= 0 || fw * cols != 1536 || fh * rows != atlasH) throw PackError("codex-frame", "frame")
        }
        val tracks = defaultTracks()
        val notes = ArrayList<String>()
        meta.optJSONObject("animations")?.let { aj ->
            if (version == 2 && aj.length() > 0) throw PackError("codex-animations-version", "animations")
            for (name in aj.keys()) {
                val a = aj.optJSONObject(name) ?: throw PackError("codex-animation", name)
                val fr = a.optJSONArray("frames") ?: throw PackError("codex-animation", name)
                val fps = a.optDouble("fps", 8.0)
                if (fr.length() == 0 || fps <= 0 || fps > 60) throw PackError("codex-animation", name)
                val ms = Math.round(1000.0 / fps).toInt().coerceAtLeast(1)
                val list = (0 until fr.length()).map { i ->
                    val v = fr.optInt(i, -1)
                    if (v < 0 || v >= cols * rows) throw PackError("codex-frame-index", name)
                    v to ms
                }
                tracks[name] = Track(list, a.optBoolean("loop", true))
            }
        }
        for ((n, t) in tracks) if (t.frames.any { it.first >= cols * rows }) throw PackError("codex-frame-index", n)
        val id = meta.optString("id", "").trim().ifEmpty { "codex-" + Integer.toHexString(meta.toString().hashCode()) }
        fun anim(t: Track) = JSONObject().apply {
            put("sheet", sheetName); put("frameW", fw); put("frameH", fh); put("cols", cols)
            put("box", JSONObject().put("x", 0).put("y", 0).put("w", fw).put("h", fh))
            put("loop", t.loop)
            put("frames", JSONArray().apply { t.frames.forEach { put(JSONObject().put("i", it.first).put("ms", it.second)) } })
        }
        val anims = JSONObject()
        for ((n, t) in tracks) anims.put(n, anim(t))
        anims.put("ag-sleep", anim(Track(listOf(tracks.getValue("idle").frames.first().first to 1000))))
        val json = JSONObject().apply {
            put("schema", 1)
            put("id", id)
            put("name", meta.optString("displayName", "").trim().ifEmpty { id })
            for (k in listOf("author", "license", "source")) meta.optString(k, "").takeIf { it.isNotBlank() }?.let { put(k, it) }
            meta.optString("description", "").takeIf { it.isNotBlank() }?.let { put("description", it) }
            put("pixelArt", false)
            put("scale", 1)
            put("canvas", JSONObject().put("w", fw).put("h", fh))
            put("anchor", JSONObject().put("x", fw / 2).put("baseline", fh))
            put("contentBox", JSONObject().put("x", 0).put("y", 0).put("w", fw).put("h", fh))
            put("animations", anims)
            put("states", JSONObject().apply {
                put("idle", JSONArray().put("idle")); put("thinking", JSONArray().put("waiting")); put("working", JSONArray().put("running"))
                put("juggling", JSONArray().put("running")); put("notification", JSONArray().put("waiting")); put("attention", JSONArray().put("review"))
                put("error", JSONArray().put("failed")); put("sweeping", JSONArray().put("running")); put("carrying", JSONArray().put("running"))
                put("sleeping", JSONArray().put("ag-sleep")); put("waking", JSONArray().put("jumping"))
            })
            put("reactions", JSONObject().put("tapLeft", "waving").put("tapRight", "waving").put("tickle", "jumping").put("drag", "running-right"))
            put("roam", JSONObject().put("anim", "running-right").put("faces", "right"))
            put("timings", JSONObject().put("playMs", JSONObject().apply { for ((n, t) in tracks) put(n, t.duration) }))
            put("antigem", JSONObject().apply {
                put("version", 1)
                put("moves", JSONObject().put("wave", "waving").put("hop", "jumping").put("dance", "jumping").put("dizzy", "failed").put("special", "review"))
                // Codex pictures have no ground shadow of their own
                put("motion", JSONObject().put("shadow", 0.7).put("squash", 0.4).put("tilt", 0.6))
            })
            put("codexImport", JSONObject().put("spriteVersionNumber", version).put("sourceSheet", sheetName))
        }
        notes += "Converted from a Codex pet (sprite version $version)."
        return Staged(json, "codex", notes)
    }
}
