// Most JNI między aplikacją a asystentem (upstream llama.cpp, backend ggml-hexagon).
// Teksty przechodzą jako bajty UTF-8, tak jak w acestep_jni.cpp: kawałek tokenu
// ze streamingu może dzielić znak UTF-8, więc Kotlin składa bajty, nie napisy.
//
// Kontrakt dla pakietu Kotlin (pl.malcerz.acestep.assistant.NativeAssistant):
//
//   object NativeAssistant {
//       interface Listener {
//           /** Kawałek wygenerowanego tekstu (UTF-8, może dzielić znak). false = przerwij. */
//           fun onToken(piece: ByteArray): Boolean
//       }
//       init { System.loadLibrary("assistant_jni") }
//
//       /** devices: "HTP0:0,HTP0:1" (domyślnie, gdy puste), "HTP0:0" albo "CPU".
//           backendsDir: applicationInfo.nativeLibraryDir (tam leży skel DSP).
//           logPath: plik logu asystenta (dopisywany). nCtx <= 0 znaczy 4096,
//           nThreads <= 0 znaczy 4. Zwraca handle != 0 albo rzuca RuntimeException. */
//       external fun load(modelPath: ByteArray, backendsDir: ByteArray, logPath: ByteArray,
//                         devices: ByteArray, nCtx: Int, nThreads: Int): Long
//       /** Linie klucz=wartość: devices, model, layers, ctx, loadMs, availableDevices. */
//       external fun backendInfo(handle: Long): ByteArray
//       /** prompt: gotowy tekst z szablonem czatu (tokeny specjalne są rozpoznawane).
//           grammar: gramatyka GBNF (root "root") wymuszająca kształt odpowiedzi,
//           np. JSON projektu; pusta = brak ograniczeń. Jest pierwszym samplerem
//           w łańcuchu, więc działa też przy greedy (temperature <= 0).
//           Zwraca [tekst, statystyki klucz=wartość] albo null po anulowaniu;
//           statystyki po anulowaniu czyta się przez stats().
//           Błąd (też wadliwa gramatyka) = RuntimeException. */
//       external fun generate(handle: Long, prompt: ByteArray, grammar: ByteArray,
//                             maxTokens: Int, temperature: Float, topP: Float, topK: Int,
//                             seed: Long, listener: Listener): Array<ByteArray>?
//       external fun cancel(handle: Long)
//       /** Statystyki ostatniego generate (przed pierwszym: samo load). */
//       external fun stats(handle: Long): ByteArray
//       /** Zwalnia model i sesje NPU. Nie wołać w trakcie generate. */
//       external fun release(handle: Long)
//   }
//
// Uwagi: lista urządzeń HTP jest ustalana przy pierwszym load w procesie
// (GGML_HEXAGON_DEVICES czyta rejestr backendów ggml); zmiana urządzeń wymaga
// nowego procesu, tak jak zmiana modelu silnika ACE-Step. Błędy llama.cpp, które
// kończą się abort() w ggml (np. martwy DSP), nie zamienią się w wyjątek Javy,
// więc asystent powinien działać w osobnym procesie, jak silnik.

#include <jni.h>

#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <stdexcept>
#include <string>
#include <vector>

#include "assistant/assistant_stats.h"
#include "ggml-backend.h"
#include "llama.h"

