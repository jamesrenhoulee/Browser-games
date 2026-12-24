package app.mandarin.translator

import android.graphics.Bitmap

/** Android wrapper around [PaddleOcr]: loads the downloaded pack lazily and converts bitmaps. */
class OcrEngine(private val models: OcrModels) {
    private var engine: PaddleOcr? = null
    private var key: String? = null
    /** Study language whose recognition pack is used: "zh" (Chinese + English) or "ja" (Japanese + English). */
    @Volatile var lang: String = "zh"

    @Synchronized
    fun reset() { engine?.close(); engine = null; key = null }

    private fun ready(): PaddleOcr {
        val l = lang
        val (det, rec) = models.files(l) ?: throw IllegalStateException(
            "Download the ${if (l == "ja") "Japanese" else "Chinese"} text recognition pack in Languages first")
        val k = "${det.absolutePath}:${det.length()}:${rec.length()}"
        if (engine == null || key != k) {
            reset()
            engine = PaddleOcr(det.absolutePath, rec.absolutePath,
                threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4))
            key = k
        }
        return engine!!
    }

    private fun rgb(bmp: Bitmap): RgbImage {
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val rgb = ByteArray(w * h * 3)
        var o = 0
        for (p in px) { rgb[o++] = (p shr 16).toByte(); rgb[o++] = (p shr 8).toByte(); rgb[o++] = p.toByte() }
        return RgbImage(w, h, rgb)
    }

    @Synchronized
    fun recognize(bmp: Bitmap): List<OcrRegion> = ready().recognizeRegions(rgb(bmp))

    /** Same, with the top candidates (and probabilities) for every recognised character. */
    @Synchronized
    fun recognizeLineCandidates(bmp: Bitmap): List<PaddleOcr.CharCands> = ready().recognizeLineCandidates(rgb(bmp), kana = lang == "ja")

    /** Reads a pre-cropped single line (used for handwriting). Returns text and confidence. */
    @Synchronized
    fun recognizeLine(bmp: Bitmap): Pair<String, Float> = ready().recognizeLine(rgb(bmp))
}
