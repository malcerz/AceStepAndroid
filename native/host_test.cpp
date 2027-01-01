// Test na komputerze z prawdziwymi modelami, które pobiera aplikacja:
//  1. każdy tensor każdego GGUF ma typ, który backend Hexagon potrafi policzyć,
//  2. cały potok tekst -> WAV działa i daje dźwięk, a nie ciszę ani NaN.
// compose: LM rozszerza opis i tekst, a potem z wyniku powstaje utwór, jak w aplikacji.
// ACE_STEPS: liczba kroków DiT (domyślnie tyle, ile zaleca model).
// Użycie: host_test <text_enc> <lm> <dit> <vae> <out.wav> [simple|lyrics|compose] [opis] [język]

#include <audiogen-cpp/acestep/engine.h>

#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <exception>
#include <string>

#include "acestep/stage_placement.h"
#include "wav_writer.h"

namespace ace = tts_cpp::acestep;

static bool npu_can_run(const char * path) {
    gguf_init_params ip{ true, nullptr };
    gguf_context * g = gguf_init_from_file(path, ip);
    if (!g) { printf("FAIL: nie można otworzyć %s\n", path); return false; }
    const int64_t bad = ace::first_tensor_hexagon_cannot_run(g);
    if (bad < 0) {
        printf("OK: %s (%lld tensorów) pasuje do NPU\n", path, (long long) gguf_get_n_tensors(g));
    } else {
        printf("FAIL: %s: %s ma typ %s\n", path, gguf_get_tensor_name(g, bad), ggml_type_name(gguf_get_tensor_type(g, bad)));
    }
    gguf_free(g);
    return bad < 0;
}

int main(int argc, char ** argv) {
    if (argc < 6) return 2;
    bool ok = true;
    for (int i = 1; i <= 4; ++i) ok = npu_can_run(argv[i]) && ok;
    if (!ok) return 1;
    try {
        ace::EngineOptions o;
        o.text_enc_model_path = argv[1];
        o.lm_model_path       = argv[2];
        o.dit_model_path      = argv[3];
        o.vae_model_path      = argv[4];
        o.backend             = "cpu";
        o.verbose             = true;
        auto engine = ace::Engine::create(o);

        ace::GenerateParams p;
        p.caption        = "energetyczny polski rock, żeński wokal, gitary";
        p.lyrics         = "[Verse]\nJadę przez miasto, światła w oczach mam\nNoc jest otwarta, nie jestem sam";
        // Domyślny tryb aplikacji: LM sam pisze tekst na podstawie krótkiego opisu.
        const bool simple = argc > 6 && std::string(argv[6]) == "simple";
        if (simple) {
            p.simple_mode = true;
            p.caption     = "pogodna piosenka o jeździe rowerem przez góry";
            p.lyrics.clear();
        }
        if (argc > 7) p.caption = argv[7];
        p.vocal_language = argc > 8 ? argv[8] : "pl";
        p.duration       = 10.0f;
        p.seed           = 42;
        if (const char * steps = std::getenv("ACE_STEPS")) p.inference_steps = atoi(steps);
        // Aplikacja nie pozwala zmieniać wpisanego opisu podczas generowania.
        p.cot_caption     = simple;
        p.detect_language = true;
        if (argc > 6 && std::string(argv[6]) == "compose") {
            p.vocal_language.clear();
            const auto c = engine->compose(p);
            printf("COMPOSE: bpm %d, key '%s', lang '%s', metrum '%s', %.0f s\nCAPTION: %s\nLYRICS:\n%s\n---\n", c.bpm,
                   c.keyscale.c_str(), c.vocal_language.c_str(), c.timesignature.c_str(), c.duration,
                   c.caption.c_str(), c.lyrics.c_str());
            if (c.cancelled || c.caption.empty() || c.caption == p.caption || c.lyrics.empty() || c.bpm <= 0) {
                printf("FAIL: LM nie rozszerzył opisu\n");
                return 1;
            }
            p.caption = c.caption; p.lyrics = c.lyrics; p.bpm = c.bpm; p.keyscale = c.keyscale;
            p.vocal_language = c.vocal_language; p.timesignature = c.timesignature;
        }
        const auto r = engine->generate(p);
        if (!simple && r.metadata.caption != p.caption) { printf("FAIL: silnik zmienił opis\n"); return 1; }
        if (r.metadata.audio_codes.empty()) { printf("FAIL: brak kodów\n"); return 1; }

        double energy = 0.0;
        for (const float s : r.pcm) {
            if (!std::isfinite(s)) { printf("FAIL: NaN w dźwięku\n"); return 1; }
            energy += (double) s * s;
        }
        const double rms     = r.pcm.empty() ? 0.0 : std::sqrt(energy / (double) r.pcm.size());
        const double seconds = (double) r.pcm.size() / r.channels / r.sample_rate;
        printf("RESULT: %.2f s, rms %.4f, bpm %d, key '%s', lang '%s'\n", seconds, rms, r.metadata.bpm,
               r.metadata.keyscale.c_str(), r.metadata.vocal_language.c_str());
        printf("CAPTION: %s\nLYRICS:\n%s\n", r.metadata.caption.c_str(), r.metadata.lyrics.c_str());
        if (simple && r.metadata.lyrics.empty()) { printf("FAIL: LM nie napisał tekstu\n"); return 1; }
        write_wav16(argv[5], r.pcm, r.sample_rate, r.channels);
        if (seconds < 8.0 || rms < 0.01) { printf("FAIL: cisza lub za krótko\n"); return 1; }
    } catch (const std::exception & e) {
        printf("FAIL: %s\n", e.what());
        return 1;
    }
    return 0;
}
