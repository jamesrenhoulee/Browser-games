package app.mandarin.translator

import android.graphics.Bitmap

/** Android wrapper around [PaddleOcr]: loads the downloaded pack lazily and converts bitmaps. */
class OcrEngine(private val models: ModelManager) {
    private var engine: PaddleOcr? = null
    private var key: String? = null

    @Synchronized
    fun reset() { engine?.close(); engine = null; key = null }

    @Synchronized
    fun recognize(bmp: Bitmap): List<OcrRegion> {
        val (det, rec) = models.ocrFiles() ?: throw IllegalStateException("Text recognition pack isn't installed")
        val k = "${det.absolutePath}:${det.length()}:${rec.length()}"
        if (engine == null || key != k) {
            reset()
            engine = PaddleOcr(det.absolutePath, rec.absolutePath,
                threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4))
            key = k
        }
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val rgb = ByteArray(w * h * 3)
        var o = 0
        for (p in px) { rgb[o++] = (p shr 16).toByte(); rgb[o++] = (p shr 8).toByte(); rgb[o++] = p.toByte() }
        return engine!!.recognizeRegions(RgbImage(w, h, rgb))
    }
}
