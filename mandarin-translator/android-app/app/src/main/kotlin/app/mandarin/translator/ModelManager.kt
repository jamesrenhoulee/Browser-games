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

/** A Tesseract language file used for reading text in pictures. */
data class OcrPack(val id: String, val code: String, val label: String, val url: String)

/**
 * Downloads and locates the offline packs:
 *  - translation: Argos Translate packs (.argosmodel = zip with a CTranslate2 model + sentencepiece.model)
 *  - text recognition: Tesseract .traineddata files
 *
 * Packs live in /sdcard/Translator when "All files access" is granted, so they survive
 * uninstall/reinstall; otherwise in the app's private folder (survives updates only).
 */
class ModelManager(private val ctx: Context) {
    companion object {
        val PACKS = listOf(
            Pack("en_zh", "English → 中文", "https://argos-net.com/v1/translate-en_zh-1_9.argosmodel"),
            Pack("zh_en", "中文 → English", "https://argos-net.com/v1/translate-zh_en-1_9.argosmodel"),
        )
        // English: the small "fast" model is plenty. Chinese: the "best" model is much more accurate on characters.
        val OCR_PACKS = listOf(
            OcrPack("ocr_eng", "eng", "English text",
                "https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/main/eng.traineddata"),
            OcrPack("ocr_chi_sim", "chi_sim", "Chinese text",
                "https://raw.githubusercontent.com/tesseract-ocr/tessdata_best/main/chi_sim.traineddata"),
        )
        private const val INDEX_URL = "https://raw.githubusercontent.com/argosopentech/argospm-index/main/index.json"
        private const val MIN_OCR_BYTES = 1_000_000L
    }

    private val cancels = ConcurrentHashMap<String, AtomicBoolean>()

    fun sharedGranted() = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()
    private fun sharedRoot() = File(Environment.getExternalStorageDirectory(), "Translator")
    private fun privateRoot() = File(ctx.filesDir, "models")
    fun writeRoot(): File = (if (sharedGranted()) sharedRoot() else privateRoot()).also { it.mkdirs() }

    private fun roots(): List<File> =
        buildList { if (sharedGranted()) add(sharedRoot()); add(privateRoot()) }

    // ---------------------------------------------------------------- translation packs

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

    // ---------------------------------------------------------------- OCR packs

    private fun ocrFile(root: File, code: String) = File(File(root, "ocr"), "$code.traineddata")

    fun locateOcr(code: String): File? =
        roots().map { ocrFile(it, code) }.firstOrNull { it.isFile && it.length() > MIN_OCR_BYTES }

    /**
     * Tesseract needs a real directory laid out as <dir>/tessdata/<lang>.traineddata.
     * The files are small, so installed ones are mirrored into private storage here.
     * Returns (dir, "chi_sim+eng") or null if nothing is installed.
     */
    fun tessData(): Pair<File, String>? {
        val codes = OCR_PACKS.map { it.code }.filter { locateOcr(it) != null }
            .sortedBy { if (it == "chi_sim") 0 else 1 }
        if (codes.isEmpty()) return null
        val td = File(ctx.filesDir, "tess/tessdata").apply { mkdirs() }
        for (c in codes) {
            val src = locateOcr(c)!!
            val dst = File(td, "$c.traineddata")
            if (!dst.exists() || dst.length() != src.length()) src.copyTo(dst, overwrite = true)
        }
        td.listFiles()?.filter { it.name.removeSuffix(".traineddata") !in codes }?.forEach { it.delete() }
        return td.parentFile!! to codes.joinToString("+")
    }

    // ---------------------------------------------------------------- status / remove / cancel

    fun status(): JSONObject {
        val packs = JSONArray()
        for (p in PACKS)
            packs.put(JSONObject().put("id", p.id).put("label", p.label).put("installed", locate(p.id) != null))
        val ocr = JSONArray()
        for (p in OCR_PACKS)
            ocr.put(JSONObject().put("id", p.id).put("label", p.label).put("installed", locateOcr(p.code) != null))
        return JSONObject().put("packs", packs).put("ocr", ocr).put("storage", JSONObject()
            .put("path", writeRoot().absolutePath)
            .put("shared", sharedGranted()))
    }

    fun cancel(id: String) { cancels[id]?.set(true) }

    fun remove(id: String) {
        val ocr = OCR_PACKS.firstOrNull { it.id == id }
        for (root in roots()) {
            if (ocr != null) ocrFile(root, ocr.code).delete() else File(root, id).deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- downloads

    /** Resolves the current download URL from the Argos index, falling back to the pinned one. */
    private fun resolveUrl(p: Pack): String = try {
        val (from, to) = p.id.split("_")
        val c = URL(INDEX_URL).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 15000
        val arr = JSONArray(c.inputStream.bufferedReader().readText())
        var best: String? = null
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optString("from_code") == from && o.optString("to_code") == to) {
                val links = o.optJSONArray("links")
                if (links != null && links.length() > 0) best = links.getString(0)
            }
        }
        best ?: p.url
    } catch (_: Exception) { p.url }

    /** Streams [url] into [dest], reporting progress. Throws on failure or cancel. */
    private fun fetch(url: String, dest: File, flag: AtomicBoolean, progress: (String, Long, Long) -> Unit) {
        progress("Connecting", 0, 0)
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000; conn.readTimeout = 30000
        if (conn.responseCode !in 200..299) throw IllegalStateException("Server returned HTTP ${conn.responseCode}")
        val total = conn.contentLengthLong
        conn.inputStream.use { input ->
            FileOutputStream(dest).use { out ->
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
    }

    /** Blocking. [progress] gets (stage, bytesDone, bytesTotal). Throws on failure/cancel. */
    fun download(id: String, progress: (String, Long, Long) -> Unit) {
        val flag = AtomicBoolean(false).also { cancels[id] = it }
        val root = writeRoot()
        val ocr = OCR_PACKS.firstOrNull { it.id == id }
        if (ocr != null) {
            val dir = File(root, "ocr").apply { mkdirs() }
            val part = File(dir, "${ocr.code}.part")
            try {
                fetch(ocr.url, part, flag, progress)
                if (part.length() < MIN_OCR_BYTES) throw IllegalStateException("Downloaded file looks incomplete")
                val dest = ocrFile(root, ocr.code)
                dest.delete()
                if (!part.renameTo(dest)) throw IllegalStateException("Could not move file into place")
            } finally { part.delete(); cancels.remove(id) }
            return
        }

        val pack = PACKS.first { it.id == id }
        val part = File(root, "$id.argosmodel.part")
        val tmp = File(root, "$id.tmp")
        try {
            fetch(resolveUrl(pack), part, flag, progress)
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
