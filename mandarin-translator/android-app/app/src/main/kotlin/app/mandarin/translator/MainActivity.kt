package app.mandarin.translator

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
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
    private lateinit var models: ModelManager
    private lateinit var translator: Translator
    private val worker = Executors.newSingleThreadExecutor()      // translations
    private val downloader = Executors.newCachedThreadPool()      // downloads
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    // --- picture -> text regions (OCR) ---
    private lateinit var ocr: OcrEngine
    private val ocrWorker = Executors.newSingleThreadExecutor()
    private fun capturesDir() = File(cacheDir, "captures").apply { mkdirs() }
    private fun captureFile() = File(capturesDir(), "capture.jpg")
    private fun captureUri(): Uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", captureFile())

    private val takePicture = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) runOcr(captureUri()) else emit(JSONObject().put("type", "ocr_cancel"))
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

    private fun runOcr(uri: Uri) {
        emit(JSONObject().put("type", "ocr_start"))
        ocrWorker.execute {
            try {
                val bmp = loadBitmap(uri)
                File(capturesDir(), "scan.jpg").outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }
                val regions = JSONArray()
                for (r in ocr.recognize(bmp)) {
                    val pad = 3
                    val x = maxOf(0, r.left - pad); val y = maxOf(0, r.top - pad)
                    regions.put(JSONObject()
                        .put("text", r.text).put("lines", r.lines)
                        .put("x", x).put("y", y)
                        .put("w", minOf(bmp.width, r.right + pad) - x)
                        .put("h", minOf(bmp.height, r.bottom + pad) - y))
                }
                emit(JSONObject().put("type", "scan_result")
                    .put("url", "https://appassets.androidplatform.net/captures/scan.jpg?t=${System.currentTimeMillis()}")
                    .put("w", bmp.width).put("h", bmp.height).put("regions", regions))
            } catch (e: Throwable) {
                emit(JSONObject().put("type", "ocr_error").put("msg", e.message ?: e.toString()))
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        models = ModelManager(this)
        translator = Translator(models)
        ocr = OcrEngine(models)
        tts = TextToSpeech(this) { ttsReady = it == TextToSpeech.SUCCESS }

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/captures/", WebViewAssetLoader.InternalStoragePathHandler(this, capturesDir()))
            .build()
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.allowFileAccess = false
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? =
                    loader.shouldInterceptRequest(r.url)
            }
            addJavascriptInterface(Bridge(), "Native")
        }
        setContentView(web)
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
        @JavascriptInterface fun status(): String = models.status().toString()

        @JavascriptInterface fun openStorageSettings() {
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")))
                } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            }
        }

        @JavascriptInterface fun download(id: String) {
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
                    if (source == "camera") { captureFile().delete(); takePicture.launch(captureUri()) }
                    else pickImage.launch("image/*")
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Couldn't open the camera or gallery.", Toast.LENGTH_LONG).show()
                    emit(JSONObject().put("type", "ocr_cancel"))
                }
            }
        }

        @JavascriptInterface fun cancel(id: String) = models.cancel(id)

        @JavascriptInterface fun remove(id: String) {
            translator.unload(id); if (id.startsWith("ocr_")) ocr.reset(); models.remove(id)
            emit(JSONObject().put("type", "removed").put("id", id))
        }

        @JavascriptInterface fun translate(reqId: Int, direction: String, text: String) {
            worker.execute {
                val r = JSONObject().put("type", "result").put("reqId", reqId)
                try { r.put("text", translator.translate(direction, text)) }
                catch (e: Throwable) { r.put("error", e.message ?: e.toString()) }
                emit(r)
            }
        }
    }
}
