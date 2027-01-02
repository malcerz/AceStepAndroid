# Asystent (spike, warstwa natywna)

Upstream [llama.cpp](https://github.com/ggml-org/llama.cpp) z backendem
ggml-hexagon jako osobny silnik asystenta, niezależny od silnika ACE-Step
i jego ggml. Pin w `native/versions.env` (`ASSISTANT_REF`), źródła pobiera
`scripts/fetch-assistant-sources.sh` do `native/assistant-src/`, buduje
`scripts/build-assistant-android.sh`. Model docelowy: Qwen3-4B Q8_0 na
Hexagon v81, layer-split na dwie sesje HTP (`HTP0:0,HTP0:1`), bo jedna sesja
HTP ma ok. 3,5 GB przestrzeni adresowej.

## Izolacja od silnika ACE-Step

W `jniLibs/arm64-v8a` lądują, obok `libacestep_jni.so`, `libqvac-speech-ggml*.so`
i `libggml-htp-v81.so` silnika:

- `libassistant_jni.so` — most JNI (`native/assistant_jni.cpp`),
- `libassistant-llama.so`, `libassistant-ggml.so`, `libassistant-ggml-base.so`,
  `libassistant-ggml-cpu.so`, `libassistant-ggml-hexagon.so` — biblioteki hosta
  z prefiksem `assistant-` (patch `0001-lib-output-prefix.patch`, mechanizm
  `GGML_LIB_OUTPUT_PREFIX` wzorowany na forku ggml silnika),
- `libggml-htp-llm-v81.so` — skel DSP przemianowany patchem
  `0002-htp-skel-llm-name.patch` (URI w backendzie, nazwa pliku i wykrywanie
  katalogu), budowany tylko dla v81.

Backendy ggml budują się z `GGML_BACKEND_DL=OFF`: są osobnymi bibliotekami
linkowanymi przez `DT_NEEDED`, rejestr backendów jest statyczny i nic nie szuka
plików backendów w katalogu aplikacji. `keepDebugSymbols` w `app/build.gradle.kts`
(`**/libggml-htp-*.so`) obejmuje też przemianowany skel.

Uwaga: obie kopie ggml eksportują te same symbole `ggml_*`. Prefiks nazw plików
chroni przed kolizją bibliotek, ale nie przed przejęciem symboli, gdyby obie
kopie trafiły do jednego procesu. Silnik ACE-Step działa w procesie `:engine`;
asystent powinien działać w osobnym procesie (też dlatego, że awaria DSP kończy
się w ggml przez `abort()`, a nie wyjątkiem Javy).

## Kontrakt JNI

Klasa `pl.malcerz.acestep.assistant.NativeAssistant`; pełne sygnatury i uwagi
są w nagłówku `native/assistant_jni.cpp`. W skrócie: `load(modelPath,
backendsDir, logPath, devices, nCtx, nThreads): Long`,
`backendInfo(handle)`, `generate(handle, prompt, maxTokens, temperature, topP,
topK, seed, listener): Array<ByteArray>?` ze streamingiem kawałków UTF-8 przez
`Listener.onToken(piece): Boolean`, `cancel(handle)`, `stats(handle)`,
`release(handle)`. Teksty i statystyki (linie `klucz=wartość`) przechodzą jako
bajty UTF-8, jak w silniku. Prompt ma zawierać gotowy szablon czatu; tokeny
specjalne są rozpoznawane (`parse_special`). Lista urządzeń HTP jest ustalana
przy pierwszym `load` w procesie (`GGML_HEXAGON_DEVICES` czyta rejestr ggml).

Statystyki: `loadMs`, `ttftMs`, `prefillTokPerSec`, `decodeTokPerSec`,
`totalMs`, `promptTokens`, `generatedTokens`, `cpuLogMentions`,
`cpuFallbackMentions`, `cancelled`. Log ggml/llama idzie do pliku asystenta
(`ggml_log_set`); licznik wzmianek o CPU wykrywa operacje przydzielone CPU
zamiast NPU (format w `assistant_stats.h`).

Atrapa do emulatora: `native/stub/assistant_stub_jni.cpp` (te same funkcje JNI;
prompt `HANG`/`CRASH`/`EMPTY` jak w atrapie silnika).

## Budowanie

Obraz v0.7 silnika nie wystarcza: backend Hexagon z przypiętego llama.cpp
waliduje toolchain względem `ggml/src/ggml-hexagon/toolchain.json` (Hexagon SDK
6.7.0.0, Tools 21.0.04, NDK r29), więc asystent buduje się w obrazie v0.8
(digest przypięty w CI), a silnik zostaje na v0.7.

```sh
scripts/fetch-sources.sh
docker run --rm -v "$PWD:/w" -w /w ghcr.io/snapdragon-toolchain/arm64-android:v0.7 scripts/build-native-android.sh
scripts/fetch-assistant-sources.sh
docker run --rm -v "$PWD:/w" -w /w ghcr.io/snapdragon-toolchain/arm64-android:v0.8 scripts/build-assistant-android.sh
./gradlew :app:assembleRelease
```

Kolejność ma znaczenie lokalnie: `build-native-android.sh` kasuje cały
`jniLibs`, `build-assistant-android.sh` dokłada tylko własne biblioteki.
W CI oba joby budują osobno, a job `apk` łączy artefakty.

## CI i kompromis testowy

Job `assistant-native` buduje biblioteki w obrazie v0.8 (cache kluczowany pinem,
patchami i skryptami), job `apk` dokłada je do `jniLibs` i sprawdza ich obecność
w APK. Job `assistant-host` kompiluje i uruchamia `host_test.cpp` (format
statystyk, licznik fallbacków CPU) oraz kompiluje składniowo `assistant_jni.cpp`
i atrapę względem nagłówków llama.cpp z pinu. CI celowo nie pobiera modelu
4,28 GB i nie ma Hexagona, więc prawdziwe generowanie i prędkość na NPU
weryfikuje się na telefonie, nie w CI.
