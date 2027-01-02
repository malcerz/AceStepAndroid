// Atrapa silnika do testów na emulatorze: te same funkcje JNI i zgłoszenia postępu, bez modeli.
// Zachowanie wybiera opis: HANG (wisi i ignoruje przerwanie), HANG_MAIN (wisi też samo cancel()),
// CRASH (abort w trakcie); każdy inny generuje krótki ton.

#include <jni.h>

#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <fcntl.h>
#include <string>
#include <thread>
#include <unistd.h>
#include <vector>

#include "../wav_writer.h"

static std::atomic<bool> g_cancel{ false };
static std::atomic<bool> g_block_cancel{ false };

static std::string str(JNIEnv * env, jbyteArray a) {
    std::string s((size_t) env->GetArrayLength(a), '\0');
    env->GetByteArrayRegion(a, 0, (jsize) s.size(), reinterpret_cast<jbyte *>(&s[0]));
    return s;
}
static jbyteArray bytes(JNIEnv * env, const std::string & s) {
    jbyteArray a = env->NewByteArray((jsize) s.size());
    env->SetByteArrayRegion(a, 0, (jsize) s.size(), reinterpret_cast<const jbyte *>(s.data()));
    return a;
}
static void nap(int ms) { std::this_thread::sleep_for(std::chrono::milliseconds(ms)); }
[[noreturn]] static void hang() {
    for (;;) nap(1000);
}

#define JNI_FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_pl_malcerz_acestep_engine_NativeEngine_##name

JNI_FN(void, redirectLogs)(JNIEnv * env, jobject, jbyteArray path) {
    const int fd = open(str(env, path).c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_APPEND, 0600);
    if (fd >= 0) { dup2(fd, 2); close(fd); }
}
JNI_FN(jlong, create)(JNIEnv *, jobject, jbyteArray, jbyteArray, jbyteArray, jbyteArray, jbyteArray, jbyteArray, jint) {
    nap(300);
    return 1;
}
JNI_FN(jbyteArray, backendName)(JNIEnv * env, jobject, jlong) { return bytes(env, "STUB"); }
JNI_FN(void, cancel)(JNIEnv *, jobject, jlong) {
    if (g_block_cancel) hang();
    g_cancel = true;
}

JNI_FN(jobjectArray, generate)(JNIEnv * env, jobject, jlong, jbyteArray caption, jbyteArray, jbyteArray, jbyteArray,
                               jbyteArray, jintArray, jfloat duration, jint, jlong, jint, jfloat, jfloat, jint, jfloat,
                               jbyteArray out_path, jobject listener) {
    const std::string mode = str(env, caption);
    g_cancel = false;
    jmethodID on = env->GetMethodID(env->GetObjectClass(listener), "onProgress", "(Ljava/lang/String;II)V");
    auto report = [&](const char * stage, int step, int total) {
        jstring s = env->NewStringUTF(stage);
        env->CallVoidMethod(listener, on, s, step, total);
        env->DeleteLocalRef(s);
        return !g_cancel;
    };
    report("lm", 0, 1);
    nap(300);
    const int codes = (int) duration * 5;
    for (int i = 0; i < 80; i += 8, nap(40)) if (!report("lm", i + 1, -1)) return nullptr;
    for (int i = 0; i < codes; i += 8, nap(40)) {
        if (i > codes / 2) {
            if (mode == "HANG") hang();
            if (mode == "HANG_MAIN") { g_block_cancel = true; hang(); }
            if (mode == "CRASH") abort();
        }
        if (!report("lm", i + 1, codes + 100)) return nullptr;
    }
    report("lm", 1, 1);
    nap(200);
    for (int i = 0; i < 8; i++, nap(100)) if (!report("dit", i, 8)) return nullptr;
    report("dit", 8, 8);
    report("vae", 0, 1);
    for (int i = 1; i <= 10; i++, nap(50)) if (!report("vae", i, 10)) return nullptr;
    report("vae", 1, 1);
    std::vector<float> pcm(48000 * 2);
    for (size_t i = 0; i < pcm.size(); i++) pcm[i] = 0.2f * std::sin((float) (i / 2) * 0.0576f);
    write_wav16(str(env, out_path), pcm, 48000, 2);
    jobjectArray out = env->NewObjectArray(6, env->FindClass("[B"), nullptr);
    const std::string fields[] = { mode, "[Verse]\ntest", "C major", "pl", "120|4|7|1", "1,2,3" };
    for (int i = 0; i < 6; i++) env->SetObjectArrayElement(out, i, bytes(env, fields[i]));
    return out;
}
