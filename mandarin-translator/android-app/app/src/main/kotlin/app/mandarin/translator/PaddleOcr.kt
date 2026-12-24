package app.mandarin.translator

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * PaddleOCR (PP-OCR) text detection + recognition on ONNX Runtime, with no OpenCV.
 * Deliberately free of Android classes so it can be unit-tested on a plain JVM.
 *
 *   detection  : DB network -> probability map -> threshold -> connected components -> boxes
 *   recognition: CRNN/SVTR + CTC greedy decode, dictionary read from the model's own metadata
 *
 * Text boxes are minimum-area rotated rectangles, so tilted text works. There is no 180° angle classifier.
 */

/** Interleaved RGB pixels, 3 bytes per pixel. */
class RgbImage(val width: Int, val height: Int, val rgb: ByteArray) {
    init { require(rgb.size == width * height * 3) }
}

/** The box is the axis-aligned bounds of the text; lh is the text height (short side of the possibly tilted box). */
data class OcrLine(val left: Int, val top: Int, val right: Int, val bottom: Int, val text: String, val conf: Float, val lh: Int,
                   /** corner points (x0,y0,x1,y1,...) of the tilted box(es); used to build rotated region boxes */
                   val pts: FloatArray = floatArrayOf(left.toFloat(), top.toFloat(), right.toFloat(), top.toFloat(),
                       right.toFloat(), bottom.toFloat(), left.toFloat(), bottom.toFloat()),
                   /** text direction in degrees, in (-90, 90]; 0 = horizontal */
                   val deg: Float = 0f) {
    val cx get() = (left + right) / 2f
    val cy get() = (top + bottom) / 2f
}

/** A paragraph / sign / label: one or more lines grouped together. */
data class OcrRegion(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int, val lines: Int,
                     /** tilted bounding box: centre, size along / across the text, and rotation in degrees */
                     val rcx: Float = (left + right) / 2f, val rcy: Float = (top + bottom) / 2f,
                     val rw: Float = (right - left).toFloat(), val rh: Float = (bottom - top).toFloat(), val deg: Float = 0f)

