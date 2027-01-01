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

JNI_FN(jbyteArray, backendName)(JNIEnv * env, jobject, jlong handle) {
    return to_bytes(env, engine(handle)->backend_name());
}

JNI_FN(void, cancel)(JNIEnv *, jobject, jlong handle) { engine(handle)->cancel(); }

JNI_FN(void, destroy)(JNIEnv *, jobject, jlong handle) { delete engine(handle); }

// Zwraca [opis, tekst, tonacja, język, "bpm|metrum|seed|sekundy"] albo null po anulowaniu.
JNI_FN(jobjectArray, generate)(JNIEnv * env, jobject, jlong handle, jbyteArray caption, jbyteArray lyrics,
                               jbyteArray language, jbyteArray keyscale, jfloat duration, jint bpm, jlong seed,
                               jboolean simple_mode, jbyteArray out_path, jobject listener) {
    try {
        jclass    cls         = env->GetObjectClass(listener);
        jmethodID on_progress = env->GetMethodID(cls, "onProgress", "(Ljava/lang/String;II)V");
        if (!on_progress) return nullptr;
        JavaVM * vm = nullptr;
        env->GetJavaVM(&vm);

        ace::GenerateParams p;
        p.caption        = to_string(env, caption);
        p.lyrics         = to_string(env, lyrics);
        p.vocal_language = to_string(env, language);
        p.keyscale       = to_string(env, keyscale);
        p.duration       = duration;
        p.bpm            = bpm;
        p.seed           = seed;
        p.simple_mode    = simple_mode;

        ace::ProgressFn fn = [&](const std::string & stage, int step, int total) {
            JNIEnv * e = nullptr;
            // Postęp spoza wątku Javy pomijamy; sam silnik liczy dalej.
            if (vm->GetEnv(reinterpret_cast<void **>(&e), JNI_VERSION_1_6) != JNI_OK) return true;
            jstring name = e->NewStringUTF(stage.c_str());
            e->CallVoidMethod(listener, on_progress, name, step, total);
            e->DeleteLocalRef(name);
            return !e->ExceptionCheck();
        };
        ace::GenerateResult result;
        for (int i = 0; i <= 10; ++i) { fn("lm", i, 10); usleep(1500000); }
        for (int i = 0; i < 48000 * 10 * 2; ++i) result.pcm.push_back(0.3f * std::sin(i / 2 * 0.0576f));
        result.metadata.caption = "Test 🎸"; result.metadata.lyrics = p.lyrics + "\nZażółć gęślą jaźń 🚴";
        result.metadata.bpm = 120; result.metadata.timesignature = 4; result.metadata.seed = 4294967295LL;
        result.metadata.keyscale = "B♭ major"; result.metadata.vocal_language = "pl";
        if (env->ExceptionCheck()) return nullptr;
        if (result.pcm.empty()) return nullptr;

        write_wav16(to_string(env, out_path), result.pcm, result.sample_rate, result.channels);

        const auto & m = result.metadata;
        const double seconds = (double) result.pcm.size() / result.channels / result.sample_rate;
        char numbers[128];
        snprintf(numbers, sizeof(numbers), "%d|%d|%lld|%.0f", m.bpm, m.timesignature, m.seed, seconds);
        const std::string fields[] = { m.caption, m.lyrics, m.keyscale, m.vocal_language, numbers };
        jobjectArray out = env->NewObjectArray(5, env->FindClass("[B"), nullptr);
        for (jsize i = 0; out && i < 5; ++i) {
            jbyteArray b = to_bytes(env, fields[i]);
            env->SetObjectArrayElement(out, i, b);
            env->DeleteLocalRef(b);
        }
        return out;
    } catch (const std::exception & e) {
        fprintf(stderr, "[app] generate: %s\n", e.what());
        throw_java(env, e.what());
    }
    return nullptr;
}
