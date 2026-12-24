package app.mandarin.translator

import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * On-device translation with Google ML Kit. Each language is its own downloadable model, managed by
 * Google Play Services. Translating needs no network once the languages involved are downloaded.
 */
class Translator {
    private val mgr = RemoteModelManager.getInstance()
    @Volatile private var downloaded: Set<String> = emptySet()
    private val clients = ConcurrentHashMap<String, com.google.mlkit.nl.translate.Translator>()
    private val langId by lazy {
        LanguageIdentification.getClient(LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.4f).build())
    }
    private val splitter = Regex("(?<=[.!?。！？;；\\n])\\s*")
    private val han = Regex("[\\u3400-\\u4dbf\\u4e00-\\u9fff]")
    private val kana = Regex("[\\u3040-\\u30ff]")

    private fun name(code: String): String = when (code) {
        "zh" -> "Chinese (中文)"
        "ja" -> "Japanese (日本語)"
        else -> Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH).ifBlank { code }
    }

    /** Re-reads which language models are on the device. */
    fun refresh(done: () -> Unit) {
        mgr.getDownloadedModels(TranslateRemoteModel::class.java)
            .addOnSuccessListener { set -> downloaded = set.map { it.language }.toSet(); done() }
            .addOnFailureListener { done() }
    }

    /** One entry per language ML Kit can translate: English and Chinese first, then A–Z. */
    fun languagesJson(): JSONArray {
        val all = TranslateLanguage.getAllLanguages()
        val sorted = all.sortedWith(compareBy({ if (it == "en") 0 else if (it == "zh") 1 else if (it == "ja") 2 else 3 }, { name(it) }))
        val arr = JSONArray()
        for (c in sorted) arr.put(JSONObject().put("id", c).put("label", name(c)).put("installed", c in downloaded).put("lang", true))
        return arr
    }

    fun download(code: String, ok: () -> Unit, fail: (String) -> Unit) {
        mgr.download(TranslateRemoteModel.Builder(code).build(), DownloadConditions.Builder().build())
            .addOnSuccessListener { refresh(ok) }
            .addOnFailureListener { fail(it.message ?: "Download failed") }
    }

    fun delete(code: String, done: () -> Unit) {
        clients.keys.filter { it.split("-").contains(code) }.forEach { clients.remove(it)?.close() }
        mgr.deleteDownloadedModel(TranslateRemoteModel.Builder(code).build())
            .addOnCompleteListener { refresh(done) }
    }

    private fun client(src: String, tgt: String) = clients.getOrPut("$src-$tgt") {
        Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(tgt).build())
    }

    /**
     * [direction] is "auto" or "<src>-<tgt>" in ML Kit language codes. For "auto", [pref] is the study language ("zh" or "ja"):
     * English goes to it, it goes to English, and Chinese/Japanese that isn't the study language goes to English.
     */
    fun translate(direction: String, text: String, pref: String, cb: (text: String?, direction: String?, error: String?) -> Unit) {
        if (text.isBlank()) { cb("", direction, null); return }
        if (direction != "auto") {
            val (s, t) = direction.split("-", limit = 2)
            run(s, t, text, cb); return
        }
        langId.identifyLanguage(text.take(400)).addOnCompleteListener { task: Task<String> ->
            var src = TranslateLanguage.fromLanguageTag(((if (task.isSuccessful) task.result else "und") ?: "und").substringBefore('-'))
            val hasKana = kana.containsMatchIn(text)
            if (src == null) src = when { hasKana -> "ja"; han.containsMatchIn(text) -> if (pref == "ja") "ja" else "zh"; else -> "en" }
            // kanji-only text is ambiguous between Chinese and Japanese: follow the study language when both are downloaded
            if (!hasKana && (src == "zh" || src == "ja") && src != pref && pref in downloaded) src = pref
            if (src !in downloaded) { cb(null, null, "Download ${name(src)} in Languages first."); return@addOnCompleteListener }
            val wanted = when {
                src == pref -> "en"
                src == "en" -> pref
                src == "zh" || src == "ja" -> "en"
                else -> pref
            }
            val tgt = when {
                wanted in downloaded -> wanted
                else -> downloaded.firstOrNull { it != src } ?: wanted
            }
            if (tgt !in downloaded || tgt == src) { cb(null, null, "Download ${name(wanted)} in Languages first."); return@addOnCompleteListener }
            run(src, tgt, text, cb)
        }
    }

    private fun run(src: String, tgt: String, text: String, cb: (String?, String?, String?) -> Unit) {
        val missing = listOf(src, tgt).firstOrNull { it !in downloaded }
        if (missing != null) { cb(null, null, "Download ${name(missing)} in Languages first."); return }
        val sentences = text.split(splitter).map { it.trim() }.filter { it.isNotEmpty() }
        val out = ArrayList<String>()
        val c = client(src, tgt)
        fun next(i: Int) {
            if (i >= sentences.size) { cb(out.joinToString(if (tgt == "zh" || tgt == "ja") "" else " "), "$src-$tgt", null); return }
            c.translate(sentences[i])
                .addOnSuccessListener { out.add(it.trim()); next(i + 1) }
                .addOnFailureListener { cb(null, null, it.message ?: "Translation failed") }
        }
        next(0)
    }
}
