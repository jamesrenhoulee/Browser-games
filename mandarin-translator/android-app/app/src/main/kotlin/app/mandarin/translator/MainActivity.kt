package app.mandarin.translator

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.activity.result.contract.ActivityResultContracts
import java.io.File
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private lateinit var models: OcrModels
    private lateinit var translator: Translator
    @Volatile private var studyLang = "zh"
    private val downloader = Executors.newCachedThreadPool()      // downloads
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    // --- picture -> text regions (OCR) ---
    private lateinit var ocr: OcrEngine
    private val ocrWorker = Executors.newSingleThreadExecutor()
    private fun capturesDir() = File(cacheDir, "captures").apply { mkdirs() }
    private fun captureFile() = File(capturesDir(), "capture.jpg")

    // --- in-app camera (live preview, one-tap capture, optional live translation) ---
    private lateinit var preview: PreviewView
    private var camProvider: ProcessCameraProvider? = null
    private var camera: androidx.camera.core.Camera? = null
    private var imageCapture: ImageCapture? = null
    private val analysisExec = Executors.newSingleThreadExecutor()
    @Volatile private var liveOn = false
    @Volatile private var liveBusy = false
    private var lastLive = 0L

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else {
            emit(JSONObject().put("type", "toast").put("msg", "Camera permission is needed to scan."))
            emit(JSONObject().put("type", "cam_denied"))
        }
    }

    private fun startCamera() {
        val fut = ProcessCameraProvider.getInstance(this)
        fut.addListener({
            try {
                val provider = fut.get(); camProvider = provider
                val pv = Preview.Builder().setTargetAspectRatio(AspectRatio.RATIO_4_3).build()
                    .also { it.setSurfaceProvider(preview.surfaceProvider) }
                val cap = ImageCapture.Builder().setTargetAspectRatio(AspectRatio.RATIO_4_3)
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
                val an = ImageAnalysis.Builder().setTargetAspectRatio(AspectRatio.RATIO_4_3)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888).build()
                    .also { it.setAnalyzer(analysisExec) { img -> analyze(img) } }
                imageCapture = cap
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, cap, an)
                preview.visibility = android.view.View.VISIBLE
            } catch (e: Throwable) {
                emit(JSONObject().put("type", "toast").put("msg", "Couldn't start the camera: ${e.message}"))
                emit(JSONObject().put("type", "cam_denied"))
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopCamera() {
        liveOn = false
        camProvider?.unbindAll(); imageCapture = null; camera = null
        if (::preview.isInitialized) preview.visibility = android.view.View.GONE
    }

    private fun analyze(img: ImageProxy) {
        try {
            val now = System.currentTimeMillis()
            if (!liveOn || liveBusy || now - lastLive < 300) return
            liveBusy = true
            try {
                val raw = img.toBitmap()
                val m = Matrix().apply { postRotate(img.imageInfo.rotationDegrees.toFloat()) }
                val rot = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
                val sc = minOf(1f, 960f / maxOf(rot.width, rot.height))
                val bmp = if (sc < 1f) Bitmap.createScaledBitmap(rot, (rot.width * sc).toInt(), (rot.height * sc).toInt(), true) else rot
                val regions = JSONArray()
                for (r in ocr.recognize(bmp)) {
                    regions.put(JSONObject().put("text", r.text).put("lines", r.lines)
                        .put("x", r.left).put("y", r.top).put("w", r.right - r.left).put("h", r.bottom - r.top)
                        .put("cx", r.rcx.toDouble()).put("cy", r.rcy.toDouble())
                        .put("rw", r.rw.toDouble()).put("rh", r.rh.toDouble()).put("deg", r.deg.toDouble()))
                }
                if (liveOn) emit(JSONObject().put("type", "live_result").put("w", bmp.width).put("h", bmp.height).put("regions", regions))
            } catch (_: Throwable) {
            } finally { liveBusy = false; lastLive = System.currentTimeMillis() }
        } finally { img.close() }
    }

    /** Grabs the frame currently on screen so the page can freeze on it at once; the full photo replaces it when ready. */
    private fun snapPreview() {
        val bm = try { if (::preview.isInitialized) preview.bitmap else null } catch (_: Throwable) { null } ?: return
        ocrWorker.execute {
            try {
                File(capturesDir(), "snap.jpg").outputStream().use { bm.compress(Bitmap.CompressFormat.JPEG, 85, it) }
                val url = "https://appassets.androidplatform.net/captures/snap.jpg?t=${System.currentTimeMillis()}"
                emit(JSONObject().put("type", "scan_snap").put("url", url).put("w", bm.width).put("h", bm.height))
            } catch (_: Throwable) {}
        }
    }

    private fun takePhoto() {
        val cap = imageCapture ?: return
        liveOn = false
        // In-memory capture: no JPEG file write/read-back/EXIF pass before the picture can be shown.
        cap.takePicture(ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val rot = image.imageInfo.rotationDegrees
                    val bytes = try { image.planes[0].buffer.let { b -> ByteArray(b.remaining()).also { b.get(it) } } } finally { image.close() }
                    emit(JSONObject().put("type", "ocr_start"))
                    runOcrWith { decodeJpeg(bytes, rot) }
                }
                override fun onError(e: ImageCaptureException) {
                    emit(JSONObject().put("type", "ocr_error").put("msg", e.message ?: "capture failed"))
                }
            })
    }
    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) runOcr(uri) else emit(JSONObject().put("type", "ocr_cancel"))
    }

    /** Decodes, applies EXIF rotation and downsizes so the long side is at most [maxSide]. */
    private fun loadBitmap(uri: Uri, maxSide: Int = 2200): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide * 2) sample *= 2
        val raw = contentResolver.openInputStream(uri)!!.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: throw IllegalStateException("Could not read the picture")
        val orientation = try {
            contentResolver.openInputStream(uri)!!.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        } catch (_: Exception) { ExifInterface.ORIENTATION_NORMAL }
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(-90f); m.postScale(-1f, 1f) }
        }
        val scale = minOf(1f, maxSide.toFloat() / maxOf(raw.width, raw.height))
        if (scale < 1f) m.postScale(scale, scale)
        return if (m.isIdentity) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
    }

    private fun decodeJpeg(bytes: ByteArray, rotation: Int, maxSide: Int = 1800): Bitmap {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, b)
        var sample = 1
        while (maxOf(b.outWidth, b.outHeight) / (sample * 2) >= maxSide) sample *= 2
        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw IllegalStateException("Could not read the picture")
        val m = Matrix().apply { postRotate(rotation.toFloat()) }
        val scale = minOf(1f, maxSide.toFloat() / maxOf(raw.width, raw.height))
        m.postScale(scale, scale)
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
    }

    private fun runOcr(uri: Uri) {
        emit(JSONObject().put("type", "ocr_start"))
        runOcrWith { loadBitmap(uri) }
    }

    private fun runOcrWith(load: () -> Bitmap) {
        ocrWorker.execute {
            try {
                val bmp = load()
                File(capturesDir(), "scan.jpg").outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }
                val url = "https://appassets.androidplatform.net/captures/scan.jpg?t=${System.currentTimeMillis()}"
                // show the picture right away; the text boxes follow when OCR finishes
                emit(JSONObject().put("type", "scan_preview").put("url", url).put("w", bmp.width).put("h", bmp.height))
                val regions = JSONArray()
                for (r in ocr.recognize(bmp)) {
                    val pad = 3
                    val x = maxOf(0, r.left - pad); val y = maxOf(0, r.top - pad)
                    regions.put(JSONObject()
                        .put("text", r.text).put("lines", r.lines)
                        .put("x", x).put("y", y)
                        .put("w", minOf(bmp.width, r.right + pad) - x)
                        .put("h", minOf(bmp.height, r.bottom + pad) - y)
                        .put("cx", r.rcx.toDouble()).put("cy", r.rcy.toDouble())
                        .put("rw", r.rw.toDouble() + 2 * pad).put("rh", r.rh.toDouble() + 2 * pad).put("deg", r.deg.toDouble()))
                }
                emit(JSONObject().put("type", "scan_result")
                    .put("url", url)
                    .put("w", bmp.width).put("h", bmp.height).put("regions", regions))
            } catch (e: Throwable) {
                emit(JSONObject().put("type", "ocr_error").put("msg", e.message ?: e.toString()))
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        models = OcrModels(this)
        translator = Translator()
        translator.refresh { emit(JSONObject().put("type", "refresh")) }
        ocr = OcrEngine(models)
        tts = TextToSpeech(this) { ttsReady = it == TextToSpeech.SUCCESS }

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/captures/", WebViewAssetLoader.InternalStoragePathHandler(this, capturesDir()))
            .addPathHandler("/data/", WebViewAssetLoader.InternalStoragePathHandler(this, File(filesDir, "data").apply { mkdirs() }))
            .build()
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.allowFileAccess = false
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? =
                    loader.shouldInterceptRequest(r.url)
            }
            // Without this, window.confirm() silently returns false inside a WebView.
            webChromeClient = object : android.webkit.WebChromeClient() {
                override fun onJsConfirm(v: WebView, url: String?, message: String?, result: android.webkit.JsResult): Boolean {
                    androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                        .setMessage(message)
                        .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
                        .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
                        .setOnCancelListener { result.cancel() }
                        .show()
                    return true
                }
            }
            addJavascriptInterface(Bridge(), "Native")
        }
        preview = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            visibility = android.view.View.GONE
        }
        web.setBackgroundColor(Color.TRANSPARENT)
        val root = FrameLayout(this)
        val lp = { FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT) }
        root.addView(preview, lp()); root.addView(web, lp())
        setContentView(root)
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    override fun onResume() {
        super.onResume()
        if (::web.isInitialized) web.evaluateJavascript("window.refresh&&refresh()", null)
    }

    override fun onDestroy() { tts?.shutdown(); super.onDestroy(); web.destroy() }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("window.goBack?goBack():false") { r -> if (r != "true") @Suppress("DEPRECATION") super.onBackPressed() }
    }

    private fun emit(o: JSONObject) {
        web.post { web.evaluateJavascript("onNative($o)", null) }
    }

    inner class Bridge {
        @JavascriptInterface fun status(): String = models.status().put("packs", translator.languagesJson()).toString()

        /** Active study language ("zh" or "ja"): picks the text-recognition model and the auto-translate target. */
        @JavascriptInterface fun setLang(lang: String) {
            if (lang == "zh" || lang == "ja") { studyLang = lang; ocr.lang = lang }
        }

        @JavascriptInterface fun download(id: String) {
            if (!id.startsWith("ocr_") && !id.startsWith("data_")) {
                emit(JSONObject().put("type", "progress").put("id", id).put("stage", "Downloading").put("done", 0).put("total", 0))
                runOnUiThread {
                    translator.download(id,
                        { emit(JSONObject().put("type", "done").put("id", id)) },
                        { m -> emit(JSONObject().put("type", "error").put("id", id).put("msg", m)) })
                }
                return
            }
            downloader.execute {
                try {
                    models.download(id) { stage, done, total ->
                        emit(JSONObject().put("type", "progress").put("id", id)
                            .put("stage", stage).put("done", done).put("total", total))
                    }
                    emit(JSONObject().put("type", "done").put("id", id))
                } catch (e: Exception) {
                    emit(JSONObject().put("type", "error").put("id", id).put("msg", e.message ?: e.toString()))
                }
            }
        }

        @JavascriptInterface fun speak(text: String, lang: String) {
            runOnUiThread {
                val engine = tts
                val msg = when {
                    engine == null || !ttsReady -> "Text-to-speech isn't available on this device."
                    else -> {
                        val r = engine.setLanguage(Locale.forLanguageTag(lang))
                        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED)
                            "No voice installed for this language. Add one in Android settings → Text-to-speech."
                        else { engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "u"); null }
                    }
                }
                if (msg != null) emit(JSONObject().put("type", "toast").put("msg", msg))
            }
        }

        @JavascriptInterface fun scan(source: String) {
            runOnUiThread {
                try {
                    pickImage.launch("image/*")
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Couldn't open the camera or gallery.", Toast.LENGTH_LONG).show()
                    emit(JSONObject().put("type", "ocr_cancel"))
                }
            }
        }

        @JavascriptInterface fun camera(on: Boolean) {
            runOnUiThread {
                if (!on) { stopCamera(); return@runOnUiThread }
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
                    startCamera()
                else askCamera.launch(Manifest.permission.CAMERA)
            }
        }
        @JavascriptInterface fun live(on: Boolean) { liveOn = on }
        @JavascriptInterface fun zoom(ratio: Double) {
            runOnUiThread {
                val c = camera ?: return@runOnUiThread
                val zs = c.cameraInfo.zoomState.value ?: return@runOnUiThread
                c.cameraControl.setZoomRatio(ratio.toFloat().coerceIn(zs.minZoomRatio, zs.maxZoomRatio))
            }
        }
        @JavascriptInterface fun capture() { runOnUiThread { snapPreview(); takePhoto() } }

        /** Handwriting: [b64] is a PNG/JPEG of one drawn word (black on white); the reply is a "result" for [reqId]. */
        @JavascriptInterface fun ink(reqId: Int, b64: String) {
            ocrWorker.execute {
                val r = JSONObject().put("type", "result").put("reqId", reqId)
                try {
                    val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: throw IllegalStateException("Could not read the drawing")
                    val cands = ocr.recognizeLineCandidates(bmp)
                    val arr = JSONArray()
                    for (c in cands) arr.put(JSONObject()
                        .put("c", JSONArray(c.chars)).put("p", JSONArray(c.probs.map { it.toDouble() })))
                    r.put("text", cands.joinToString("") { it.chars[0] }).put("chars", arr)
                } catch (e: Throwable) { r.put("error", e.message ?: e.toString()) }
                emit(r)
            }
        }

        @JavascriptInterface fun cancel(id: String) = models.cancel(id)

        @JavascriptInterface fun remove(id: String) {
            if (id.startsWith("ocr_") || id.startsWith("data_")) {
                ocr.reset(); models.remove(id)
                emit(JSONObject().put("type", "removed").put("id", id))
            } else runOnUiThread {
                translator.delete(id) { emit(JSONObject().put("type", "removed").put("id", id)) }
            }
        }

        @JavascriptInterface fun translate(reqId: Int, direction: String, text: String) {
            runOnUiThread {
                translator.translate(direction, text, studyLang) { out, dir, err ->
                    val r = JSONObject().put("type", "result").put("reqId", reqId)
                    if (err != null) r.put("error", err) else r.put("text", out).put("direction", dir)
                    emit(r)
                }
            }
        }
    }
}
