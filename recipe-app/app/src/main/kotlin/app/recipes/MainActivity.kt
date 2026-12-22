package app.recipes

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.provider.AlarmClock
import android.util.AtomicFile
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors

/** A WebView UI (assets/) plus the few things it needs Android for. */
class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var userAgent: String
    private val io = Executors.newFixedThreadPool(3)
    private val images by lazy { File(filesDir, "images").apply { mkdirs() } }
    private val store by lazy { AtomicFile(File(filesDir, "recipes.json")) }

    @Volatile private var shared: String? = null
    private val photoInbox = ConcurrentLinkedQueue<JSONObject>()
    // Saved across activity recreation: Android may kill the app while the camera is open.
    private var photoRecipe: String? = null
    private var cameraFile: String? = null

    private val camera = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val file = cameraFile?.let { File(File(cacheDir, "camera"), it) } ?: return@registerForActivityResult
        if (ok) importPhotos(listOf(Uri.fromFile(file))) { file.delete() } else file.delete()
    }
    private val gallery = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) importPhotos(uris) {}
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        photoRecipe = savedInstanceState?.getString("photoRecipe")
        cameraFile = savedInstanceState?.getString("cameraFile")
        if (savedInstanceState == null) readShare(intent)

        userAgent = WebSettings.getDefaultUserAgent(this)
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/images/", WebViewAssetLoader.InternalStoragePathHandler(this, images))
            .build()

        web = WebView(this)
        web.setBackgroundColor(getColor(R.color.bg))
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            // Only the bundled page may load here (it can call Native); everything else opens in the browser.
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.host == HOST) return false
                if (url.scheme == "http" || url.scheme == "https") {
                    try { startActivity(Intent(Intent.ACTION_VIEW, url)) } catch (_: ActivityNotFoundException) {}
                }
                return true
            }
        }
        web.addJavascriptInterface(Bridge(), "Native")
        setContentView(web)
        web.loadUrl("https://$HOST/assets/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("window.goBack && window.goBack()") { handled ->
                    if (handled != "true") moveTaskToBack(true)
                }
            }
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("photoRecipe", photoRecipe)
        outState.putString("cameraFile", cameraFile)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        readShare(intent)
        js("window.onShared && window.onShared()")
    }

    override fun onDestroy() {
        io.shutdown()
        web.destroy()
        super.onDestroy()
    }

    private fun readShare(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND) shared = intent.getStringExtra(Intent.EXTRA_TEXT)
    }

    private fun js(script: String) = runOnUiThread { if (!isDestroyed) web.evaluateJavascript(script, null) }

    private fun arg(value: String?) = if (value == null) "null" else JSONObject.quote(value)

    private fun importPhotos(uris: List<Uri>, done: () -> Unit) {
        val recipe = photoRecipe ?: return
        io.execute {
            val names = JSONArray()
            var failed = 0
            for (uri in uris) {
                try {
                    names.put(saveJpeg(ImageDecoder.createSource(contentResolver, uri)))
                } catch (_: Exception) {
                    failed++
                }
            }
            done()
            photoInbox.add(JSONObject().put("recipe", recipe).put("names", names).put("failed", failed))
            js("window.onPhotos && window.onPhotos()")
        }
    }

    /** Downscales and recompresses; ImageDecoder also applies the photo's EXIF rotation. */
    private fun saveJpeg(source: ImageDecoder.Source): String {
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > MAX_EDGE) {
                val scale = MAX_EDGE.toFloat() / longest
                decoder.setTargetSize(
                    maxOf(1, (info.size.width * scale).toInt()),
                    maxOf(1, (info.size.height * scale).toInt()),
                )
            }
        }
        val name = "${UUID.randomUUID()}.jpg"
        File(images, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        bitmap.recycle()
        return name
    }

    /** GET over https only, following redirects. Returns the bytes and the Content-Type. */
    private fun download(address: String, limit: Int): Pair<ByteArray, String> {
        var url = URL(address)
        repeat(6) {
            if (url.protocol == "http") url = URL("https", url.host, url.port, url.file)
            require(url.protocol == "https") { "Only web links can be imported" }
            val connection = url.openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 15000
                connection.readTimeout = 20000
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("User-Agent", userAgent)
                connection.setRequestProperty("Accept", "text/html,image/*,*/*;q=0.8")
                connection.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                val code = connection.responseCode
                if (code in 300..399) {
                    url = URL(url, connection.getHeaderField("Location") ?: error("Bad redirect"))
                    return@repeat
                }
                if (code != 200) error("The site refused the request ($code)")
                return connection.inputStream.use { readLimited(it, limit) } to (connection.contentType ?: "")
            } finally {
                connection.disconnect()
            }
        }
        error("Too many redirects")
    }

    private fun readLimited(input: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16384)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return out.toByteArray()
            out.write(buffer, 0, n)
            if (out.size() > limit) error("The page is too large")
        }
    }

    private inner class Bridge {
        /** Returns null only when nothing has been saved yet; a read error throws, so it is never overwritten. */
        @JavascriptInterface
        fun load(): String? =
            if (!store.baseFile.exists() && !File(filesDir, "recipes.json.new").exists()) null
            else String(store.readFully())

        @JavascriptInterface
        fun save(json: String): Boolean = synchronized(store) {
            val stream = try { store.startWrite() } catch (_: Exception) { return false }
            try {
                stream.write(json.toByteArray())
                store.finishWrite(stream)
                true
            } catch (_: Exception) {
                store.failWrite(stream)
                false
            }
        }

        @JavascriptInterface
        fun fetchPage(url: String, id: String) {
            io.execute {
                try {
                    val (bytes, type) = download(url, 8_000_000)
                    val name = Regex("charset=\"?([\\w-]+)", RegexOption.IGNORE_CASE).find(type)?.groupValues?.get(1)
                    val charset = try { Charset.forName(name ?: "UTF-8") } catch (_: Exception) { Charsets.UTF_8 }
                    js("window.onFetched(${arg(id)}, ${arg(String(bytes, charset))}, null)")
                } catch (e: Exception) {
                    js("window.onFetched(${arg(id)}, null, ${arg(e.message ?: "Could not load the page")})")
                }
            }
        }

        @JavascriptInterface
        fun downloadImage(url: String, id: String) {
            io.execute {
                val name = try {
                    val (bytes, _) = download(url, 15_000_000)
                    saveJpeg(ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes)))
                } catch (_: Exception) {
                    null
                }
                js("window.onImage(${arg(id)}, ${arg(name)})")
            }
        }

        @JavascriptInterface
        fun addPhoto(recipeId: String, source: String) {
            runOnUiThread {
                photoRecipe = recipeId
                try {
                    if (source == "camera") {
                        val dir = File(cacheDir, "camera").apply { mkdirs() }
                        val file = File(dir, "${UUID.randomUUID()}.jpg")
                        cameraFile = file.name
                        camera.launch(FileProvider.getUriForFile(this@MainActivity, "$packageName.files", file))
                    } else {
                        gallery.launch("image/*")
                    }
                } catch (_: ActivityNotFoundException) {
                    js("window.toast('No app available for that')")
                }
            }
        }

        /** Photos that finished importing since the last call. */
        @JavascriptInterface
        fun takePhotos(): String {
            val out = JSONArray()
            while (true) out.put(photoInbox.poll() ?: break)
            return out.toString()
        }

        @JavascriptInterface
        fun deleteImage(name: String) {
            if (name.matches(Regex("[\\w-]+\\.jpg"))) File(images, name).delete()
        }

        @JavascriptInterface
        fun takeShared(): String? = shared.also { shared = null }

        @JavascriptInterface
        fun keepScreenOn(on: Boolean) {
            runOnUiThread {
                if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        /** Uses the phone's clock app, so the timer still rings if this app is closed. */
        @JavascriptInterface
        fun startTimer(seconds: Int, label: String): Boolean = try {
            startActivity(
                Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                    .putExtra(AlarmClock.EXTRA_MESSAGE, label)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true),
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    private companion object {
        const val HOST = "appassets.androidplatform.net"
        const val MAX_EDGE = 1600
    }
}