namespace {

using Clock = std::chrono::steady_clock;

double ms_since(Clock::time_point t0) {
    return std::chrono::duration<double, std::milli>(Clock::now() - t0).count();
}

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

void throw_java(JNIEnv * env, const std::string & message) {
    if (env->ExceptionCheck()) return;
    jclass c = env->FindClass("java/lang/RuntimeException");
    if (c) env->ThrowNew(c, message.c_str());
}

// Log ggml/llama do pliku asystenta; liczymy przy okazji wzmianki o CPU,
// żeby było widać fallbacki operacji z NPU na CPU (patrz assistant_stats.h).
std::mutex g_log_mutex;
FILE * g_log_file = nullptr;
assistant::CpuLogCounter g_cpu_counter;

void log_callback(ggml_log_level, const char * text, void *) {
    std::lock_guard<std::mutex> lock(g_log_mutex);
    g_cpu_counter.feed(text);
    if (g_log_file) {
        std::fputs(text, g_log_file);
        std::fflush(g_log_file);
    } else {
        std::fputs(text, stderr);
    }
}

void open_log(const std::string & path) {
    std::lock_guard<std::mutex> lock(g_log_mutex);
    if (g_log_file) std::fclose(g_log_file);
    g_log_file = path.empty() ? nullptr : std::fopen(path.c_str(), "a");
    if (g_log_file) std::setvbuf(g_log_file, nullptr, _IOLBF, 4096);
}

struct Assistant {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    std::string devices;
    int n_ctx = 0;
    assistant::Stats stats;
    std::atomic<bool> cancel{ false };
    std::atomic<bool> busy{ false };
    ~Assistant() {
        if (ctx) llama_free(ctx);
        if (model) llama_model_free(model);
    }
};

Assistant * from_handle(jlong handle) { return reinterpret_cast<Assistant *>(handle); }

std::vector<std::string> split_devices(const std::string & devices) {
    std::vector<std::string> out;
    size_t pos = 0;
    while (pos <= devices.size()) {
        const size_t comma = devices.find(',', pos);
        std::string item = devices.substr(pos, comma == std::string::npos ? comma : comma - pos);
        const size_t b = item.find_first_not_of(" \t");
        const size_t e = item.find_last_not_of(" \t");
        if (b != std::string::npos) out.push_back(item.substr(b, e - b + 1));
        if (comma == std::string::npos) break;
        pos = comma + 1;
    }
    return out;
}

std::string available_devices() {
    std::string out;
    for (size_t i = 0; i < ggml_backend_dev_count(); ++i) {
        if (!out.empty()) out += ",";
        out += ggml_backend_dev_name(ggml_backend_dev_get(i));
    }
    return out;
}

void refresh_cpu_stats(Assistant * a) {
    std::lock_guard<std::mutex> lock(g_log_mutex);
    g_cpu_counter.flush();
    a->stats.cpu_log_mentions = g_cpu_counter.mentions();
    a->stats.cpu_fallback_mentions = g_cpu_counter.fallback_mentions();
}

}  // namespace

#define JNI_FN(ret, name) \
    extern "C" JNIEXPORT ret JNICALL Java_pl_malcerz_acestep_assistant_NativeAssistant_##name

