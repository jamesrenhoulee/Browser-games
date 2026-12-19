package app.mandarin.translator

/** JNI bindings to CTranslate2 + SentencePiece (see cpp/translator_jni.cpp). */
object Native {
    init { System.loadLibrary("mandarin_native") }

    @JvmStatic external fun load(modelDir: String, spPath: String, threads: Int): Long
    @JvmStatic external fun free(handle: Long)
    @JvmStatic external fun translate(handle: Long, sentences: Array<ByteArray>, beam: Int): Array<ByteArray>
}
