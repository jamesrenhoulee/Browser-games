package app.mandarin.translator

/** Keeps loaded CTranslate2 engines and splits text into sentences like Argos does. */
class Translator(private val models: ModelManager) {
    private val engines = HashMap<String, Long>()
    private val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
    private val splitter = Regex("(?<=[.!?。！？;；\\n])\\s*")

    @Synchronized
    fun translate(direction: String, text: String): String {
        val id = direction.replace('-', '_')
        val handle = engines.getOrPut(id) {
            val (dir, sp) = models.locate(id) ?: throw IllegalStateException("Language pack not installed")
            Native.load(dir.absolutePath, sp.absolutePath, threads)
        }
        val sentences = text.split(splitter).map { it.trim() }.filter { it.isNotEmpty() }
        if (sentences.isEmpty()) return ""
        val out = Native.translate(handle, sentences.map { it.toByteArray() }.toTypedArray(), 4)
        val parts = out.map { String(it, Charsets.UTF_8).replace('\u2581', ' ').replace(Regex("\\s+"), " ").trim() }
        return parts.joinToString(if (direction.endsWith("zh")) "" else " ")
    }

    @Synchronized
    fun unload(id: String) { engines.remove(id)?.let { Native.free(it) } }
}
