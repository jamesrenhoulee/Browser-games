package app.mandarin.translator

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** One downloadable file of a pack: path inside the pack (may contain a sub-folder), source URL and a sanity-check minimum size. */
data class PackFile(val name: String, val url: String, val minBytes: Long = 100)

/**
 * A downloadable pack. [kind] is "ocr" (PaddleOCR detection + recognition models) or "data" (study word lists and readings);
 * [sl] is the study language it belongs to ("zh" or "ja").
 */
data class OcrPack(val id: String, val label: String, val desc: String, val kind: String, val sl: String, val files: List<PackFile>)

/**
 * Downloads and locates everything that is not shipped in the APK except ML Kit's translation models
 * (those are managed by Google Play Services, see [Translator]):
 *  - text-recognition models (PaddleOCR PP-OCR ONNX), `files/ocr/<pack id>/`
 *  - study data (word lists, Japanese reading dictionary), `files/data/<lang>/`, served to the page under `/data/<lang>/`
 */
class OcrModels(private val ctx: Context) {
    companion object {
        private const val REL = "https://github.com/jamesrenhoulee/Browser-games/releases/download/"
        private const val OCR_BASE = REL + "ocr-models/"        // PP-OCRv3 Chinese/English (Apache-2.0)
        private const val OCR_JA_BASE = REL + "ocr-models-ja/"  // PP-OCRv3 Japanese recogniser, converted to ONNX by CI
        private const val DATA_BASE = REL + "study-data/"
        private val KUROMOJI_DICT = listOf("base", "cc", "check", "tid", "tid_map", "tid_pos", "unk", "unk_char",
            "unk_compat", "unk_invoke", "unk_map", "unk_pos").map { "dict/$it.dat.gz" }

        val PACKS = listOf(
            OcrPack("ocr_ppocr", "Text in photos: Chinese + English", "about 13 MB", "ocr", "zh", listOf(
                PackFile("det.onnx", OCR_BASE + "ch_PP-OCRv3_det_infer.onnx", 1_000_000),
                PackFile("rec.onnx", OCR_BASE + "ch_PP-OCRv3_rec_infer.onnx", 5_000_000))),
            OcrPack("ocr_ja", "Text in photos: Japanese + English", "about 13 MB", "ocr", "ja", listOf(
                PackFile("det.onnx", OCR_BASE + "ch_PP-OCRv3_det_infer.onnx", 1_000_000),
                PackFile("rec.onnx", OCR_JA_BASE + "japan_PP-OCRv3_rec_infer.onnx", 5_000_000))),
            OcrPack("data_zh", "Chinese study words", "HSK 1–9 word list, about 0.6 MB", "data", "zh", listOf(
                PackFile("words.txt", DATA_BASE + "words-zh.txt", 50_000))),
            OcrPack("data_ja", "Japanese study words and readings", "JLPT word list and reading (romaji) dictionary, about 18 MB", "data", "ja",
                listOf(PackFile("words.txt", DATA_BASE + "words-ja.txt", 50_000)) +
                    KUROMOJI_DICT.map { PackFile(it, DATA_BASE + it.substringAfter('/').replace("/", "-"), 100) }),
        )
    }

    private val cancels = ConcurrentHashMap<String, AtomicBoolean>()

    init {
        // Earlier versions kept downloaded translation packs here; they are no longer used.
        File(ctx.filesDir, "models").deleteRecursively()
    }

    private fun dir(p: OcrPack) = if (p.kind == "data") File(ctx.filesDir, "data/${p.sl}") else File(ctx.filesDir, "ocr/${p.id}")

    private fun complete(p: OcrPack) =
        p.files.all { f -> File(dir(p), f.name).let { it.isFile && it.length() > f.minBytes } }

    /** Returns (det, rec) model files for the text-recognition pack of study language [lang], or null if it isn't installed. */
    fun files(lang: String): Pair<File, File>? {
        val p = PACKS.firstOrNull { it.kind == "ocr" && it.sl == lang } ?: return null
        return if (complete(p)) File(dir(p), "det.onnx") to File(dir(p), "rec.onnx") else null
    }

    fun status(): JSONObject {
        val ocr = JSONArray(); val data = JSONArray()
        for (p in PACKS) {
            val o = JSONObject().put("id", p.id).put("label", p.label).put("desc", p.desc).put("sl", p.sl).put("installed", complete(p))
            (if (p.kind == "ocr") ocr else data).put(o)
        }
        return JSONObject().put("ocr", ocr).put("data", data)
    }

    fun cancel(id: String) { cancels[id]?.set(true) }

    fun remove(id: String) {
        PACKS.firstOrNull { it.id == id }?.let { dir(it).deleteRecursively() }
    }

    /** Streams [url] into [dest], reporting progress. Throws on failure or cancel. */
    private fun fetch(url: String, dest: File, flag: AtomicBoolean, offset: Long, grandTotal: Long,
                      progress: (String, Long, Long) -> Unit) {
        progress("Connecting", 0, 0)
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000; conn.readTimeout = 30000
        if (conn.responseCode !in 200..299) throw IllegalStateException("Server returned HTTP ${conn.responseCode}")
        val total = if (grandTotal > 0) grandTotal else conn.contentLengthLong
        dest.parentFile?.mkdirs()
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
        val pack = PACKS.firstOrNull { it.id == id } ?: throw IllegalArgumentException("Unknown pack $id")
        val flag = AtomicBoolean(false).also { cancels[id] = it }
        val tmp = File(ctx.filesDir, "dl/${pack.id}.tmp")
        try {
            progress("Connecting", 0, 0)
            val sizes = pack.files.map { contentLength(it.url) }
            val grand = if (sizes.all { it > 0 }) sizes.sum() else 0L
            tmp.deleteRecursively(); tmp.mkdirs()
            var offset = 0L
            for ((i, f) in pack.files.withIndex()) {
                fetch(f.url, File(tmp, f.name), flag, offset, grand, progress)
                if (File(tmp, f.name).length() <= f.minBytes)
                    throw IllegalStateException("Downloaded ${f.name} looks incomplete")
                offset += sizes[i]
            }
            val dest = dir(pack)
            dest.deleteRecursively(); dest.parentFile?.mkdirs()
            if (!tmp.renameTo(dest)) throw IllegalStateException("Could not move files into place")
        } finally { tmp.deleteRecursively(); cancels.remove(id) }
    }
}
