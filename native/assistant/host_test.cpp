// Test hostowy protokołu statystyk asystenta (bez modelu i bez NPU).
// CI nie pobiera modelu 4,28 GB i nie ma Hexagona, więc sprawdza tylko to, co da
// się sprawdzić tanio: format statystyk, licznik fallbacków CPU w logu oraz
// (osobnym krokiem) kompilację assistant_jni.cpp i atrapy względem nagłówków
// llama.cpp z pinu. Prawdziwe generowanie weryfikuje się na telefonie.
#include <cassert>
#include <cstdio>
#include <string>

#include "assistant_stats.h"

static bool contains(const std::string & s, const char * needle) {
    return s.find(needle) != std::string::npos;
}

int main() {
    assistant::Stats s;
    s.devices = "HTP0:0,HTP0:1";
    s.load_ms = 1234.5;
    s.ttft_ms = 250.0;
    s.prefill_tok_s = 800.25;
    s.decode_tok_s = 42.5;
    s.total_ms = 3000.0;
    s.prompt_tokens = 200;
    s.generated_tokens = 128;
    s.cpu_log_mentions = 3;
    s.cpu_fallback_mentions = 1;
    const std::string out = assistant::format_stats(s);
    assert(contains(out, "devices=HTP0:0,HTP0:1\n"));
    assert(contains(out, "loadMs=1234.5\n"));
    assert(contains(out, "prefillTokPerSec=800.25\n"));
    assert(contains(out, "decodeTokPerSec=42.50\n"));
    assert(contains(out, "promptTokens=200\n"));
    assert(contains(out, "generatedTokens=128\n"));
    assert(contains(out, "cpuFallbackMentions=1\n"));
    assert(contains(out, "cancelled=0\n"));

    // Linie jak z prawdziwego logu llama.cpp przy layer-splicie na HTP.
    assistant::CpuLogCounter c;
    c.feed("load_tensors: offloaded 37/37 layers to GPU\n");
    c.feed("load_tensors:          CPU model buffer size =   300.00 MiB\n");
    c.feed("load_tensors:      HTP0:0 model buffer size  =  2100.00 MiB\n");
    assert(c.mentions() == 1);
    assert(c.fallback_mentions() == 0);

    // Operacja przydzielona CPU przez scheduler (DEBUG) i ostrzeżenie o braku wsparcia.
    c.feed("## SPLIT #2: CPU # 3 inputs\n");
    c.feed("ggml_backend_sched: warning: no backend supports op FLASH_ATTN_EXT, "
           "the weight will need to be copied\n");
    assert(c.mentions() == 2);
    assert(c.fallback_mentions() == 2);

    // Linia podzielona między wywołania callbacku liczy się raz, po dokończeniu.
    c.feed("## SPLIT #3: CP");
    assert(c.mentions() == 2);
    c.feed("U # 1 inputs\n");
    assert(c.mentions() == 3);
    assert(c.fallback_mentions() == 3);

    // Urwana ostatnia linia (abort) też jest liczona po flush().
    c.feed("ggml-hex: falling back to CPU");
    c.flush();
    assert(c.mentions() == 4);
    assert(c.fallback_mentions() == 4);

    std::puts("assistant host_test OK");
    return 0;
}
