# AceStepAndroid

Generator muzyki [ACE-Step 1.5](https://github.com/ace-step/ACE-Step-1.5) działający w całości na telefonie, na NPU Snapdragona. Internet jest potrzebny tylko do jednorazowego pobrania modeli.

Docelowy telefon: **Snapdragon 8 Gen 5 (SM8845, Hexagon v81), 16 GB RAM**, Android 12 lub nowszy. Na innym układzie backend NPU nie ruszy; aplikacja ostrzeże przed pobraniem modeli i zostaje GPU (Adreno) albo CPU, znacznie wolniej.

## Stan

| Co | Sprawdzone |
|---|---|
| Cały silnik na prawdziwych modelach (CPU, x86) | tak, w GitHub Actions |
| Typy wag we wszystkich ośmiu plikach modeli pasują do NPU | tak, w GitHub Actions |
| Interfejs, proces silnika, obsługa awarii, zapis, odtwarzanie i eksport | tak, w emulatorze (zapis z podstawionym dźwiękiem) |
| Pobieranie modeli w aplikacji | tak, w telefonie z SM8845 (wersja 0.1.0) |
| Przenoszenie modeli do `Modele/Music` i anulowanie generowania | anulowanie tak (emulator), przenoszenie jeszcze nie |
| Generowanie na NPU w telefonie z SM8845 | tak, mniej więcej w czasie trwania utworu |
| DiT XL SFT i kompozytor 4B na NPU | jeszcze nie |

Autorzy silnika zmierzyli 30-sekundowy utwór w około 22 s na Snapdragonie 8 Elite (Hexagon v79), z modelami trzymanymi w pamięci. Dla 8 Gen 5 nie ma jeszcze pomiaru.

## Instalacja

1. Pobierz `AceStepAndroid.apk` z [najnowszego wydania](../../releases/latest).
2. Zainstaluj APK i na karcie **Modele** zezwól na dostęp do wszystkich plików, a potem pobierz modele (5,6 GB, z mniejszym kompozytorem 4,4 GB). Trafiają do folderu `Modele/Music` w pamięci telefonu. Modele z wersji 0.1.0 aplikacja przeniesie tam bez ponownego pobierania.
3. Na karcie **Twórz** opisz styl, wpisz tekst i dotknij **Generuj**.

## Na co uważać

- **Polskie teksty pisz samodzielnie.** W trybie „Z opisu” tekst układa model. W testach po polsku wychodził bełkot, po angielsku zdania były poprawne, ale luźno związane z tematem. Rozszerzanie tekstu też potrafi przekręcić polskie słowa.
- Utwór może wyjść do około 20 s dłuższy, niż ustawisz.
- Opisy stylu po angielsku, np. `energetic rock, female vocals, electric guitars`.

## Aktualizacje

Po otwarciu aplikacja sprawdza najnowsze wydanie na GitHubie. Gdy jest nowsze, pokazuje kartę z przyciskiem **Zaktualizuj**. Ręcznie: **Modele → Sprawdź aktualizacje**.

## Modele w pamięci telefonu

Pliki GGUF leżą w `Modele/Music` i zostają po odinstalowaniu aplikacji. Można je też wgrać ręcznie, pod tymi samymi nazwami co w [repozytorium modeli](https://huggingface.co/Serveurperso/ACE-Step-1.5-GGUF/tree/666ac70204440867d8c01ba4b119cc79c95b370a). Każdy plik jest sprawdzany po sumie SHA-256, zanim silnik go użyje: po pobraniu, po ręcznym wgraniu i po aktualizacji aplikacji, jeśli znacznika weryfikacji jeszcze nie ma. Weryfikacja czyta plik na miejscu (przycisk **Zweryfikuj modele** na karcie Modele), bez ponownego pobierania; plik o złej sumie jest pobierany od nowa.

### Cięższe modele

Na karcie **Modele** wybierasz osobno kompozytora (0.6B, 1.7B, 4B) i syntezę (DiT turbo, DiT XL turbo, DiT XL SFT). XL SFT liczy 50 kroków zamiast 8, więc synteza trwa kilkanaście razy dłużej. Kompozytor 4B i DiT XL SFT są sprawdzone na CPU w GitHub Actions, na NPU jeszcze nie.

## Opis, tekst i JSON

- Do modelu trafia dokładnie ten opis i tekst, który wpiszesz. **Rozszerz opis** i **Rozszerz tekst** działają jak *Enhance Caption* i *Enhance Lyrics* w wersji komputerowej: kompozytor wpisuje wynik do pola, razem z tempem, tonacją i metrum. Zmianę można cofnąć.
- **Z opisu** działa jak tryb prosty na komputerze: kompozytor układa opis i tekst do poprawienia, a utwór powstaje po dotknięciu **Generuj**.
- **Wczytaj JSON** i **Zapisz JSON** używają formatu [ACE-Step 1.5](https://github.com/ace-step/ACE-Step-1.5) z komputera; plik wybierasz w systemowym oknie wyboru plików. Zgodność sprawdza CI na prawdziwym kodzie wersji komputerowej.
- JSON zapisany z piosenki zawiera też jej kompozycję (`audio_codes`). Drugi program odtworzy ten sam utwór, brzmienie może się trochę różnić.

## Przerywanie i zawieszenia

- **Przerwij** (w aplikacji albo w powiadomieniu) działa najwyżej 5 s. Jeśli silnik nie reaguje, aplikacja kończy jego proces, a system zwalnia NPU i pamięć.
- Gdy NPU nie odpowie przez 60 s, silnik zatrzymuje się sam i aplikacja pokazuje błąd.
- Inne modele zawsze dostają nowy proces silnika.
- Log zawiera końcówki kilku ostatnich uruchomień, więc przetrwa ponowną próbę. Może zawierać opis i tekst piosenki — uważaj, komu go wysyłasz.
- Przerywanie, awarię i zmianę modelu sprawdza CI na emulatorze z atrapą silnika, która umie się zawiesić (`native/stub`).

## Gdy NPU nie ruszy

Na karcie **Modele** dotknij **Pokaż log silnika** i udostępnij plik. Szukaj linii `ggml-hex:`. Do czasu naprawy można przełączyć się tam na GPU (Adreno).

## Jak to działa

```
UI (Compose)  ──Messenger──>  EngineService (osobny proces :engine)
                                └─ libacestep_jni.so ─ silnik ACE-Step
                                     └─ ggml ─ libqvac-speech-ggml-hexagon.so ─ FastRPC ─ libggml-htp-v81.so (na DSP)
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

**Podpis:** dodaj sekrety `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` i `KEY_PASSWORD` (te same co w AndroidBrama). Bez nich build w Actions się nie uda. Zmiana klucza wymaga odinstalowania aplikacji, a to usuwa piosenki (modele zostają).

**Wydanie:** podnieś `versionCode` i `versionName` i scal zmianę do `main`. Actions utworzy Release z APK, który aplikacja zaproponuje jako aktualizację. Jeśli w tym samym pushu zmienił się silnik natywny albo specyfikacje modeli, wydanie poczeka na test silnika na prawdziwych modelach (`verify-models.yml`); samo podbicie wersji go nie uruchamia.

Licencje: ta aplikacja, silnik, ggml i wagi ACE-Step 1.5 są na MIT (patrz [LICENSE](LICENSE)), Qwen3-Embedding na Apache 2.0.
