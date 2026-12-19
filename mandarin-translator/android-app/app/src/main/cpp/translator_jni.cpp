// JNI bridge: SentencePiece tokenisation + CTranslate2 decoding (same pipeline Argos Translate uses).
#include <jni.h>

#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

#include <ctranslate2/translator.h>
#include <sentencepiece_processor.h>

namespace {

struct Engine {
  std::unique_ptr<ctranslate2::Translator> translator;
  sentencepiece::SentencePieceProcessor sp;
};

void throw_java(JNIEnv* env, const std::string& msg) {
  jclass cls = env->FindClass("java/lang/RuntimeException");
  env->ThrowNew(cls, msg.c_str());
}

std::string to_string(JNIEnv* env, jbyteArray arr) {
  const jsize n = env->GetArrayLength(arr);
  std::string s(static_cast<size_t>(n), '\0');
  if (n > 0) env->GetByteArrayRegion(arr, 0, n, reinterpret_cast<jbyte*>(&s[0]));
  return s;
}

jbyteArray to_bytes(JNIEnv* env, const std::string& s) {
  jbyteArray arr = env->NewByteArray(static_cast<jsize>(s.size()));
  if (!s.empty())
    env->SetByteArrayRegion(arr, 0, static_cast<jsize>(s.size()),
                            reinterpret_cast<const jbyte*>(s.data()));
  return arr;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_app_mandarin_translator_Native_load(
    JNIEnv* env, jclass, jstring modelDir, jstring spPath, jint threads) {
  try {
    auto engine = std::make_unique<Engine>();
    const char* sp = env->GetStringUTFChars(spPath, nullptr);
    const auto status = engine->sp.Load(sp);
    env->ReleaseStringUTFChars(spPath, sp);
    if (!status.ok()) throw std::runtime_error("sentencepiece: " + status.ToString());

    const char* dir = env->GetStringUTFChars(modelDir, nullptr);
    std::string model_dir(dir);
    env->ReleaseStringUTFChars(modelDir, dir);

    ctranslate2::ReplicaPoolConfig cfg;
    cfg.num_threads_per_replica = static_cast<size_t>(threads > 0 ? threads : 2);
    engine->translator = std::make_unique<ctranslate2::Translator>(
        model_dir, ctranslate2::Device::CPU, ctranslate2::ComputeType::DEFAULT,
        std::vector<int>{0}, /*tensor_parallel=*/false, cfg);
    return reinterpret_cast<jlong>(engine.release());
  } catch (const std::exception& e) {
    throw_java(env, e.what());
    return 0;
  }
}

JNIEXPORT void JNICALL Java_app_mandarin_translator_Native_free(JNIEnv*, jclass, jlong h) {
  delete reinterpret_cast<Engine*>(h);
}

// sentences: byte[][] of UTF-8 -> byte[][] of UTF-8 (same length)
JNIEXPORT jobjectArray JNICALL Java_app_mandarin_translator_Native_translate(
    JNIEnv* env, jclass, jlong h, jobjectArray sentences, jint beam) {
  try {
    auto* engine = reinterpret_cast<Engine*>(h);
    const jsize n = env->GetArrayLength(sentences);

    std::vector<std::vector<std::string>> batch;
    std::vector<jsize> index;  // batch position -> sentence position
    for (jsize i = 0; i < n; ++i) {
      auto* arr = static_cast<jbyteArray>(env->GetObjectArrayElement(sentences, i));
      const std::string text = to_string(env, arr);
      env->DeleteLocalRef(arr);
      std::vector<std::string> pieces;
      const auto st = engine->sp.Encode(text, &pieces);
      if (!st.ok()) throw std::runtime_error("sentencepiece: " + st.ToString());
      if (pieces.empty()) continue;
      batch.push_back(std::move(pieces));
      index.push_back(i);
    }

    std::vector<std::string> decoded(static_cast<size_t>(n));
    if (!batch.empty()) {
      ctranslate2::TranslationOptions opts;
      opts.beam_size = static_cast<size_t>(beam > 0 ? beam : 4);
      opts.length_penalty = 0.2f;  // same as Argos Translate
      opts.num_hypotheses = 1;
      opts.max_decoding_length = 256;
      const auto results = engine->translator->translate_batch(batch, opts, /*max_batch_size=*/32);
      for (size_t b = 0; b < results.size(); ++b) {
        std::string out;
        const auto st = engine->sp.Decode(results[b].output(), &out);
        if (!st.ok()) throw std::runtime_error("sentencepiece: " + st.ToString());
        decoded[static_cast<size_t>(index[b])] = std::move(out);
      }
    }

    jclass bytesCls = env->FindClass("[B");
    jobjectArray ret = env->NewObjectArray(n, bytesCls, nullptr);
    for (jsize i = 0; i < n; ++i) {
      jbyteArray arr = to_bytes(env, decoded[static_cast<size_t>(i)]);
      env->SetObjectArrayElement(ret, i, arr);
      env->DeleteLocalRef(arr);
    }
    return ret;
  } catch (const std::exception& e) {
    throw_java(env, e.what());
    return nullptr;
  }
}

}  // extern "C"
