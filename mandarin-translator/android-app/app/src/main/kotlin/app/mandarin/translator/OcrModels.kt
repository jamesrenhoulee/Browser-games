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

/** The PaddleOCR models used for reading text in pictures (one pack made of several files). */
data class OcrPack(val id: String, val label: String, val desc: String, val files: List<Pair<String, String>>)

/**
 * Downloads and locates the text-recognition models (PaddleOCR PP-OCR ONNX detection + recognition).
 * They live in the app's private storage, `files/ocr/<pack id>/`. (Translation models are managed
 * separately by ML Kit / Google Play Services, see [Translator].)
 */
class OcrModels(private val ctx: Context) {
    companion object {
        // PP-OCRv3 (Apache-2.0) ONNX models, republished as release assets of this repo by the CI workflow.
        private const val OCR_BASE = "https://github.com/jamesrenhoulee/Browser-games/releases/download/ocr-models/"
        val OCR_PACKS = listOf(
            OcrPack("ocr_ppocr", "Text in photos", "Chinese + English · about 13 MB", listOf(
                "det.onnx" to OCR_BASE + "ch_PP-OCRv3_det_infer.onnx",
                "rec.onnx" to OCR_BASE + "ch_PP-OCRv3_rec_infer.onnx")),
        )
        private val MIN_BYTES = mapOf("det.onnx" to 1_000_000L, "rec.onnx" to 5_000_000L)
    }

    private val cancels = ConcurrentHashMap<String, AtomicBoolean>()

    init {
        // Earlier versions kept downloaded translation packs here; they are no longer used.
        File(ctx.filesDir, "models").deleteRecursively()
    }

    private fun dir(pack: OcrPack) = File(ctx.filesDir, "ocr/${pack.id}")

    private fun complete(pack: OcrPack) =
        pack.files.all { (name, _) -> File(dir(pack), name).let { it.isFile && it.length() > MIN_BYTES.getValue(name) } }

    /** Returns (det, rec) model files, or null if the pack isn't installed. */
    fun files(pack: OcrPack = OCR_PACKS[0]): Pair<File, File>? =
        if (complete(pack)) File(dir(pack), "det.onnx") to File(dir(pack), "rec.onnx") else null

    fun status(): JSONObject {
        val ocr = JSONArray()
        for (p in OCR_PACKS)
            ocr.put(JSONObject().put("id", p.id).put("label", p.label).put("desc", p.desc).put("installed", complete(p)))
        return JSONObject().put("ocr", ocr)
    }

    fun cancel(id: String) { cancels[id]?.set(true) }

    fun remove(id: String) {
        OCR_PACKS.firstOrNull { it.id == id }?.let { dir(it).deleteRecursively() }
    }

    /** Streams [url] into [dest], reporting progress. Throws on failure or cancel. */
    private fun fetch(url: String, dest: File, flag: AtomicBoolean, offset: Long, grandTotal: Long,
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
        val pack = OCR_PACKS.firstOrNull { it.id == id } ?: throw IllegalArgumentException("Unknown pack $id")
        val flag = AtomicBoolean(false).also { cancels[id] = it }
        val tmp = File(ctx.filesDir, "ocr/${pack.id}.tmp")
        try {
            progress("Connecting", 0, 0)
            val sizes = pack.files.map { contentLength(it.second) }
            val grand = if (sizes.all { it > 0 }) sizes.sum() else 0L
            tmp.deleteRecursively(); tmp.mkdirs()
            var offset = 0L
            for ((i, f) in pack.files.withIndex()) {
                val (name, url) = f
                fetch(url, File(tmp, name), flag, offset, grand, progress)
                if (File(tmp, name).length() <= MIN_BYTES.getValue(name))
                    throw IllegalStateException("Downloaded $name looks incomplete")
                offset += sizes[i]
            }
            val dest = dir(pack)
            dest.deleteRecursively(); dest.parentFile?.mkdirs()
            if (!tmp.renameTo(dest)) throw IllegalStateException("Could not move files into place")
        } finally { tmp.deleteRecursively(); cancels.remove(id) }
    }
}
