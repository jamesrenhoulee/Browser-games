package app.mandarin.translator

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.io.File
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebViewAssetLoader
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

    // --- picture -> text (OCR) ---
    private val recognizer by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    private fun captureFile() = File(File(cacheDir, "captures").apply { mkdirs() }, "capture.jpg")
    private fun captureUri(): Uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", captureFile())

    private val takePicture = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) runOcr(captureUri()) else emit(JSONObject().put("type", "ocr_cancel"))
    }
    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) runOcr(uri) else emit(JSONObject().put("type", "ocr_cancel"))
    }

    private fun isCjk(c: Char) = c in '\u3000'..'\u303f' || c in '\u3400'..'\u9fff' || c in '\uff00'..'\uffef'

    /** Lines in a block are one paragraph: join with a space for Latin text, with nothing for Chinese. */
    private fun blockText(b: Text.TextBlock): String {
        val sb = StringBuilder()
        for (l in b.lines.map { it.text.trim() }.filter { it.isNotEmpty() }) {
            if (sb.isNotEmpty()) sb.append(if (isCjk(sb.last()) || isCjk(l.first())) "" else " ")
            sb.append(l)
        }
        return sb.toString()
    }

    private fun runOcr(uri: Uri) {
        emit(JSONObject().put("type", "ocr_start"))
        try {
            recognizer.process(InputImage.fromFilePath(this, uri))
                .addOnSuccessListener { r ->
                    val text = r.textBlocks.map { blockText(it) }.filter { it.isNotEmpty() }.joinToString("\n")
                    emit(JSONObject().put("type", "ocr").put("text", text))
                }
                .addOnFailureListener { e ->
                    emit(JSONObject().put("type", "ocr").put("text", "").put("error", e.message ?: e.toString()))
                }
        } catch (e: Exception) {
            emit(JSONObject().put("type", "ocr").put("text", "").put("error", e.message ?: e.toString()))
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        models = ModelManager(this)
        translator = Translator(models)
        tts = TextToSpeech(this) { ttsReady = it == TextToSpeech.SUCCESS }

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this)).build()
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
            translator.unload(id); models.remove(id)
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
