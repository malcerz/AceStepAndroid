#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <stdexcept>
#include <string>
#include <vector>

// Zapisuje przeplatane próbki float [-1, 1] jako 16-bitowy WAV (telefon i x86 są little-endian).
inline void write_wav16(const std::string & path, const std::vector<float> & pcm, int rate, int channels) {
    FILE * f = std::fopen(path.c_str(), "wb");
    if (!f) throw std::runtime_error("nie można utworzyć pliku " + path);
    const uint32_t data_bytes = (uint32_t) (pcm.size() * 2);
    bool ok = true;
    auto put = [&](const void * p, size_t n) { ok = ok && std::fwrite(p, 1, n, f) == n; };
    auto u32 = [&](uint32_t v) { put(&v, 4); };
    auto u16 = [&](uint16_t v) { put(&v, 2); };
    put("RIFF", 4); u32(36 + data_bytes); put("WAVEfmt ", 8);
    u32(16); u16(1); u16((uint16_t) channels); u32((uint32_t) rate);
    u32((uint32_t) (rate * channels * 2)); u16((uint16_t) (channels * 2)); u16(16);
    put("data", 4); u32(data_bytes);
    std::vector<int16_t> buf;
    for (size_t i = 0; i < pcm.size() && ok; i += 65536) {
        const size_t n = std::min<size_t>(65536, pcm.size() - i);
        buf.resize(n);
        for (size_t j = 0; j < n; ++j) {
            const float s = std::isfinite(pcm[i + j]) ? pcm[i + j] : 0.0f;
            buf[j] = (int16_t) std::lround(std::max(-1.0f, std::min(1.0f, s)) * 32767.0f);
        }
        put(buf.data(), n * 2);
    }
    ok = std::fclose(f) == 0 && ok;
    if (!ok) {
        std::remove(path.c_str());
        throw std::runtime_error("zapis WAV nie powiódł się (brak miejsca?)");
    }
}
