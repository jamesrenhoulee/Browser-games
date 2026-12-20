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

/** The PaddleOCR models used for reading text in pictures (one pack made of several files). */
data class OcrPack(val id: String, val label: String, val desc: String, val files: List<Pair<String, String>>)

/**
 * Downloads and locates the offline packs:
 *  - translation: Argos Translate packs (.argosmodel = zip with a CTranslate2 model + sentencepiece.model)
 *  - text recognition: PaddleOCR (PP-OCR) ONNX detection + recognition models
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
        // PP-OCRv3 (Apache-2.0) ONNX models, republished as release assets of this repo by the CI workflow.
        private const val OCR_BASE = "https://github.com/jamesrenhoulee/Browser-games/releases/download/ocr-models/"
        val OCR_PACKS = listOf(
            OcrPack("ocr_ppocr", "Text in photos", "Chinese + English · about 13 MB", listOf(
                "det.onnx" to OCR_BASE + "ch_PP-OCRv3_det_infer.onnx",
                "rec.onnx" to OCR_BASE + "ch_PP-OCRv3_rec_infer.onnx")),
        )
        private const val INDEX_URL = "https://raw.githubusercontent.com/argosopentech/argospm-index/main/index.json"
        private val OCR_MIN_BYTES = mapOf("det.onnx" to 1_000_000L, "rec.onnx" to 5_000_000L)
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

    private fun ocrDir(root: File, pack: OcrPack) = File(File(root, "ocr"), pack.id)

    private fun ocrComplete(dir: File, pack: OcrPack) =
        pack.files.all { (name, _) -> File(dir, name).let { it.isFile && it.length() > OCR_MIN_BYTES.getValue(name) } }

    fun ocrInstalled(pack: OcrPack = OCR_PACKS[0]) = roots().any { ocrComplete(ocrDir(it, pack), pack) }

    /**
     * ONNX Runtime loads models by path; the files are small so installed ones are mirrored into
     * private storage first (avoids any shared-storage permission edge cases). Returns (det, rec).
     */
    fun ocrFiles(pack: OcrPack = OCR_PACKS[0]): Pair<File, File>? {
        val src = roots().map { ocrDir(it, pack) }.firstOrNull { ocrComplete(it, pack) } ?: return null
        val dst = File(ctx.filesDir, "ocr/${pack.id}").apply { mkdirs() }
        for ((name, _) in pack.files) {
            val from = File(src, name); val to = File(dst, name)
            if (!to.exists() || to.length() != from.length()) from.copyTo(to, overwrite = true)
        }
        return File(dst, "det.onnx") to File(dst, "rec.onnx")
    }

    // ---------------------------------------------------------------- status / remove / cancel

    fun status(): JSONObject {
        val packs = JSONArray()
        for (p in PACKS)
            packs.put(JSONObject().put("id", p.id).put("label", p.label).put("installed", locate(p.id) != null))
        val ocr = JSONArray()
        for (p in OCR_PACKS)
            ocr.put(JSONObject().put("id", p.id).put("label", p.label).put("desc", p.desc).put("installed", ocrInstalled(p)))
        return JSONObject().put("packs", packs).put("ocr", ocr).put("storage", JSONObject()
            .put("path", writeRoot().absolutePath)
            .put("shared", sharedGranted()))
    }

    fun cancel(id: String) { cancels[id]?.set(true) }

    fun remove(id: String) {
        val ocr = OCR_PACKS.firstOrNull { it.id == id }
        for (root in roots()) {
            if (ocr != null) ocrDir(root, ocr).deleteRecursively() else File(root, id).deleteRecursively()
        }
        if (ocr != null) File(ctx.filesDir, "ocr/${ocr.id}").deleteRecursively()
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
    private fun fetch(url: String, dest: File, flag: AtomicBoolean, offset: Long = 0, grandTotal: Long = 0,
                      progress: (String, Long, Long) -> Unit) {
        progress("Connecting", 0, 0)
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000; conn.readTimeout = 30000
        if (conn.responseCode !in 200..299) throw IllegalStateException("Server returned HTTP ${conn.responseCode}")
        val total = if (grandTotal > 0) grandTotal else conn.contentLengthLong
        conn.inputStream.use { input ->
            FileOutputStream(dest).use { out ->
                val buf = ByteArray(64 * 1024); var done = 0L; var last = 0L
                while (true) {
                    if (flag.get()) throw InterruptedException("Cancelled")
                    val n = input.read(buf); if (n < 0) break
                    out.write(buf, 0, n); done += n
                    if (done - last > 256 * 1024) { progress("Downloading", offset + done, total); last = done }
                }
                progress("Downloading", offset + done, total)
            }
        }
    }

    private fun contentLength(url: String): Long = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "HEAD"; c.connectTimeout = 8000; c.readTimeout = 8000
        c.contentLengthLong.coerceAtLeast(0)
    } catch (_: Exception) { 0L }

    /** Blocking. [progress] gets (stage, bytesDone, bytesTotal). Throws on failure/cancel. */
    fun download(id: String, progress: (String, Long, Long) -> Unit) {
        val flag = AtomicBoolean(false).also { cancels[id] = it }
        val root = writeRoot()
        val ocr = OCR_PACKS.firstOrNull { it.id == id }
        if (ocr != null) {
            val tmp = File(root, "ocr/${ocr.id}.tmp")
            try {
                progress("Connecting", 0, 0)
                val sizes = ocr.files.map { contentLength(it.second) }
                val grand = if (sizes.all { it > 0 }) sizes.sum() else 0L
                tmp.deleteRecursively(); tmp.mkdirs()
                var offset = 0L
                for ((i, f) in ocr.files.withIndex()) {
                    val (name, url) = f
                    fetch(url, File(tmp, name), flag, offset, grand, progress)
                    if (File(tmp, name).length() <= OCR_MIN_BYTES.getValue(name))
                        throw IllegalStateException("Downloaded $name looks incomplete")
                    offset += sizes[i]
                }
                val dest = ocrDir(root, ocr)
                dest.deleteRecursively(); dest.parentFile?.mkdirs()
                if (!tmp.renameTo(dest)) throw IllegalStateException("Could not move files into place")
            } finally { tmp.deleteRecursively(); cancels.remove(id) }
            return
        }

        val pack = PACKS.first { it.id == id }
        val part = File(root, "$id.argosmodel.part")
        val tmp = File(root, "$id.tmp")
        try {
            fetch(resolveUrl(pack), part, flag, progress = progress)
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
