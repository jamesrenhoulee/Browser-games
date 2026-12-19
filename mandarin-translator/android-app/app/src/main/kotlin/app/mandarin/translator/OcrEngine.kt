package app.mandarin.translator

import android.graphics.Bitmap
import android.graphics.Rect
import com.googlecode.tesseract.android.TessBaseAPI
import com.googlecode.tesseract.android.TessBaseAPI.PageIteratorLevel
import com.googlecode.tesseract.android.TessBaseAPI.PageSegMode

/** A block of text found in a picture; coordinates are pixels of the analysed bitmap. */
data class Region(val text: String, val rect: Rect, val lines: Int)

/** Finds text regions with Tesseract using whatever OCR packs the user has downloaded. */
class OcrEngine(private val models: ModelManager) {
    private var api: TessBaseAPI? = null
    private var key: String? = null

    private val cjk = "\\u3000-\\u303f\\u3400-\\u9fff\\uff00-\\uffef"
    // Tesseract puts spaces between Chinese characters; remove them.
    private val cjkGap = Regex("(?<=[$cjk])\\s+(?=[$cjk])")

    private fun isCjk(c: Char) = c in '\u3000'..'\u303f' || c in '\u3400'..'\u9fff' || c in '\uff00'..'\uffef'

    @Synchronized
    fun reset() { api?.recycle(); api = null; key = null }

    @Synchronized
    private fun engine(): TessBaseAPI {
        val (dir, langs) = models.tessData()
            ?: throw IllegalStateException("No text recognition pack installed")
        val k = dir.absolutePath + "|" + langs
        if (api != null && key == k) return api!!
        reset()
        val a = TessBaseAPI()
        if (!a.init(dir.absolutePath, langs, TessBaseAPI.OEM_LSTM_ONLY)) {
            a.recycle(); throw IllegalStateException("Could not load text recognition data")
        }
        a.setVariable("user_defined_dpi", "300")
        api = a; key = k
        return a
    }

    @Synchronized
    fun recognize(bmp: Bitmap): List<Region> {
        val a = engine()
        val out = ArrayList<Region>()
        // Pass 1: normal page layout -> paragraphs (good for sentences).
        pass(a, bmp, PageSegMode.PSM_AUTO, 40f, out)
        // Pass 2: sparse text -> isolated signs/labels pass 1 tends to miss. Only non-overlapping ones are added.
        pass(a, bmp, PageSegMode.PSM_SPARSE_TEXT, 55f, out)
        return out.sortedWith(compareBy({ it.rect.top / 40 }, { it.rect.left }))
    }

    private fun pass(a: TessBaseAPI, bmp: Bitmap, mode: Int, minConf: Float, out: MutableList<Region>) {
        a.setPageSegMode(mode)
        a.setImage(bmp)
        a.getUTF8Text()   // runs recognition
        val it = a.resultIterator ?: return
        try {
            it.begin()
            do {
                val raw = it.getUTF8Text(PageIteratorLevel.RIL_PARA) ?: continue
                val rect = it.getBoundingRect(PageIteratorLevel.RIL_PARA)
                val conf = it.confidence(PageIteratorLevel.RIL_PARA)
                if (conf < minConf || rect.width() < 8 || rect.height() < 8) continue
                val lines = raw.split('\n').map { l -> l.trim() }.filter { l -> l.isNotEmpty() }
                if (lines.isEmpty()) continue
                val sb = StringBuilder()
                for (l in lines) {
                    if (sb.isNotEmpty()) sb.append(if (isCjk(sb.last()) || isCjk(l.first())) "" else " ")
                    sb.append(l)
                }
                val text = sb.toString().replace(cjkGap, "")
                val hasHan = text.any { c -> isCjk(c) && c.isLetter() }
                val letters = text.count { c -> c.isLetterOrDigit() }
                if (!(hasHan && letters >= 1) && letters < 3) continue          // junk like "|" or "a"
                if (out.any { r -> overlap(r.rect, rect) > 0.3f }) continue     // already covered
                out.add(Region(text, Rect(rect), lines.size))
            } while (it.next(PageIteratorLevel.RIL_PARA))
        } finally { it.delete() }
    }

    /** Intersection area as a fraction of the smaller rectangle. */
    private fun overlap(a: Rect, b: Rect): Float {
        val i = Rect()
        if (!i.setIntersect(a, b)) return 0f
        val small = minOf(a.width().toLong() * a.height(), b.width().toLong() * b.height()).coerceAtLeast(1)
        return (i.width().toLong() * i.height()).toFloat() / small
    }
}
