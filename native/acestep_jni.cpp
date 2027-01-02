// Most JNI między aplikacją a silnikiem ACE-Step (tts_cpp::acestep::Engine).
// Teksty przechodzą jako bajty UTF-8: NewStringUTF nie przyjmuje np. emoji z tekstów LM.

#include <jni.h>

#include <audiogen-cpp/acestep/engine.h>

#include <cerrno>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <memory>
#include <string>
#include <vector>
#include <unistd.h>

#include "wav_writer.h"

namespace ace = tts_cpp::acestep;

namespace {

std::string to_string(JNIEnv * env, jbyteArray a) {
    if (!a) return {};
    std::string s((size_t) env->GetArrayLength(a), '\0');
    env->GetByteArrayRegion(a, 0, (jsize) s.size(), reinterpret_cast<jbyte *>(&s[0]));
    return s;
}

jbyteArray to_bytes(JNIEnv * env, const std::string & s) {
    jbyteArray a = env->NewByteArray((jsize) s.size());
    if (a) env->SetByteArrayRegion(a, 0, (jsize) s.size(), reinterpret_cast<const jbyte *>(s.data()));
    return a;
}

void throw_java(JNIEnv * env, const char * message) {
    if (env->ExceptionCheck()) return;
    jclass c = env->FindClass("java/lang/RuntimeException");
    if (c) env->ThrowNew(c, message);
}

// Przekazuje postęp do Javy; false przerywa pracę silnika.
ace::ProgressFn progress_to_java(JNIEnv * env, jobject listener) {
    jmethodID on_progress = env->GetMethodID(env->GetObjectClass(listener), "onProgress", "(Ljava/lang/String;II)V");
    JavaVM * vm = nullptr;
    env->GetJavaVM(&vm);
    return [=](const std::string & stage, int step, int total) {
        JNIEnv * e = nullptr;
        // Postęp spoza wątku Javy pomijamy; sam silnik liczy dalej.
        if (vm->GetEnv(reinterpret_cast<void **>(&e), JNI_VERSION_1_6) != JNI_OK) return true;
        jstring name = e->NewStringUTF(stage.c_str());
        e->CallVoidMethod(listener, on_progress, name, step, total);
        e->DeleteLocalRef(name);
        return !e->ExceptionCheck();
    };
}

jobjectArray to_array(JNIEnv * env, const std::vector<std::string> & fields) {
    jobjectArray out = env->NewObjectArray((jsize) fields.size(), env->FindClass("[B"), nullptr);
    for (size_t i = 0; out && i < fields.size(); ++i) {
        jbyteArray b = to_bytes(env, fields[i]);
        env->SetObjectArrayElement(out, (jsize) i, b);
        env->DeleteLocalRef(b);
    }
    return out;
}

ace::Engine * engine(jlong handle) { return reinterpret_cast<ace::Engine *>(handle); }

}  // namespace

#define JNI_FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_pl_malcerz_acestep_engine_NativeEngine_##name

// Silnik i ggml piszą na stderr. Plik przeżywa abort() procesu, więc po awarii NPU jest co czytać.
JNI_FN(void, redirectLogs)(JNIEnv * env, jobject, jbyteArray path) {
    const int fd = open(to_string(env, path).c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_APPEND, 0600);
    if (fd < 0) return;
    dup2(fd, STDERR_FILENO);
    dup2(fd, STDOUT_FILENO);
    close(fd);
    setvbuf(stderr, nullptr, _IOLBF, 4096);
    setvbuf(stdout, nullptr, _IOLBF, 4096);
}

JNI_FN(jlong, create)(JNIEnv * env, jobject, jbyteArray text_enc, jbyteArray lm, jbyteArray dit, jbyteArray vae,
                      jbyteArray backends_dir, jbyteArray backend, jint threads) {
    try {
        ace::EngineOptions o;
        o.text_enc_model_path = to_string(env, text_enc);
        o.lm_model_path       = to_string(env, lm);
        o.dit_model_path      = to_string(env, dit);
        o.vae_model_path      = to_string(env, vae);
        o.backends_dir        = to_string(env, backends_dir);
        o.backend             = to_string(env, backend);
        o.n_threads           = threads;
        o.verbose             = true;
        return reinterpret_cast<jlong>(ace::Engine::create(o).release());
    } catch (const std::exception & e) {
        fprintf(stderr, "[app] create: %s\n", e.what());
        throw_java(env, e.what());
    }
    return 0;
}

// handle = 0 znaczy, że silnika nie ma (create się nie udało); nie dereferencjonujemy pustego uchwytu.
JNI_FN(jbyteArray, backendName)(JNIEnv * env, jobject, jlong handle) {
    if (!handle) return to_bytes(env, "");
    return to_bytes(env, engine(handle)->backend_name());
}

