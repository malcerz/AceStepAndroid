# AceStepAndroid

Generator muzyki [ACE-Step 1.5](https://github.com/ace-step/ACE-Step-1.5) działający w całości na telefonie, na NPU Snapdragona. Internet jest potrzebny tylko do jednorazowego pobrania modeli.

Docelowy telefon: **Snapdragon 8 Gen 5 (SM8845, Hexagon v81), 16 GB RAM**, Android 12 lub nowszy.

## Stan

| Co | Sprawdzone |
|---|---|
| Cały silnik na prawdziwych modelach (CPU, x86) | tak, w GitHub Actions |
| Typy wag we wszystkich pięciu plikach pasują do NPU | tak, w GitHub Actions |
| Interfejs, proces silnika, obsługa awarii, zapis, odtwarzanie i eksport | tak, w emulatorze (zapis z podstawionym dźwiękiem) |
| Pobieranie modeli w aplikacji i anulowanie generowania | jeszcze nie |
| **Generowanie na NPU w telefonie z SM8845** | **jeszcze nie** |

Autorzy silnika zmierzyli 30-sekundowy utwór w około 22 s na Snapdragonie 8 Elite (Hexagon v79), z modelami trzymanymi w pamięci. Dla 8 Gen 5 nie ma jeszcze pomiaru.

## Instalacja

1. Otwórz ostatni zielony przebieg [Build APK](../../actions/workflows/build.yml) i pobierz artefakt `AceStepAndroid-APK` (wymaga zalogowania na GitHubie, plik jest w ZIP-ie).
2. Zainstaluj APK i na karcie **Modele** pobierz modele (5,6 GB, z mniejszym kompozytorem 4,4 GB).
3. Na karcie **Twórz** opisz styl, wpisz tekst i dotknij **Generuj**.

## Na co uważać

- **Polskie teksty pisz samodzielnie.** W trybie „Z opisu” tekst układa model. W testach po polsku wychodził bełkot, po angielsku zdania były poprawne, ale luźno związane z tematem.
- Utwór może wyjść do około 20 s dłuższy, niż ustawisz.
- Opisy stylu po angielsku, np. `energetic rock, female vocals, electric guitars`.

## Gdy NPU nie ruszy

Na karcie **Modele** dotknij **Pokaż log silnika** i udostępnij plik. Szukaj linii `ggml-hex:`. Do czasu naprawy można przełączyć się tam na GPU (Adreno).

## Jak to działa

```
UI (Compose)  ──Messenger──>  EngineService (osobny proces :engine)
                                └─ libacestep_jni.so ─ silnik ACE-Step
                                     └─ ggml ─ libqvac-ggml-hexagon.so ─ FastRPC ─ libggml-htp-v81.so (na DSP)
```

- Silnik: [qvac-fabric-speech.cpp](https://github.com/tetherto/qvac-fabric-speech.cpp) (MIT), port [acestep.cpp](https://github.com/ServeurpersoCom/acestep.cpp). Na NPU liczą się wszystkie etapy: model językowy, kodery, DiT i VAE.
- Silnik działa w osobnym procesie, bo błąd DSP kończy się w ggml przez `abort()`.
- Modele: [Serveurperso/ACE-Step-1.5-GGUF](https://huggingface.co/Serveurperso/ACE-Step-1.5-GGUF), przypięte do konkretnej rewizji i sprawdzane po SHA-256. NPU nie obsługuje wariantów `Q4_K_M`, `Q5_K_M` ani `Q6_K`, dlatego używamy `Q8_0`.
- Wersje silnika i ggml są w `native/versions.env`. Muszą do siebie pasować, więc zmieniaj je razem.

## Budowanie

Wszystko buduje GitHub Actions. Lokalnie biblioteki natywne buduje się w obrazie z Hexagon SDK:

```sh
scripts/fetch-sources.sh
docker run --rm -v "$PWD:/w" -w /w ghcr.io/snapdragon-toolchain/arm64-android:v0.7 scripts/build-native-android.sh
./gradlew :app:assembleRelease
```

**Podpis:** dodaj sekrety `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` i `KEY_PASSWORD` (te same co w AndroidBrama). Bez nich APK ma klucz debug. Zmiana klucza wymaga odinstalowania aplikacji, a to usuwa pobrane modele i piosenki.

**Wydanie:** wypchnięcie tagu `v*` tworzy Release z APK.

Licencje: silnik, ggml i wagi ACE-Step 1.5 są na MIT, Qwen3-Embedding na Apache 2.0.
