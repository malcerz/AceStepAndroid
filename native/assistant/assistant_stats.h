// Statystyki asystenta i licznik wzmianek o CPU w logu ggml.
// Czysty C++ bez llama.cpp i JNI, żeby dało się to przetestować na komputerze
// (native/assistant/host_test.cpp, job assistant-host w CI).
#pragma once

#include <cstdio>
#include <string>

namespace assistant {

// Format przekazywany do Kotlina: linie "klucz=wartość", liczby z kropką.
// Kotlin parsuje tylko te klucze, które zna; nowe pola można dokładać na końcu.
struct Stats {
    std::string devices;          // np. "HTP0:0,HTP0:1" albo "CPU"
    double load_ms = 0;           // wczytanie modelu i utworzenie kontekstu
    double ttft_ms = 0;           // od startu generate do pierwszego tokenu
    double prefill_tok_s = 0;     // tokeny promptu / czas prefillu
    double decode_tok_s = 0;      // tokeny wygenerowane po pierwszym / czas dekodowania
    double total_ms = 0;          // całe generate
    long prompt_tokens = 0;
    long generated_tokens = 0;
    long cpu_log_mentions = 0;    // linie logu wspominające CPU (od load)
    long cpu_fallback_mentions = 0; // z tego linie o operacjach przydzielonych CPU
    bool cancelled = false;
};

inline std::string format_stats(const Stats & s) {
    char buf[1024];
    std::snprintf(buf, sizeof(buf),
                  "devices=%s\n"
                  "loadMs=%.1f\n"
                  "ttftMs=%.1f\n"
                  "prefillTokPerSec=%.2f\n"
                  "decodeTokPerSec=%.2f\n"
                  "totalMs=%.1f\n"
                  "promptTokens=%ld\n"
                  "generatedTokens=%ld\n"
                  "cpuLogMentions=%ld\n"
                  "cpuFallbackMentions=%ld\n"
                  "cancelled=%d\n",
                  s.devices.c_str(), s.load_ms, s.ttft_ms, s.prefill_tok_s, s.decode_tok_s,
                  s.total_ms, s.prompt_tokens, s.generated_tokens, s.cpu_log_mentions,
                  s.cpu_fallback_mentions, s.cancelled ? 1 : 0);
    return buf;
}

// Liczy linie logu ggml/llama wspominające backend CPU. Samo "CPU model buffer"
// występuje zawsze (embeddingi zostają na CPU), więc osobno liczymy linie, które
// oznaczają operacje liczone na CPU zamiast na NPU: przydział splitów schedulera
// ("## SPLIT #n: CPU ...", poziom DEBUG) i ostrzeżenia o braku wsparcia operacji.
// Callback logu może dzielić linie na kawałki, więc trzymamy niedokończoną linię.
class CpuLogCounter {
  public:
    void feed(const char * text) {
        if (!text) return;
        for (const char * p = text; *p; ++p) {
            if (*p == '\n') {
                count_line(line_);
                line_.clear();
            } else if (line_.size() < 4096) {
                line_ += *p;
            }
        }
    }
    // Niedokończona ostatnia linia też się liczy (log urwany przez abort).
    void flush() {
        if (!line_.empty()) {
            count_line(line_);
            line_.clear();
        }
    }
    long mentions() const { return mentions_; }
    long fallback_mentions() const { return fallback_; }

  private:
    void count_line(const std::string & line) {
        const bool cpu = line.find("CPU") != std::string::npos;
        if (cpu) ++mentions_;
        // "no backend supports op" nie musi wymieniać CPU, a i tak znaczy fallback.
        if ((cpu && line.find("SPLIT") != std::string::npos) ||
            line.find("no backend supports op") != std::string::npos ||
            line.find("falling back") != std::string::npos ||
            line.find("fallback") != std::string::npos) {
            ++fallback_;
        }
    }
    std::string line_;
    long mentions_ = 0;
    long fallback_ = 0;
};

}  // namespace assistant