class PaddleOcr(
    detPath: String,
    recPath: String,
    threads: Int = 4,
    private val detMaxSide: Int = 1280,
    private val dbThresh: Float = 0.3f,
    private val boxThresh: Float = 0.5f,
    private val unclipRatio: Float = 1.6f,
    private val minTextScore: Float = 0.5f,
) : AutoCloseable {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val det: OrtSession
    private val rec: OrtSession
    private val detIn: String
    private val recIn: String
    /** index 0 = CTC blank, last = space */
    private val chars: List<String>

    init {
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        det = env.createSession(detPath, opts)
        rec = env.createSession(recPath, OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        })
        detIn = det.inputNames.first()
        recIn = rec.inputNames.first()
        // ORT's Java API mangles 4-byte UTF-8 characters in metadata, so read the dictionary from the file ourselves.
        val dict = readOnnxMetadata(java.io.File(recPath).readBytes(), "character")
            ?: throw IllegalStateException("Recognition model has no character dictionary")
        val list = dict.split('\n').map { it.trimEnd('\r') }.toMutableList()
        if (list.isNotEmpty() && list.last().isEmpty()) list.removeAt(list.size - 1)
        chars = listOf("") + list + " "
    }

    override fun close() { det.close(); rec.close() }

    // ================================================================= public API

    fun recognizeRegions(img: RgbImage): List<OcrRegion> = groupIntoRegions(recognizeLines(img))

    /** Recognises [img] as a single, already-cropped line of text (no detection step), e.g. handwriting. */
    fun recognizeLine(img: RgbImage): Pair<String, Float> =
        recognize(img, Box(img.width / 2f, img.height / 2f, 1f, 0f, img.width.toFloat(), img.height.toFloat()))

    fun recognizeLines(img: RgbImage): List<OcrLine> {
        val out = ArrayList<OcrLine>()
        for (b in detect(img)) {
            val (text, conf) = recognize(img, b)
            if (text.isBlank() || conf < minTextScore) continue
            val c = b.corners()
            val xs = floatArrayOf(c[0], c[2], c[4], c[6]); val ys = floatArrayOf(c[1], c[3], c[5], c[7])
            out.add(OcrLine(
                xs.min().toInt().coerceIn(0, img.width), ys.min().toInt().coerceIn(0, img.height),
                ceil(xs.max()).toInt().coerceIn(0, img.width), ceil(ys.max()).toInt().coerceIn(0, img.height),
                text, conf, max(1f, b.th).roundToInt(), c.copyOf(), tiltDeg(b.ux, b.uy)))
        }
        return out
    }

    // ================================================================= detection

    /**
     * A rotated text box in source-image pixels. [ux],[uy] is the unit vector along the text direction
     * (always pointing right); the perpendicular "down" vector is (-uy, ux).
     */
    internal class Box(val cx: Float, val cy: Float, val ux: Float, val uy: Float, val len: Float, val th: Float) {
        fun corners(): FloatArray {
            val vx = -uy; val vy = ux
            val hl = len / 2; val ht = th / 2
            return floatArrayOf(
                cx - ux * hl - vx * ht, cy - uy * hl - vy * ht,   // top-left
                cx + ux * hl - vx * ht, cy + uy * hl - vy * ht,   // top-right
                cx + ux * hl + vx * ht, cy + uy * hl + vy * ht,   // bottom-right
                cx - ux * hl + vx * ht, cy - uy * hl + vy * ht)   // bottom-left
        }
    }

    internal fun detect(img: RgbImage): List<Box> {
        val sw = img.width; val sh = img.height
        var ratio = 1f
        if (max(sw, sh) > detMaxSide) ratio = detMaxSide.toFloat() / max(sw, sh)
        val rw = max(32, ((sw * ratio) / 32f).roundToInt() * 32)
        val rh = max(32, ((sh * ratio) / 32f).roundToInt() * 32)

        val input = FloatArray(3 * rh * rw)
        resizeNormalize(img, 0, 0, sw, sh, rw, rh, input, rw, 0, DET_MEAN, DET_STD)
        val prob = FloatArray(rh * rw)
        runOnce(det, detIn, input, longArrayOf(1, 3, rh.toLong(), rw.toLong())) { buf, _ -> buf.get(prob) }

        // threshold + 2x2 dilation (extends the mask one pixel up/left, like cv2.dilate with a 2x2 kernel)
        val seg = BooleanArray(rh * rw) { prob[it] > dbThresh }
        val mask = BooleanArray(rh * rw)
        for (y in 0 until rh) for (x in 0 until rw) {
            var v = seg[y * rw + x]
            if (!v && x > 0 && seg[y * rw + x - 1]) v = true
            if (!v && y > 0 && seg[(y - 1) * rw + x]) v = true
            if (!v && x > 0 && y > 0 && seg[(y - 1) * rw + x - 1]) v = true
            mask[y * rw + x] = v
        }

        val boxes = ArrayList<Box>()
        val visited = BooleanArray(rh * rw)
        val stack = IntArray(rh * rw)
        val sx = sw.toFloat() / rw; val sy = sh.toFloat() / rh
        var candidates = 0
        for (start in mask.indices) {
            if (!mask[start] || visited[start]) continue
            if (++candidates > 1000) break
            // flood fill (8-connected), remembering boundary pixels
            var sp = 0
            stack[sp++] = start; visited[start] = true
            val bx = ArrayList<Int>(); val by = ArrayList<Int>()
            var n = 0
            while (sp > 0) {
                val p = stack[--sp]
                val x = p % rw; val y = p / rw
                n++
                if (x == 0 || y == 0 || x == rw - 1 || y == rh - 1 ||
                    !mask[p - 1] || !mask[p + 1] || !mask[p - rw] || !mask[p + rw]) { bx.add(x); by.add(y) }
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx; val ny = y + dy
                    if (nx < 0 || ny < 0 || nx >= rw || ny >= rh) continue
                    val np = ny * rw + nx
                    if (mask[np] && !visited[np]) { visited[np] = true; stack[sp++] = np }
                }
            }
            if (n < 8) continue
            val r = minAreaRect(bx, by) ?: continue
            if (min(r.len, r.th) < 3f) continue

            // "fast" box score: mean probability inside the rotated box
            if (rectScore(prob, rw, rh, r) < boxThresh) continue

            // unclip: grow the box by d = area * ratio / perimeter
            val d = r.len * r.th * unclipRatio / (2f * (r.len + r.th))
            val len = r.len + 2 * d; val th = r.th + 2 * d
            if (min(len, th) < 5f) continue

            // map from the network's input grid to source pixels (the grid scale differs slightly per axis)
            val udx = r.ux * sx; val udy = r.uy * sy
            val un = kotlin.math.sqrt(udx * udx + udy * udy)
            val vdx = -r.uy * sx; val vdy = r.ux * sy
            val vn = kotlin.math.sqrt(vdx * vdx + vdy * vdy)
            val box = Box(r.cx * sx, r.cy * sy, udx / un, udy / un, len * un, th * vn)
            if (min(box.len, box.th) <= 3f) continue
            boxes.add(box)
        }
        return boxes
    }

    private class Rect(val cx: Float, val cy: Float, val ux: Float, val uy: Float, val len: Float, val th: Float)

    /** Mean probability of the pixels whose centres lie inside [r]. */
    private fun rectScore(prob: FloatArray, w: Int, h: Int, r: Rect): Float {
        val vx = -r.uy; val vy = r.ux
        val ex = abs(r.ux) * r.len / 2 + abs(vx) * r.th / 2
        val ey = abs(r.uy) * r.len / 2 + abs(vy) * r.th / 2
        val x0 = max(0, floor(r.cx - ex).toInt()); val x1 = min(w - 1, ceil(r.cx + ex).toInt())
        val y0 = max(0, floor(r.cy - ey).toInt()); val y1 = min(h - 1, ceil(r.cy + ey).toInt())
        var sum = 0.0; var n = 0
        for (y in y0..y1) for (x in x0..x1) {
            val dx = x - r.cx; val dy = y - r.cy
            if (abs(dx * r.ux + dy * r.uy) <= r.len / 2 + 0.5f && abs(dx * vx + dy * vy) <= r.th / 2 + 0.5f) { sum += prob[y * w + x]; n++ }
        }
        return if (n == 0) 0f else (sum / n).toFloat()
    }

    /**
     * Minimum-area bounding rectangle of a point set (convex hull + rotating calipers over the hull edges).
     * The result's text direction is the long side, unless the box is nearly square, then the more horizontal one.
     */
    private fun minAreaRect(xs: List<Int>, ys: List<Int>): Rect? {
        val pts = xs.indices.map { longArrayOf(xs[it].toLong(), ys[it].toLong()) }
            .sortedWith(compareBy({ it[0] }, { it[1] })).distinctBy { it[0] * 100000 + it[1] }
        if (pts.size < 3) return null
        fun cross(o: LongArray, a: LongArray, b: LongArray) = (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])
        val hull = ArrayList<LongArray>()
        for (p in pts) { while (hull.size >= 2 && cross(hull[hull.size - 2], hull[hull.size - 1], p) <= 0) hull.removeAt(hull.size - 1); hull.add(p) }
        val lower = hull.size + 1
        for (i in pts.size - 2 downTo 0) { val p = pts[i]; while (hull.size >= lower && cross(hull[hull.size - 2], hull[hull.size - 1], p) <= 0) hull.removeAt(hull.size - 1); hull.add(p) }
        hull.removeAt(hull.size - 1)
        if (hull.size < 3) return null

        var bestArea = Float.MAX_VALUE
        var bex = 1f; var bey = 0f; var ba = 0f; var bb = 0f; var bcx = 0f; var bcy = 0f
        for (i in hull.indices) {
            val p = hull[i]; val q = hull[(i + 1) % hull.size]
            var ex = (q[0] - p[0]).toFloat(); var ey = (q[1] - p[1]).toFloat()
            val l = kotlin.math.sqrt(ex * ex + ey * ey); if (l == 0f) continue
            ex /= l; ey /= l
            val nx = -ey; val ny = ex
            var minE = Float.MAX_VALUE; var maxE = -Float.MAX_VALUE; var minN = Float.MAX_VALUE; var maxN = -Float.MAX_VALUE
            for (h in hull) {
                val e = h[0] * ex + h[1] * ey; val nn = h[0] * nx + h[1] * ny
                if (e < minE) minE = e; if (e > maxE) maxE = e; if (nn < minN) minN = nn; if (nn > maxN) maxN = nn
            }
            val area = (maxE - minE) * (maxN - minN)
            if (area < bestArea) {
                bestArea = area; bex = ex; bey = ey; ba = maxE - minE; bb = maxN - minN
                val ce = (minE + maxE) / 2; val cn = (minN + maxN) / 2
                bcx = ex * ce + nx * cn; bcy = ey * ce + ny * cn
            }
        }
        if (bestArea == Float.MAX_VALUE) return null
        // axes: e = (bex,bey) with extent ba, n = (-bey,bex) with extent bb
        var ux = bex; var uy = bey; var len = ba; var th = bb
        val longIsE = ba >= bb
        val aspect = max(ba, bb) / max(1f, min(ba, bb))
        val useE = if (aspect >= 1.5f) longIsE else abs(bex) >= abs(bey)
        if (useE) { ux = bex; uy = bey; len = ba; th = bb } else { ux = -bey; uy = bex; len = bb; th = ba }
        if (ux < 0f || (ux == 0f && uy < 0f)) { ux = -ux; uy = -uy }
        return Rect(bcx, bcy, ux, uy, len, th)
    }

    // ================================================================= recognition

    /** One recognised character with its best alternatives (most likely first): [chars] and their probabilities [probs]. */
    class CharCands(val chars: List<String>, val probs: List<Float>)

    /** Like [recognizeLine] but also returns the top [k] candidate characters for every recognised character. */
    fun recognizeLineCandidates(img: RgbImage, k: Int = 3, kana: Boolean = false): List<CharCands> {
        val box = Box(img.width / 2f, img.height / 2f, 1f, 0f, img.width.toFloat(), img.height.toFloat())
        return recognizeDetailed(img, box, k, kana)
    }

    /** Dictionary entries that are single Chinese characters (BMP CJK ideographs). */
    private val han: IntArray by lazy { chars.indices.filter { it > 0 && chars[it].length == 1 && chars[it][0] in '\u3400'..'\u9fff' }.toIntArray() }
    /** Chinese characters plus hiragana, katakana and the long-vowel mark, for Japanese handwriting. */
    private val hanKana: IntArray by lazy {
        chars.indices.filter { it > 0 && chars[it].length == 1 && chars[it][0].let { c -> c in '\u3400'..'\u9fff' || c in '\u3041'..'\u30ff' } }.toIntArray() }

    /**
     * Handwriting decode: only Chinese characters may win (a bare stroke is 一, not "1"), and if nothing beats the CTC blank
     * anywhere (sparse or tiny drawings) we still return the single most Chinese-looking slice as a low-confidence guess
     * instead of nothing. Each character carries its top-[k] alternatives.
     */
    private fun recognizeDetailed(img: RgbImage, box: Box, k: Int, kana: Boolean): List<CharCands> {
        val h = REC_H
        val w = max(8, (h * box.len / box.th).toInt())
        val input = FloatArray(3 * h * w)
        sampleRotated(img, box, w, h, input)
        var logits = FloatArray(0); var steps = 0; var classes = 0
        runOnce(rec, recIn, input, longArrayOf(1, 3, h.toLong(), w.toLong())) { buf, shape ->
            steps = shape[1].toInt(); classes = shape[2].toInt()
            logits = FloatArray(steps * classes); buf.get(logits)
        }
        val hanIdx = (if (kana) hanKana else han).filter { it < classes }
        val bestHan = IntArray(steps); val bestP = FloatArray(steps)
        for (s in 0 until steps) {
            var b = hanIdx[0]; var bv = -Float.MAX_VALUE; val o = s * classes
            for (c in hanIdx) if (logits[o + c] > bv) { bv = logits[o + c]; b = c }
            bestHan[s] = b; bestP[s] = bv
        }
        fun cands(step: Int, renorm: Boolean): CharCands {
            val o = step * classes
            val top = hanIdx.sortedByDescending { logits[o + it] }.take(k)
            val z = if (renorm) hanIdx.sumOf { logits[o + it].toDouble() }.toFloat().coerceAtLeast(1e-12f) else 1f
            return CharCands(top.map { chars[it] }, top.map { logits[o + it] / z })
        }
        val out = ArrayList<CharCands>()
        var s = 0
        while (s < steps) {
            if (bestP[s] <= logits[s * classes]) { s++; continue }          // blank wins this slice
            // a run of identical winners is one character: take the slice where it is most certain
            var e = s; var peak = s
            while (e + 1 < steps && bestP[e + 1] > logits[(e + 1) * classes] && bestHan[e + 1] == bestHan[s]) {
                e++; if (bestP[e] > bestP[peak]) peak = e
            }
            out.add(cands(peak, false))
            s = e + 1
        }
        if (out.isEmpty() && steps > 0) {
            var pk = 0; for (t in 1 until steps) if (bestP[t] > bestP[pk]) pk = t
            out.add(cands(pk, true))      // best guess among Chinese characters, shown as uncertain
        }
        return out
    }

    private fun recognize(img: RgbImage, box: Box): Pair<String, Float> {
        val h = REC_H
        val w = max(8, (h * box.len / box.th).toInt())
        val input = FloatArray(3 * h * w)
        sampleRotated(img, box, w, h, input)

        var logits = FloatArray(0); var steps = 0; var classes = 0
        runOnce(rec, recIn, input, longArrayOf(1, 3, h.toLong(), w.toLong())) { buf, shape ->
            steps = shape[1].toInt(); classes = shape[2].toInt()
            logits = FloatArray(steps * classes); buf.get(logits)
        }

        val sb = StringBuilder(); var confSum = 0f; var kept = 0; var prev = -1
        for (s in 0 until steps) {
            var best = 0; var bestV = -Float.MAX_VALUE
            val off = s * classes
            for (c in 0 until classes) { val v = logits[off + c]; if (v > bestV) { bestV = v; best = c } }
            if (best != 0 && best != prev && best < chars.size) { sb.append(chars[best]); confSum += bestV; kept++ }
            prev = best
        }
        return sb.toString() to (if (kept == 0) 0f else confSum / kept)
    }

    // ================================================================= ONNX helpers

    private fun runOnce(session: OrtSession, name: String, data: FloatArray, shape: LongArray,
                        sink: (java.nio.FloatBuffer, LongArray) -> Unit) {
        val bb = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder())
        bb.asFloatBuffer().put(data)
        val fb = bb.asFloatBuffer()
        OnnxTensor.createTensor(env, fb, shape).use { tensor ->
            session.run(mapOf(name to tensor)).use { res ->
                val out = res.get(0) as OnnxTensor
                sink(out.floatBuffer, out.info.shape)
            }
        }
    }

    /**
     * Bilinear-resizes the (sx,sy,sw,sh) window of [img] to dw x dh, normalises, and writes CHW planes
     * in BGR order (what PaddleOCR's OpenCV pipeline feeds the networks) into [out].
     */
    private fun resizeNormalize(img: RgbImage, sx: Int, sy: Int, sw: Int, sh: Int, dw: Int, dh: Int,
                                out: FloatArray, planeW: Int, planeOffset: Int, mean: FloatArray, std: FloatArray) {
        val src = img.rgb; val iw = img.width
        val plane = dh * planeW
        val scaleX = sw.toFloat() / dw; val scaleY = sh.toFloat() / dh
        val inv = 1f / 255f
        for (y in 0 until dh) {
            var fy = (y + 0.5f) * scaleY - 0.5f
            if (fy < 0f) fy = 0f; if (fy > sh - 1f) fy = sh - 1f
            val y0 = fy.toInt(); val y1 = min(y0 + 1, sh - 1); val wy = fy - y0
            for (x in 0 until dw) {
                var fx = (x + 0.5f) * scaleX - 0.5f
                if (fx < 0f) fx = 0f; if (fx > sw - 1f) fx = sw - 1f
                val x0 = fx.toInt(); val x1 = min(x0 + 1, sw - 1); val wx = fx - x0
                val p00 = ((sy + y0) * iw + sx + x0) * 3; val p01 = ((sy + y0) * iw + sx + x1) * 3
                val p10 = ((sy + y1) * iw + sx + x0) * 3; val p11 = ((sy + y1) * iw + sx + x1) * 3
                val o = planeOffset + y * planeW + x
                for (c in 0..2) {                     // c = 0:B 1:G 2:R  -> source channel 2-c
                    val sc = 2 - c
                    val top = (src[p00 + sc].toInt() and 255) * (1 - wx) + (src[p01 + sc].toInt() and 255) * wx
                    val bot = (src[p10 + sc].toInt() and 255) * (1 - wx) + (src[p11 + sc].toInt() and 255) * wx
                    val v = (top * (1 - wy) + bot * wy) * inv
                    out[o + c * plane] = (v - mean[c]) / std[c]
                }
            }
        }
    }

    /** Samples the rotated [box] into an upright dw x dh crop (bilinear, border replicated), normalised like recognition input. */
    private fun sampleRotated(img: RgbImage, box: Box, dw: Int, dh: Int, out: FloatArray) {
        val src = img.rgb; val iw = img.width; val ih = img.height
        val vx = -box.uy; val vy = box.ux
        val plane = dh * dw
        val inv = 1f / 255f
        for (y in 0 until dh) {
            val tv = ((y + 0.5f) / dh - 0.5f) * box.th
            for (x in 0 until dw) {
                val tu = ((x + 0.5f) / dw - 0.5f) * box.len
                var fx = box.cx + box.ux * tu + vx * tv - 0.5f
                var fy = box.cy + box.uy * tu + vy * tv - 0.5f
                if (fx < 0f) fx = 0f; if (fx > iw - 1f) fx = iw - 1f
                if (fy < 0f) fy = 0f; if (fy > ih - 1f) fy = ih - 1f
                val x0 = fx.toInt(); val y0 = fy.toInt(); val x1 = min(x0 + 1, iw - 1); val y1 = min(y0 + 1, ih - 1)
                val wx = fx - x0; val wy = fy - y0
                val p00 = (y0 * iw + x0) * 3; val p01 = (y0 * iw + x1) * 3; val p10 = (y1 * iw + x0) * 3; val p11 = (y1 * iw + x1) * 3
                val o = y * dw + x
                for (c in 0..2) {
                    val sc = 2 - c
                    val top = (src[p00 + sc].toInt() and 255) * (1 - wx) + (src[p01 + sc].toInt() and 255) * wx
                    val bot = (src[p10 + sc].toInt() and 255) * (1 - wx) + (src[p11 + sc].toInt() and 255) * wx
                    out[o + c * plane] = ((top * (1 - wy) + bot * wy) * inv - REC_MEAN[c]) / REC_STD[c]
                }
            }
        }
    }

    companion object {
        private const val REC_H = 48
        private val DET_MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val DET_STD = floatArrayOf(0.229f, 0.224f, 0.225f)
        private val REC_MEAN = floatArrayOf(0.5f, 0.5f, 0.5f)
        private val REC_STD = floatArrayOf(0.5f, 0.5f, 0.5f)


        /**
         * Reads one metadata_props entry from an ONNX file (ModelProto field 14: repeated StringStringEntryProto{1:key,2:value}).
         * Only top-level fields are walked; the large graph field is skipped by its length.
         */
        internal fun readOnnxMetadata(b: ByteArray, wantedKey: String): String? {
            var p = 0
            fun varint(): Long {
                var r = 0L; var shift = 0
                while (true) {
                    val x = b[p++].toInt() and 0xff
                    r = r or ((x and 0x7f).toLong() shl shift)
                    if (x and 0x80 == 0) return r
                    shift += 7
                }
            }
            while (p < b.size) {
                val tag = varint()
                val field = (tag ushr 3).toInt()
                when ((tag and 7).toInt()) {
                    0 -> varint()
                    1 -> p += 8
                    5 -> p += 4
                    2 -> {
                        val len = varint().toInt()
                        if (field == 14) {
                            var q = p; val end = p + len
                            var key: String? = null; var value: String? = null
                            while (q < end) {
                                var t = 0L; var sh = 0
                                while (true) { val x = b[q++].toInt() and 0xff; t = t or ((x and 0x7f).toLong() shl sh); if (x and 0x80 == 0) break; sh += 7 }
                                var l = 0; sh = 0
                                while (true) { val x = b[q++].toInt() and 0xff; l = l or ((x and 0x7f) shl sh); if (x and 0x80 == 0) break; sh += 7 }
                                val str = String(b, q, l, Charsets.UTF_8); q += l
                                if ((t ushr 3).toInt() == 1) key = str else if ((t ushr 3).toInt() == 2) value = str
                            }
                            if (key == wantedKey) return value
                        }
                        p += len
                    }
                    else -> return null
                }
            }
            return null
        }

        private fun isCjk(c: Char) = c in '\u3000'..'\u303f' || c in '\u3400'..'\u9fff' || c in '\uff00'..'\uffef'

        /** Joins two pieces of text: no space between two Chinese characters, a space otherwise. */
        internal fun join(a: String, b: String): String {
            if (a.isEmpty()) return b
            if (b.isEmpty()) return a
            return a + (if (isCjk(a.last()) && isCjk(b.first())) "" else " ") + b
        }

        /**
         * Lines -> regions for tap-to-translate.
         *  1. pieces on the same row (PP-OCR splits at script changes: "欢迎光临" | "Welcome") are merged;
         *  2. consecutive rows of similar size, close together and aligned are merged into a paragraph.
         */
        /** Text direction in degrees, in (-90, 90]. */
        internal fun tiltDeg(ux: Float, uy: Float): Float {
            var d = Math.toDegrees(atan2(uy.toDouble(), ux.toDouble())).toFloat()
            if (d > 90f) d -= 180f else if (d <= -90f) d += 180f
            return d
        }

        /** Tightest rectangle at angle [deg] around [pts]. */
        internal fun tiltedRegion(text: String, l: Int, t: Int, r: Int, b: Int, n: Int, pts: FloatArray, deg: Float): OcrRegion {
            if (abs(deg) < 1f) return OcrRegion(text, l, t, r, b, n)
            val th = Math.toRadians(deg.toDouble()); val c = cos(th).toFloat(); val s = sin(th).toFloat()
            var x0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
            var i = 0
            while (i < pts.size) {
                val x = pts[i] * c + pts[i + 1] * s; val y = -pts[i] * s + pts[i + 1] * c
                x0 = min(x0, x); x1 = max(x1, x); y0 = min(y0, y); y1 = max(y1, y)
                i += 2
            }
            val mx = (x0 + x1) / 2; val my = (y0 + y1) / 2
            return OcrRegion(text, l, t, r, b, n, mx * c - my * s, mx * s + my * c, x1 - x0, y1 - y0, deg)
        }

        private fun isCjk(l: OcrLine): Boolean {
            val t = l.text.filter { !it.isWhitespace() }
            return t.isNotEmpty() && t.count { isCjk(it) } * 2 >= t.length
        }

        fun groupIntoRegions(input: List<OcrLine>): List<OcrRegion> {
            val flat = input.filter { abs(it.deg) < 12f }
            val out = ArrayList<OcrRegion>(groupFlat(flat))
            // Tilted lines: cluster by angle, rotate each cluster upright, group it like flat text, rotate the boxes back.
            val tilted = input.filter { abs(it.deg) >= 12f }.sortedBy { it.deg }
            var i = 0
            while (i < tilted.size) {
                var j = i
                while (j < tilted.size && tilted[j].deg - tilted[i].deg <= 12f) j++
                val cl = tilted.subList(i, j); i = j
                val deg = cl.map { it.deg }.average().toFloat()
                val th = Math.toRadians(deg.toDouble()); val c = cos(th).toFloat(); val s = sin(th).toFloat()
                val up = cl.map { ln ->
                    val q = FloatArray(ln.pts.size)
                    var k = 0
                    while (k < q.size) { q[k] = ln.pts[k] * c + ln.pts[k + 1] * s; q[k + 1] = -ln.pts[k] * s + ln.pts[k + 1] * c; k += 2 }
                    var x0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
                    k = 0
                    while (k < q.size) { x0 = min(x0, q[k]); x1 = max(x1, q[k]); y0 = min(y0, q[k + 1]); y1 = max(y1, q[k + 1]); k += 2 }
                    OcrLine(floor(x0).toInt(), floor(y0).toInt(), ceil(x1).toInt(), ceil(y1).toInt(), ln.text, ln.conf, ln.lh, q, 0f)
                }
                for (g in groupFlat(up)) {
                    val mx = (g.left + g.right) / 2f; val my = (g.top + g.bottom) / 2f
                    val cx = mx * c - my * s; val cy = mx * s + my * c
                    val w = (g.right - g.left).toFloat(); val h = (g.bottom - g.top).toFloat()
                    val ex = (abs(c) * w + abs(s) * h) / 2; val ey = (abs(s) * w + abs(c) * h) / 2
                    out.add(OcrRegion(g.text, floor(cx - ex).toInt(), floor(cy - ey).toInt(), ceil(cx + ex).toInt(), ceil(cy + ey).toInt(),
                        g.lines, cx, cy, w, h, deg))
                }
            }
            return out
        }

        private fun groupFlat(input: List<OcrLine>): List<OcrRegion> {
            if (input.isEmpty()) return emptyList()
            // 1) same-row merge
            val rows = ArrayList<OcrLine>()
            for (ln in input.sortedWith(compareBy({ it.cy }, { it.left }))) {
                var merged = false
                for (i in rows.indices) {
                    val r = rows[i]
                    val sameRow = abs(r.cy - ln.cy) <= 0.5f * min(r.lh, ln.lh)
                    val gapX = max(ln.left - r.right, r.left - ln.right)
                    if (sameRow && isCjk(r) == isCjk(ln) && gapX <= 0.5f * max(r.lh, ln.lh)) {
                        val (a, b) = if (ln.left >= r.left) r to ln else ln to r
                        rows[i] = OcrLine(min(r.left, ln.left), min(r.top, ln.top), max(r.right, ln.right),
                            max(r.bottom, ln.bottom), join(a.text, b.text), min(r.conf, ln.conf), max(r.lh, ln.lh),
                            r.pts + ln.pts, if (r.text.length >= ln.text.length) r.deg else ln.deg)
                        merged = true; break
                    }
                }
                if (!merged) rows.add(ln)
            }
            rows.sortWith(compareBy({ it.cy }, { it.left }))

            // 2) paragraph merge
            class Group(var text: String, var l: Int, var t: Int, var r: Int, var b: Int, var last: OcrLine, var n: Int, var pts: FloatArray, var degW: Float, var wsum: Float)
            val groups = ArrayList<Group>()
            for (ln in rows) {
                var best: Group? = null; var bestGap = Float.MAX_VALUE
                for (g in groups) {
                    val p = g.last
                    val hr = ln.lh.toFloat() / p.lh
                    if (hr < 0.8f || hr > 1.25f) continue
                    if ((p.text.trimEnd().lastOrNull() ?: ' ') in "。！？!?") continue   // sentence ended: next line is a new phrase
                    if (isCjk(ln) != isCjk(p)) continue   // never merge across scripts (e.g. a bilingual sign)
                    if ((ln.right - ln.left) > 1.3f * (p.right - p.left)) continue   // a paragraph line is not wider than the one above
                    val dy = ln.cy - p.cy
                    val gap = dy - (ln.lh + p.lh) / 2f
                    if (dy < 0.6f * p.lh || gap > 0.75f * p.lh || gap < -0.3f * p.lh) continue
                    val leftAligned = abs(ln.left - p.left) <= 0.8f * p.lh
                    val centered = abs(ln.cx - p.cx) <= 0.8f * p.lh
                    val overlapX = min(ln.right, p.right) - max(ln.left, p.left)
                    if (!(leftAligned || centered) || overlapX <= 0) continue
                    if (gap < bestGap) { bestGap = gap; best = g }
                }
                if (best == null) groups.add(Group(ln.text, ln.left, ln.top, ln.right, ln.bottom, ln, 1, ln.pts, ln.deg * ln.text.length, ln.text.length.toFloat()))
                else {
                    best.text = join(best.text, ln.text)
                    best.l = min(best.l, ln.left); best.t = min(best.t, ln.top)
                    best.r = max(best.r, ln.right); best.b = max(best.b, ln.bottom)
                    best.last = ln; best.n++
                    best.pts += ln.pts; best.degW += ln.deg * ln.text.length; best.wsum += ln.text.length
                }
            }
            return groups.map { g -> tiltedRegion(g.text, g.l, g.t, g.r, g.b, g.n, g.pts, g.degW / max(1f, g.wsum)) }
        }
    }
}
