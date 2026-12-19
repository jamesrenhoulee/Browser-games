package app.mandarin.translator

import android.content.Context
import android.os.Build
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

data class Pack(val id: String, val label: String, val url: String)

/**
 * Downloads and locates Argos Translate language packs (.argosmodel = zip with a CTranslate2
 * model dir + sentencepiece.model).
 *
 * Packs live in /sdcard/MandarinTranslator when "All files access" is granted, so they
 * survive uninstall/reinstall; otherwise in the app's private folder (survives updates only).
 */
class ModelManager(private val ctx: Context) {
    companion object {
        val PACKS = listOf(
            Pack("en_zh", "English → 中文 (Mandarin)", "https://argos-net.com/v1/translate-en_zh-1_9.argosmodel"),
            Pack("zh_en", "中文 (Mandarin) → English", "https://argos-net.com/v1/translate-zh_en-1_9.argosmodel"),
        )
        private const val INDEX_URL = "https://raw.githubusercontent.com/argosopentech/argospm-index/main/index.json"
    }

    private val cancels = ConcurrentHashMap<String, AtomicBoolean>()

    fun sharedGranted() = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()
    private fun sharedRoot() = File(Environment.getExternalStorageDirectory(), "MandarinTranslator")
    private fun privateRoot() = File(ctx.filesDir, "models")
    fun writeRoot(): File = (if (sharedGranted()) sharedRoot() else privateRoot()).also { it.mkdirs() }

    private fun roots(): List<File> =
        buildList { if (sharedGranted()) add(sharedRoot()); add(privateRoot()) }

    /** Returns (modelDir, sentencepiecePath) if the pack is installed in any known location. */
    fun locate(id: String): Pair<File, File>? {
        for (root in roots()) {
            val dir = File(root, id)
            if (!File(dir, ".ready").exists()) continue
            val bin = dir.walkTopDown().firstOrNull { it.name == "model.bin" } ?: continue
            val sp = dir.walkTopDown().firstOrNull { it.name == "sentencepiece.model" } ?: continue
            return bin.parentFile!! to sp
        }
        return null
    }

    fun status(): JSONObject {
        val packs = JSONArray()
        for (p in PACKS) {
            val loc = locate(p.id)
            packs.put(JSONObject().put("id", p.id).put("label", p.label).put("installed", loc != null))
        }
        return JSONObject().put("packs", packs).put("storage", JSONObject()
            .put("path", writeRoot().absolutePath)
            .put("shared", sharedGranted()))
    }

    fun cancel(id: String) { cancels[id]?.set(true) }

    fun remove(id: String) {
        for (root in roots()) File(root, id).deleteRecursively()
    }

    /** Resolves the current download URL from the Argos index, falling back to the pinned one. */
    private fun resolveUrl(p: Pack): String = try {
        val (from, to) = p.id.split("_")
        val c = URL(INDEX_URL).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 15000
        val arr = JSONArray(c.inputStream.bufferedReader().readText())
        var best: Pair<String, String>? = null   // version -> url
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optString("from_code") == from && o.optString("to_code") == to) {
                val links = o.optJSONArray("links")
                if (links != null && links.length() > 0) best = o.optString("package_version") to links.getString(0)
            }
        }
        best?.second ?: p.url
    } catch (_: Exception) { p.url }

    /** Blocking. [progress] gets (stage, bytesDone, bytesTotal). Throws on failure/cancel. */
    fun download(id: String, progress: (String, Long, Long) -> Unit) {
        val pack = PACKS.first { it.id == id }
        val flag = AtomicBoolean(false).also { cancels[id] = it }
        val root = writeRoot()
        val part = File(root, "$id.argosmodel.part")
        val tmp = File(root, "$id.tmp")
        try {
            progress("Connecting", 0, 0)
            val conn = URL(resolveUrl(pack)).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000; conn.readTimeout = 30000
            val total = conn.contentLengthLong
            conn.inputStream.use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(64 * 1024); var done = 0L; var last = 0L
                    while (true) {
                        if (flag.get()) throw InterruptedException("Cancelled")
                        val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n); done += n
                        if (done - last > 256 * 1024) { progress("Downloading", done, total); last = done }
                    }
                    progress("Downloading", done, total)
                }
            }
            progress("Unpacking", 0, 0)
            tmp.deleteRecursively(); tmp.mkdirs()
            unzip(part, tmp, flag)
            if (tmp.walkTopDown().none { it.name == "model.bin" } ||
                tmp.walkTopDown().none { it.name == "sentencepiece.model" })
                throw IllegalStateException("Downloaded pack has no model.bin / sentencepiece.model")
            File(tmp, ".ready").writeText("ok")
            val dest = File(root, id)
            dest.deleteRecursively()
            if (!tmp.renameTo(dest)) throw IllegalStateException("Could not move model into place")
        } finally {
            part.delete(); tmp.deleteRecursively(); cancels.remove(id)
        }
    }

    private fun unzip(zip: File, dest: File, flag: AtomicBoolean) {
        val destPath = dest.canonicalPath + File.separator
        ZipInputStream(zip.inputStream().buffered()).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: break
                if (flag.get()) throw InterruptedException("Cancelled")
                val f = File(dest, e.name)
                if (!f.canonicalPath.startsWith(destPath)) continue   // zip-slip guard
                if (e.isDirectory) { f.mkdirs(); continue }
                f.parentFile?.mkdirs()
                FileOutputStream(f).use { zin.copyTo(it) }
            }
        }
    }
}