JNI_FN(void, cancel)(JNIEnv *, jobject, jlong handle) {
    if (handle) engine(handle)->cancel();
}

// Silnika nie niszczymy: żyje do końca procesu, a pamięć i sesję NPU zwalnia wtedy jądro.

// Sam tekst, bez dźwięku. from_query: z krótkiego opisu powstaje cała piosenka; inaczej LM rozszerza opis i tekst.
// Zwraca [opis, tekst, tonacja, język, "bpm|metrum"] albo null po anulowaniu lub przy braku wyniku;
// wywołujący rozróżnia to własną flagą anulowania.
JNI_FN(jobjectArray, compose)(JNIEnv * env, jobject, jlong handle, jbyteArray caption, jbyteArray lyrics,
                              jbyteArray language, jbyteArray keyscale, jbyteArray timesignature, jfloat duration,
                              jint bpm, jlong seed, jfloat temperature, jfloat top_p, jint top_k, jboolean from_query,
                              jobject listener) {
    try {
        ace::GenerateParams p;
        p.caption        = to_string(env, caption);
        p.lyrics         = to_string(env, lyrics);
        p.vocal_language = to_string(env, language);
        p.keyscale       = to_string(env, keyscale);
        p.timesignature  = to_string(env, timesignature);
        p.duration       = duration;
        p.bpm            = bpm;
        p.seed           = seed;
        p.lm_temperature = temperature;
        p.lm_top_p       = top_p;
        p.lm_top_k       = top_k;
        p.simple_mode    = from_query;
        const auto r = engine(handle)->compose(p, progress_to_java(env, listener));
        if (env->ExceptionCheck() || r.cancelled) return nullptr;
        return to_array(env, { r.caption, r.lyrics, r.keyscale, r.vocal_language,
                               std::to_string(r.bpm) + "|" + r.timesignature });
    } catch (const std::exception & e) {
        fprintf(stderr, "[app] compose: %s\n", e.what());
        throw_java(env, e.what());
    }
    return nullptr;
}

// Opis trafia do modelu dokładnie tak, jak go wpisano; LM dobiera tylko brakujące tempo, tonację, metrum i język.
// Zwraca [opis, tekst, tonacja, język, "bpm|metrum|seed|sekundy", kody po przecinku] albo null po anulowaniu
// lub przy pustym wyniku (pusty PCM); wywołujący rozróżnia to własną flagą anulowania.
JNI_FN(jobjectArray, generate)(JNIEnv * env, jobject, jlong handle, jbyteArray caption, jbyteArray lyrics,
                               jbyteArray language, jbyteArray keyscale, jbyteArray timesignature, jintArray codes,
                               jfloat duration, jint bpm, jlong seed, jint steps, jfloat temperature, jfloat top_p,
                               jint top_k, jfloat cfg_scale, jbyteArray out_path, jobject listener) {
    try {
        ace::GenerateParams p;
        p.caption         = to_string(env, caption);
        p.lyrics          = to_string(env, lyrics);
        p.vocal_language  = to_string(env, language);
        p.keyscale        = to_string(env, keyscale);
        p.timesignature   = to_string(env, timesignature);
        p.duration        = duration;
        p.bpm             = bpm;
        p.seed            = seed;
        p.inference_steps = steps;
        p.lm_temperature  = temperature;
        p.lm_top_p        = top_p;
        p.lm_top_k        = top_k;
        p.lm_cfg_scale    = cfg_scale;
        p.cot_caption     = false;
        p.detect_language = true;
        p.audio_codes.resize((size_t) env->GetArrayLength(codes));
        static_assert(sizeof(jint) == sizeof(int), "jint");
        env->GetIntArrayRegion(codes, 0, (jsize) p.audio_codes.size(), p.audio_codes.data());

        const auto result = engine(handle)->generate(p, progress_to_java(env, listener));
        if (env->ExceptionCheck()) return nullptr;
        if (result.pcm.empty()) return nullptr;

        write_wav16(to_string(env, out_path), result.pcm, result.sample_rate, result.channels);

        const auto & m = result.metadata;
        const double seconds = (double) result.pcm.size() / result.channels / result.sample_rate;
        char numbers[128];
        snprintf(numbers, sizeof(numbers), "%d|%d|%lld|%.0f", m.bpm, m.timesignature, m.seed, seconds);
        std::string used;
        for (const int c : m.audio_codes) used += (used.empty() ? "" : ",") + std::to_string(c);
        return to_array(env, { m.caption, m.lyrics, m.keyscale, m.vocal_language, numbers, used });
    } catch (const std::exception & e) {
        fprintf(stderr, "[app] generate: %s\n", e.what());
        throw_java(env, e.what());
    }
    return nullptr;
}
