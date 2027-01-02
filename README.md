# AceStepAndroid

Generator muzyki [ACE-Step 1.5](https://github.com/ace-step/ACE-Step-1.5) działający w całości na telefonie, na NPU Snapdragona. Internet jest potrzebny tylko do jednorazowego pobrania modeli.

Aplikacja ma dwa tryby pracy: **Asystent** (czat o pomyśle na utwór i projekt utworu do zatwierdzenia, patrz niżej) oraz ręczne **Twórz**, gdzie opis i tekst wpisujesz sam. Twórz jest pełnoprawnym trybem i działa niezależnie od asystenta; zakładki to kolejno Asystent, Twórz, Piosenki i Modele, a po uruchomieniu otwiera się Asystent.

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
| Asystent: biblioteki natywne, pobieranie, proces i arbiter | zbudowane; CI sprawdza budowanie i format statystyk, bez modelu i bez NPU |
| Asystent: generowanie i prędkość na NPU w telefonie z SM8845 | tak; Qwen3-4B decode 14,54 tok/s, Bielik-4.5B 12,32 tok/s, bez fallbacku na CPU (pomiar 2027-01-02, bramka około 8 tok/s) |
| Asystent: czat z historią i projekt utworu (0.6.0) | zbudowane; CI sprawdza logikę historii, promptów i JSON projektu na atrapie, prawdziwy model potwierdza test na telefonie |

Autorzy silnika zmierzyli 30-sekundowy utwór w około 22 s na Snapdragonie 8 Elite (Hexagon v79), z modelami trzymanymi w pamięci. Dla 8 Gen 5 nie ma jeszcze pomiaru.

## Instalacja

1. Pobierz `AceStepAndroid.apk` z [najnowszego wydania](../../releases/latest).
2. Zainstaluj APK i na karcie **Modele** zezwól na dostęp do wszystkich plików, a potem pobierz modele (5,6 GB, z mniejszym kompozytorem 4,4 GB). Trafiają do folderu `Modele/Music` w pamięci telefonu. Modele z wersji 0.1.0 aplikacja przeniesie tam bez ponownego pobierania.
3. Na karcie **Twórz** opisz styl, wpisz tekst i dotknij **Generuj**. To tryb ręczny i nie wymaga modelu asystenta. Alternatywnie na karcie **Asystent** pobierz model językowy (4,28 albo 5,06 GB), porozmawiaj o pomyśle i przygotuj projekt utworu do zatwierdzenia.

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

## Asystent: czat i projekt utworu

Karta **Asystent** to lokalny model językowy, który pomaga wymyślić piosenkę. Najpierw rozmawiasz z nim o pomyśle (gatunek, brzmienie, tekst, tempo, tonacja, długość), a potem dotykasz **Przygotuj projekt**: asystent układa kompletny projekt utworu — tytuł, opis stylu (caption zawsze po angielsku), tekst z tagami sekcji, język wokalu, tempo, tonację, metrum i długość — który możesz poprawić w edytowalnym podglądzie. **Zatwierdź** przenosi pola do formularza **Twórz** i przełącza na tę zakładkę, ale nie generuje utworu: generowanie startuje dopiero po dotknięciu **Generuj**, jak w trybie ręcznym. Tytuł nie ma pola na karcie Twórz, więc zostaje zapisany z projektem i pokazany w komunikacie.

Tryby tekstu projektu:

- **Własny tekst** — wklejasz swój tekst, a asystent ma go przepisać słowo w słowo (wolno mu dodać tagi sekcji) i dobrać resztę. Po przygotowaniu aplikacja porównuje słowa i ostrzega w podglądzie, jeśli tekst się zmienił; możesz go wtedy poprawić ręcznie albo przygotować projekt jeszcze raz.
- **Generowany po polsku / po angielsku** — asystent pisze nowy tekst w wybranym języku.
- **Instrumentalny** — utwór bez wokalu, sam opis stylu i metadane.

Projekt powstaje przy niskiej temperaturze i gramatyce JSON, która wymusza kształt odpowiedzi; gdy wynik mimo to ma błędy walidacji, asystent dostaje jedną ponowną próbę z komunikatem o błędzie, a błędy, które zostaną, pokazuje podgląd do ręcznej poprawki. Surowy JSON nigdy nie pokazuje się w czacie — podczas przygotowania widać tylko postęp.

Historia rozmowy zapisuje się lokalnie w pamięci aplikacji (`filesDir/assistant/chat.json`), więc przetrwa zwolnienie modelu i restart aplikacji; **Nowa rozmowa** kasuje ją razem z przygotowanym projektem. Zatwierdzony projekt zapisuje się obok jako `project.json`. Kontekst modelu to 4096 tokenów razem z bazą wiedzy o zasadach ACE-Step (caption po angielsku, tagi sekcji, metadane), więc odpowiedź czatu ma najwyżej 768 tokenów, a starsze tury długiej rozmowy są przycinane z komunikatem na karcie. **Przerwij** zostawia częściową odpowiedź oznaczoną jako przerwana, **Ponów** generuje ostatnią odpowiedź jeszcze raz.

**Prywatność:** asystent działa w całości na telefonie. Rozmowa, własny tekst i projekt nie są nigdzie wysyłane; internet jest potrzebny tylko do pobrania modelu. Log asystenta (zakładka Modele) może zawierać fragmenty rozmowy, więc uważaj, komu go udostępniasz.

### Modele asystenta

Wybór modelu jest ręczny z listy na karcie Asystent i jest zapamiętywany; nie ma automatycznego doboru według języka rozmowy. **Qwen3-4B jest pierwszy i domyślny**, Bielik-4.5B to polska alternatywa. Oba pobierane są tylko na żądanie z przypiętych rewizji na Hugging Face i sprawdzane po SHA-256 jak modele muzyczne:

| Model | Rozmiar | Źródło | Licencja |
|---|---|---|---|
| Qwen3-4B-Instruct-2507 Q8_0 (domyślny) | 4,28 GB | [unsloth/Qwen3-4B-Instruct-2507-GGUF](https://huggingface.co/unsloth/Qwen3-4B-Instruct-2507-GGUF) | Apache 2.0 |
| Bielik-4.5B-v3.0-Instruct Q8_0 (polski) | 5,06 GB | [speakleash/Bielik-4.5B-v3.0-Instruct-GGUF](https://huggingface.co/speakleash/Bielik-4.5B-v3.0-Instruct-GGUF) | Apache 2.0 |

Pliki trafiają do folderu `Modele/LLM` w pamięci telefonu (osobno od `Modele/Music`) i zostają po odinstalowaniu aplikacji; można je też wgrać ręcznie pod tymi samymi nazwami, a aplikacja zweryfikuje sumę bez pobierania. Na układzie innym niż SM8845 pobranie wymaga potwierdzenia „Pobierz mimo to”, bo backend NPU tam nie ruszy i zostaje GPU albo CPU. Model wczytuje się sam przy pierwszej wiadomości albo projekcie; ręcznie służą do tego przyciski **Załaduj** i **Zwolnij**, a backend i RAM widać na karcie, statystyki ostatniego generowania (z kopiowaniem) w zwijanej sekcji **Diagnostyka**.

Asystent działa w osobnym procesie (`:assistant`, osobny upstream llama.cpp z backendem ggml-hexagon), a arbiter pilnuje, żeby naraz działał tylko jeden silnik: załadowanie asystenta zwalnia silnik muzyczny, a generowanie piosenki zwalnia asystenta, bo oba dzielą NPU i RAM. Zatwierdzenie projektu też zwalnia model asystenta. Przed wczytaniem aplikacja sprawdza, czy w wolnym RAM-ie zmieszczą się wagi, cache KV i margines na system.

### Co przetestować na telefonie

1. Wyślij wiadomość w czacie na Qwen3-4B: model ma się wczytać sam, odpowiedź streamować do bąbelka, a po zwolnieniu modelu i restarcie aplikacji historia ma zostać.
2. Przygotuj projekt w każdym trybie tekstu; przy własnym tekście sprawdź, czy słowa zostały zachowane (albo czy ostrzeżenie w podglądzie mówi prawdę).
3. Popraw pole w podglądzie tak, żeby powstał błąd walidacji (np. długość 5 s), i sprawdź komunikat oraz zablokowane **Zatwierdź**; potem zatwierdź poprawny projekt i sprawdź pola na karcie Twórz oraz brak automatycznego generowania.
4. Sprawdź **Przerwij** w trakcie pisania i przygotowania projektu, **Ponów**, **Nowa rozmowa** oraz przejście do generowania piosenki zaraz po zatwierdzeniu projektu (arbiter ma zwolnić asystenta sam).
5. Powtórz czat i projekt na Bieliku-4.5B; zwróć uwagę, czy odpowiedź jest po polsku i czy model kończy wypowiedź, zamiast pisać w kółko. Statystyki porównasz w sekcji **Diagnostyka**.

### Ograniczenia asystenta

- Kontekst to 4096 tokenów dla obu modeli; dłuższe rozmowy tracą starsze tury (z komunikatem), a bardzo długi własny tekst może nie zmieścić się w projekcie razem z bazą wiedzy.
- Projekt to propozycja małego modelu: caption, tekst i metadane warto przeczytać w podglądzie, zwłaszcza polski tekst generowany przez asystenta. Tryb „Z opisu” na karcie Twórz zostaje bez zmian.
- Szablon czatu Bielika jest przyjęty jako ChatML i wymaga potwierdzenia w dokumentacji modelu; śmieci na początku odpowiedzi albo brak końca wypowiedzi to pierwsze miejsce do sprawdzenia.
- NPU nie jest zweryfikowane w CI: GitHub Actions buduje biblioteki, sprawdza format statystyk i logikę czatu/projektu na atrapie silnika, ale nie pobiera modelu 4,28 GB i nie ma Hexagona, więc prawdziwe generowanie potwierdza dopiero test na telefonie.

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
UI (Compose)  ──Messenger──>  AssistantService (osobny proces :assistant)
                                └─ libassistant_jni.so ─ llama.cpp (osobny upstream)
                                     └─ ggml ─ libassistant-ggml-hexagon.so ─ FastRPC ─ libggml-htp-llm-v81.so (na DSP)
```

Arbiter w UI pilnuje, żeby naraz działał tylko jeden z tych procesów: drugi jest zwalniany i czekamy na jego koniec, zanim pierwszy ruszy.

- Silnik: [qvac-fabric-speech.cpp](https://github.com/tetherto/qvac-fabric-speech.cpp) (MIT), port [acestep.cpp](https://github.com/ServeurpersoCom/acestep.cpp). Na NPU liczą się wszystkie etapy: model językowy, kodery, DiT i VAE.
- Silnik działa w osobnym procesie, bo błąd DSP kończy się w ggml przez `abort()`.
- Modele: [Serveurperso/ACE-Step-1.5-GGUF](https://huggingface.co/Serveurperso/ACE-Step-1.5-GGUF), przypięte do konkretnej rewizji i sprawdzane po SHA-256. NPU nie obsługuje wariantów `Q4_K_M`, `Q5_K_M` ani `Q6_K`, dlatego używamy `Q8_0`.
- Wersje silnika i ggml są w `native/versions.env`. Muszą do siebie pasować, więc zmieniaj je razem.

## Budowanie

Wszystko buduje GitHub Actions. Lokalnie biblioteki natywne buduje się w obrazie z Hexagon SDK:

```sh
scripts/fetch-sources.sh
docker run --rm -v "$PWD:/w" -w /w ghcr.io/snapdragon-toolchain/arm64-android:v0.7 scripts/build-native-android.sh
scripts/fetch-assistant-sources.sh
docker run --rm -v "$PWD:/w" -w /w ghcr.io/snapdragon-toolchain/arm64-android:v0.8 scripts/build-assistant-android.sh
./gradlew :app:assembleRelease
```

Asystent to osobny upstream llama.cpp z backendem ggml-hexagon; buduje się w obrazie v0.8, bo przypięta wersja wymaga nowszego Hexagon SDK i NDK niż silnik. Szczegóły, kontrakt JNI i izolacja bibliotek: [native/assistant/README.md](native/assistant/README.md).

**Podpis:** dodaj sekrety `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` i `KEY_PASSWORD` (te same co w AndroidBrama). Bez nich build w Actions się nie uda. Zmiana klucza wymaga odinstalowania aplikacji, a to usuwa piosenki (modele zostają).

**Wydanie:** podnieś `versionCode` i `versionName` i scal zmianę do `main`. Actions utworzy Release z APK, który aplikacja zaproponuje jako aktualizację. Jeśli w tym samym pushu zmienił się silnik natywny albo specyfikacje modeli, wydanie poczeka na test silnika na prawdziwych modelach (`verify-models.yml`); samo podbicie wersji go nie uruchamia.

Licencje: ta aplikacja, silnik, ggml i wagi ACE-Step 1.5 są na MIT (patrz [LICENSE](LICENSE)), Qwen3-Embedding oraz modele asystenta Qwen3-4B i Bielik-4.5B na Apache 2.0.
