// Atrapa asystenta do testów na emulatorze: te same funkcje JNI co
// native/assistant_jni.cpp, bez modelu i NPU. Zachowanie wybiera prompt, tak jak
// w atrapie silnika: HANG (wisi, ignoruje cancel), CRASH (abort w trakcie),
// EMPTY (null bez anulowania); każdy inny prompt streamuje atrapę odpowiedzi.
// Budowanie jak atrapy silnika, np.:
//   clang++ --target=x86_64-linux-android31 -std=c++17 -O1 -Wall -shared -fPIC
//     -static-libstdc++ native/stub/assistant_stub_jni.cpp
//     -o app/src/debug/jniLibs/x86_64/libassistant_jni.so

#include <jni.h>

#include <atomic>
#include <chrono>
#include <cstdlib>
#include <string>
#include <thread>
#include <vector>

#include "../assistant/assistant_stats.h"

namespace {

struct Stub {
    std::atomic<bool> cancel{ false };
    assistant::Stats stats;
};

std::string str(JNIEnv * env, jbyteArray a) {
    if (!a) return {};
    std::string s((size_t) env->GetArrayLength(a), '\0');
    env->GetByteArrayRegion(a, 0, (jsize) s.size(), reinterpret_cast<jbyte *>(&s[0]));
    return s;
}
jbyteArray bytes(JNIEnv * env, const std::string & s) {
    jbyteArray a = env->NewByteArray((jsize) s.size());
    if (a) env->SetByteArrayRegion(a, 0, (jsize) s.size(), reinterpret_cast<const jbyte *>(s.data()));
    return a;
}
void nap(int ms) { std::this_thread::sleep_for(std::chrono::milliseconds(ms)); }
[[noreturn]] void hang() {
    for (;;) nap(1000);
}
Stub * stub(jlong handle) { return reinterpret_cast<Stub *>(handle); }

}  // namespace

#define JNI_FN(ret, name) \
    extern "C" JNIEXPORT ret JNICALL Java_pl_malcerz_acestep_assistant_NativeAssistant_##name

JNI_FN(jlong, load)(JNIEnv * env, jobject, jbyteArray, jbyteArray, jbyteArray, jbyteArray devices,
                    jint, jint) {
    auto * s = new Stub();
    const std::string d = str(env, devices);
    s->stats.devices = d.empty() ? "HTP0:0,HTP0:1" : d;
    s->stats.load_ms = 300;
    nap(300);
    return reinterpret_cast<jlong>(s);
}

JNI_FN(jbyteArray, backendInfo)(JNIEnv * env, jobject, jlong handle) {
    if (!handle) return bytes(env, "");
    return bytes(env, "devices=" + stub(handle)->stats.devices +
                          "\nmodel=STUB\nlayers=0\nctx=4096\nloadMs=300.0\navailableDevices=CPU\n");
}

JNI_FN(jobjectArray, generate)(JNIEnv * env, jobject, jlong handle, jbyteArray prompt_arg, jint,
                               jfloat, jfloat, jint, jlong, jobject listener) {
    if (!handle) return nullptr;
    Stub * s = stub(handle);
    s->cancel = false;
    const std::string mode = str(env, prompt_arg);
    nap(300);  // atrapa prefillu
    if (mode == "EMPTY") return nullptr;
    if (mode == "HANG") hang();
    if (mode == "CRASH") abort();

    jmethodID on_token = nullptr;
    if (listener) {
        on_token = env->GetMethodID(env->GetObjectClass(listener), "onToken", "([B)Z");
    }
    const std::vector<std::string> pieces = { "Atrapa ", "odpowiedzi ", "asystenta", "." };
    std::string text;
    long generated = 0;
    for (const std::string & piece : pieces) {
        if (s->cancel) break;
        nap(50);
        text += piece;
        ++generated;
        if (listener && on_token) {
            jbyteArray b = bytes(env, piece);
            const jboolean keep = env->CallBooleanMethod(listener, on_token, b);
            env->DeleteLocalRef(b);
            if (env->ExceptionCheck()) return nullptr;
            if (!keep) s->cancel = true;
        }
    }
    s->stats.ttft_ms = 300;
    s->stats.prefill_tok_s = 100;
    s->stats.decode_tok_s = 20;
    s->stats.total_ms = 300 + generated * 50;
    s->stats.prompt_tokens = (long) mode.size();
    s->stats.generated_tokens = generated;
    s->stats.cancelled = s->cancel.load();
    if (s->cancel) return nullptr;

    jobjectArray out = env->NewObjectArray(2, env->FindClass("[B"), nullptr);
    if (!out) return nullptr;
    jbyteArray text_bytes = bytes(env, text);
    jbyteArray stats_bytes = bytes(env, assistant::format_stats(s->stats));
    env->SetObjectArrayElement(out, 0, text_bytes);
    env->SetObjectArrayElement(out, 1, stats_bytes);
    env->DeleteLocalRef(text_bytes);
    env->DeleteLocalRef(stats_bytes);
    return out;
}

JNI_FN(void, cancel)(JNIEnv *, jobject, jlong handle) {
    if (handle) stub(handle)->cancel = true;
}

JNI_FN(jbyteArray, stats)(JNIEnv * env, jobject, jlong handle) {
    if (!handle) return bytes(env, "");
    return bytes(env, assistant::format_stats(stub(handle)->stats));
}

JNI_FN(void, release)(JNIEnv *, jobject, jlong handle) {
    if (handle) delete stub(handle);
}