JNI_FN(jlong, load)(JNIEnv * env, jobject, jbyteArray model_path, jbyteArray backends_dir,
                    jbyteArray log_path, jbyteArray devices_arg, jint n_ctx_arg, jint n_threads_arg) {
    try {
        const auto t0 = Clock::now();
        const std::string path = to_string(env, model_path);
        const std::string lib_dir = to_string(env, backends_dir);
        std::string devices = to_string(env, devices_arg);
        if (devices.empty()) devices = "HTP0:0,HTP0:1";
        const std::vector<std::string> names = split_devices(devices);
        const bool cpu_only = names.size() == 1 && names[0] == "CPU";
        if (names.empty()) throw std::runtime_error("pusta lista urządzeń asystenta");

        open_log(to_string(env, log_path));
        ggml_log_set(log_callback, nullptr);
        llama_log_set(log_callback, nullptr);

        if (!cpu_only) {
            // Musi być ustawione przed pierwszym odwołaniem do rejestru backendów:
            // ggml-hexagon czyta GGML_HEXAGON_DEVICES raz, przy rejestracji.
            setenv("GGML_HEXAGON_DEVICES", devices.c_str(), 1);
            if (!lib_dir.empty()) {
                setenv("GGML_HEXAGON_LIBHTP_DIR", lib_dir.c_str(), 1);
                // FastRPC szuka skela DSP (libggml-htp-llm-v81.so) też w ADSP_LIBRARY_PATH.
                const char * adsp = getenv("ADSP_LIBRARY_PATH");
                if (!adsp || std::string(adsp).find(lib_dir) == std::string::npos) {
                    const std::string value = lib_dir + (adsp && *adsp ? ":" + std::string(adsp) : "");
                    setenv("ADSP_LIBRARY_PATH", value.c_str(), 1);
                }
            }
        }
        llama_backend_init();

        std::vector<ggml_backend_dev_t> devs;
        for (const std::string & name : names) {
            ggml_backend_dev_t dev = ggml_backend_dev_by_name(name.c_str());
            if (!dev) {
                throw std::runtime_error("brak urządzenia " + name + " (dostępne: " +
                                         available_devices() +
                                         "); urządzenia HTP ustala pierwsze load w procesie");
            }
            devs.push_back(dev);
        }
        devs.push_back(nullptr);

        // Równy layer-split na sesje HTP (model Q8_0 nie mieści się w jednej sesji ~3,5 GB).
        std::vector<float> tensor_split(llama_max_devices(), 0.0f);
        for (size_t i = 0; i < names.size() && i < tensor_split.size(); ++i) {
            tensor_split[i] = 1.0f / (float) names.size();
        }

        llama_model_params mparams = llama_model_default_params();
        mparams.devices = devs.data();
        mparams.n_gpu_layers = cpu_only ? 0 : -1;
        mparams.split_mode = LLAMA_SPLIT_MODE_LAYER;
        mparams.tensor_split = cpu_only ? nullptr : tensor_split.data();

        auto * a = new Assistant();
        a->devices = devices;
        a->model = llama_model_load_from_file(path.c_str(), mparams);
        if (!a->model) {
            delete a;
            throw std::runtime_error("llama.cpp nie wczytało modelu: " + path +
                                     " (szczegóły w logu asystenta)");
        }

        llama_context_params cparams = llama_context_default_params();
        cparams.n_ctx = n_ctx_arg > 0 ? (uint32_t) n_ctx_arg : 4096;
        // Prefill w kawałkach po 256 tokenów: miejsce na cancel i pomiar prefillu.
        cparams.n_batch = 256;
        cparams.n_ubatch = 256;
        cparams.n_seq_max = 1;
        cparams.n_threads = n_threads_arg > 0 ? n_threads_arg : 4;
        cparams.n_threads_batch = cparams.n_threads;
        cparams.type_k = GGML_TYPE_F16;
        cparams.type_v = GGML_TYPE_F16;
        cparams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
        cparams.offload_kqv = !cpu_only;
        a->ctx = llama_init_from_model(a->model, cparams);
        if (!a->ctx) {
            delete a;
            throw std::runtime_error("llama.cpp nie utworzyło kontekstu (szczegóły w logu asystenta)");
        }
        a->n_ctx = (int) llama_n_ctx(a->ctx);
        a->stats.devices = devices;
        a->stats.load_ms = ms_since(t0);
        refresh_cpu_stats(a);
        return reinterpret_cast<jlong>(a);
    } catch (const std::exception & e) {
        throw_java(env, e.what());
        return 0;
    }
}

JNI_FN(jbyteArray, backendInfo)(JNIEnv * env, jobject, jlong handle) {
    if (!handle) return to_bytes(env, "");
    Assistant * a = from_handle(handle);
    char desc[256] = {};
    llama_model_desc(a->model, desc, sizeof(desc));
    char buf[1024];
    std::snprintf(buf, sizeof(buf),
                  "devices=%s\nmodel=%s\nlayers=%d\nctx=%d\nloadMs=%.1f\navailableDevices=%s\n",
                  a->devices.c_str(), desc, llama_model_n_layer(a->model), a->n_ctx,
                  a->stats.load_ms, available_devices().c_str());
    return to_bytes(env, buf);
}

JNI_FN(jobjectArray, generate)(JNIEnv * env, jobject, jlong handle, jbyteArray prompt_arg,
                               jbyteArray grammar_arg, jint max_tokens_arg, jfloat temperature,
                               jfloat top_p, jint top_k, jlong seed, jobject listener) {
    if (!handle) {
        throw_java(env, "generate bez wczytanego modelu (handle = 0)");
        return nullptr;
    }
    Assistant * a = from_handle(handle);
    if (a->busy.exchange(true)) {
        throw_java(env, "asystent już generuje odpowiedź");
        return nullptr;
    }
    struct BusyGuard {
        Assistant * a;
        ~BusyGuard() { a->busy = false; }
    } guard{ a };
    a->cancel = false;

    llama_sampler * sampler = nullptr;
    llama_batch_ext * batch = nullptr;
    try {
        const auto t0 = Clock::now();
        const std::string prompt = to_string(env, prompt_arg);
        const llama_vocab * vocab = llama_model_get_vocab(a->model);

        std::vector<llama_token> tokens(prompt.size() + 16);
        int32_t n_prompt = llama_tokenize(vocab, prompt.c_str(), (int32_t) prompt.size(),
                                          tokens.data(), (int32_t) tokens.size(),
                                          /*add_special=*/false, /*parse_special=*/true);
        if (n_prompt < 0) {
            tokens.resize((size_t) -n_prompt);
            n_prompt = llama_tokenize(vocab, prompt.c_str(), (int32_t) prompt.size(),
                                      tokens.data(), (int32_t) tokens.size(), false, true);
        }
        if (n_prompt <= 0) throw std::runtime_error("prompt nie tokenizuje się do żadnego tokenu");
        tokens.resize((size_t) n_prompt);
        if (n_prompt >= a->n_ctx) {
            throw std::runtime_error("prompt (" + std::to_string(n_prompt) +
                                     " tokenów) nie mieści się w kontekście " +
                                     std::to_string(a->n_ctx));
        }
        const int max_tokens = max_tokens_arg > 0
                                   ? std::min(max_tokens_arg, a->n_ctx - n_prompt)
                                   : a->n_ctx - n_prompt;

        llama_memory_clear(llama_get_memory(a->ctx), true);
        batch = llama_batch_ext_init(a->ctx);
        if (!batch) throw std::runtime_error("llama_batch_ext_init nie udało się");

        auto process = [&](const llama_token * toks, int n, llama_pos pos0, bool last_logits) {
            llama_batch_ext_clear(batch);
            for (int i = 0; i < n; ++i) {
                const int32_t idx = llama_batch_ext_add_token(batch, 0, toks[i]);
                if (idx < 0) throw std::runtime_error("llama_batch_ext_add_token: " + std::to_string(idx));
                const llama_pos pos = pos0 + i;
                llama_batch_ext_set_pos(batch, idx, &pos);
                llama_batch_ext_set_output_logits(batch, idx, last_logits && i == n - 1);
            }
            const int32_t rc = llama_process(a->ctx, LLAMA_PROCESS_TYPE_DECODE, batch);
            if (rc != 0) {
                throw std::runtime_error("llama_process zwróciło " + std::to_string(rc) +
                                         " (szczegóły w logu asystenta)");
            }
        };

        // Sampler przed prefillem: wadliwa gramatyka ma paść od razu, a nie po
        // drogim prefillu długiego promptu. Gramatyka idzie pierwsza w łańcuchu:
        // maskuje tokeny spoza GBNF, a top_k/top_p/temp (albo greedy) wybierają
        // już tylko spośród dozwolonych.
        auto sparams = llama_sampler_chain_default_params();
        sampler = llama_sampler_chain_init(sparams);
        if (!sampler) throw std::runtime_error("llama_sampler_chain_init nie udało się");
        const std::string grammar = to_string(env, grammar_arg);
        if (!grammar.empty()) {
            llama_sampler * grammar_sampler =
                llama_sampler_init_grammar(vocab, grammar.c_str(), "root");
            if (!grammar_sampler) {
                throw std::runtime_error(
                    "nie udało się wczytać gramatyki GBNF odpowiedzi (szczegóły w logu asystenta)");
            }
            llama_sampler_chain_add(sampler, grammar_sampler);
        }
        if (temperature <= 0.0f) {
            llama_sampler_chain_add(sampler, llama_sampler_init_greedy());
        } else {
            if (top_k > 0) llama_sampler_chain_add(sampler, llama_sampler_init_top_k(top_k));
            if (top_p > 0.0f && top_p < 1.0f) {
                llama_sampler_chain_add(sampler, llama_sampler_init_top_p(top_p, 1));
            }
            llama_sampler_chain_add(sampler, llama_sampler_init_temp(temperature));
            llama_sampler_chain_add(sampler, llama_sampler_init_dist((uint32_t) seed));
        }

        // Prefill w kawałkach; cancel działa między kawałkami.
        const auto t_prefill = Clock::now();
        for (int pos = 0; pos < n_prompt; pos += 256) {
            if (a->cancel) break;
            const int n = std::min(256, n_prompt - pos);
            process(tokens.data() + pos, n, pos, pos + n == n_prompt);
        }
        const double prefill_ms = ms_since(t_prefill);

        jmethodID on_token = nullptr;
        if (listener) {
            on_token = env->GetMethodID(env->GetObjectClass(listener), "onToken", "([B)Z");
            if (!on_token) throw std::runtime_error("listener nie ma metody onToken([B)Z");
        }

        std::string text;
        long generated = 0;
        double ttft_ms = 0;
        Clock::time_point t_first;
        llama_pos pos = n_prompt;
        while (!a->cancel && generated < max_tokens) {
            const llama_token id = llama_sampler_sample(sampler, a->ctx, -1);
            llama_sampler_accept(sampler, id);
            if (llama_vocab_is_eog(vocab, id)) break;
            if (generated == 0) {
                ttft_ms = ms_since(t0);
                t_first = Clock::now();
            }
            char piece[256];
            const int32_t n_piece = llama_token_to_piece(vocab, id, piece, sizeof(piece), 0, false);
            if (n_piece < 0) throw std::runtime_error("llama_token_to_piece nie udało się");
            text.append(piece, (size_t) n_piece);
            ++generated;
            if (listener) {
                jbyteArray bytes = to_bytes(env, std::string(piece, (size_t) n_piece));
                const jboolean keep = env->CallBooleanMethod(listener, on_token, bytes);
                env->DeleteLocalRef(bytes);
                if (env->ExceptionCheck()) {
                    llama_sampler_free(sampler);
                    llama_batch_ext_free(batch);
                    return nullptr;  // wyjątek Javy z listenera leci dalej
                }
                if (!keep) a->cancel = true;
            }
            if (a->cancel || generated >= max_tokens) break;
            process(&id, 1, pos++, true);
        }

        a->stats.ttft_ms = ttft_ms;
        a->stats.prefill_tok_s = prefill_ms > 0 ? n_prompt / (prefill_ms / 1000.0) : 0;
        a->stats.decode_tok_s =
            generated > 1 ? (generated - 1) / (ms_since(t_first) / 1000.0) : 0;
        a->stats.total_ms = ms_since(t0);
        a->stats.prompt_tokens = n_prompt;
        a->stats.generated_tokens = generated;
        a->stats.cancelled = a->cancel.load();
        refresh_cpu_stats(a);

        llama_sampler_free(sampler);
        llama_batch_ext_free(batch);
        if (a->cancel) return nullptr;

        jobjectArray out = env->NewObjectArray(2, env->FindClass("[B"), nullptr);
        if (!out) return nullptr;
        jbyteArray text_bytes = to_bytes(env, text);
        jbyteArray stats_bytes = to_bytes(env, assistant::format_stats(a->stats));
        env->SetObjectArrayElement(out, 0, text_bytes);
        env->SetObjectArrayElement(out, 1, stats_bytes);
        env->DeleteLocalRef(text_bytes);
        env->DeleteLocalRef(stats_bytes);
        return out;
    } catch (const std::exception & e) {
        if (sampler) llama_sampler_free(sampler);
        if (batch) llama_batch_ext_free(batch);
        a->stats.cancelled = a->cancel.load();
        refresh_cpu_stats(a);
        throw_java(env, e.what());
        return nullptr;
    }
}

JNI_FN(void, cancel)(JNIEnv *, jobject, jlong handle) {
    if (handle) from_handle(handle)->cancel = true;
}

JNI_FN(jbyteArray, stats)(JNIEnv * env, jobject, jlong handle) {
    if (!handle) return to_bytes(env, "");
    Assistant * a = from_handle(handle);
    refresh_cpu_stats(a);
    return to_bytes(env, assistant::format_stats(a->stats));
}

JNI_FN(void, release)(JNIEnv * env, jobject, jlong handle) {
    if (!handle) return;
    Assistant * a = from_handle(handle);
    if (a->busy) {
        throw_java(env, "release w trakcie generate; najpierw cancel i poczekaj na koniec");
        return;
    }
    delete a;
}
