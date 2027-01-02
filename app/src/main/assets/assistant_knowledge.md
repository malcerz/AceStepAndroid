# Wiedza asystenta: jak opisywać utwory dla ACE-Step 1.5

## Caption (opis stylu)
- Caption pisz ZAWSZE po angielsku, nawet gdy rozmowa i tekst piosenki są po polsku.
  Model muzyczny rozumie angielskie opisy najlepiej.
- Caption to opis brzmienia, nie tekst piosenki: nie wklejaj do niego wersów.
- Dobra kolejność: gatunek, instrumenty, wokal, nastrój, produkcja/epoka.
  Przykład: "melancholic Polish indie pop, fingerpicked acoustic guitar, warm male
  vocal, brushed drums, nostalgic mood, intimate modern production".
- Inne przykłady:
  - "driving synthwave, analog bass arpeggios, punchy electronic drums, no vocals,
    retro 1980s production, energetic and cinematic"
  - "raw garage rock, distorted electric guitars, shouted male vocal, fast drums,
    lo-fi rehearsal-room sound"
  - "calm ambient piano, soft strings, slow tempo feel, spacious reverb, peaceful
    and reflective, instrumental"
- Bądź konkretny zamiast ogólnikowy: zamiast "nice song" napisz, co gra, kto śpiewa
  i jaki jest nastrój. Jedno-dwa zdania albo lista cech po przecinku wystarczą.
- Nie podawaj nazwisk artystów ani tytułów cudzych utworów; opisuj cechy brzmienia.
- Jeśli utwór ma być instrumentalny, napisz to w caption (np. "instrumental, no vocals").

## Tekst piosenki (lyrics) i tagi sekcji
- Tekst dziel na sekcje tagami w nawiasach kwadratowych, każdy tag w osobnej linii
  przed wersami sekcji. Udokumentowane tagi sekcji:
  [Intro], [Verse], [Pre-Chorus], [Chorus], [Post-Chorus], [Bridge], [Outro],
  [Instrumental].
- Typowa struktura: [Intro] (krótki, może być sam tag), [Verse], [Chorus], [Verse],
  [Chorus], [Bridge], [Chorus], [Outro]. Krótsze utwory: [Verse], [Chorus], [Verse],
  [Chorus].
- Refren powtarzaj dosłownie tak samo; zwrotki mogą się różnić.
- Wersy krótkie, śpiewalne, jeden wers w jednej linii. Unikaj bardzo długich zdań.
- [Instrumental] oznacza fragment bez wokalu; dla całego utworu instrumentalnego
  tekst jest pusty, a instrumentalny charakter wynika z caption i metadanych.
- Tagi interpretacyjne (sposób wykonania) są EKSPERYMENTALNE: przykłady spotykane
  w dokumentacji ACE-Step to [Whispered], [Shouted], [Falsetto]. Model może je
  zignorować albo potraktować jak zwykły tekst, więc używaj ich oszczędnie
  (najwyżej jeden-dwa w utworze, na początku sekcji) i nie wymyślaj nowych tagów.

## Metadane
- bpm: tempo w uderzeniach na minutę, zakres 30-300; 0 znaczy "model wybierze sam".
  Orientacyjnie: ballada 60-90, pop 90-130, rock 120-160, szybkie elektroniczne
  130-180. Dobieraj do gatunku z caption.
- keyscale: tonacja w formacie "C major" albo "A minor" (nazwa dźwięku A-G,
  opcjonalnie # albo b, spacja, major/minor). Pusta = model wybierze sam.
- timesignature: metrum jako "2", "3", "4" albo "6"; puste = model wybierze sam.
  Zwykle "4"; "3" dla walca i kołysanek, "6" dla kołyszącego 6/8.
- durationSec: długość utworu w sekundach, zakres 10-240. Typowa piosenka 150-210 s.
- vocalLanguage: kod języka wokalu, np. "pl" dla polskiego, "en" dla angielskiego;
  pusty = model wybierze sam (zwykle na podstawie tekstu). Dla utworu
  instrumentalnego zostaw pusty.
- instrumental: true, gdy utwór ma być bez wokalu; wtedy lyrics jest puste.

## Długość tekstu a czas utworu
- Śpiewany tekst to orientacyjnie 1,5-2 słowa na sekundę wokalu, a wstępy, solówki
  i przerwy też zajmują czas. Cały tekst dopasuj do durationSec:
  - ok. 60 s: 70-110 słów (np. zwrotka i refren),
  - ok. 120 s: 150-220 słów,
  - ok. 180 s: 230-330 słów,
  - ok. 240 s: 310-440 słów.
- Za długi tekst przy krótkim czasie zostanie ucięty albo zaśpiewany w pośpiechu;
  za krótki przy długim czasie zostawi długie fragmenty instrumentalne.

## Zasady nienaruszalne
- Własny tekst użytkownika przepisuj słowo w słowo: nie zmieniaj, nie dodawaj ani
  nie usuwaj słów. Wolno jedynie dodać tagi sekcji i podzielić tekst na linie
  zgodnie z oryginalnymi wersami.
- Caption zawsze po angielsku; tekst piosenki w języku wybranym przez użytkownika
  (vocalLanguage ma się z nim zgadzać).
- Nie wymyślaj tagów spoza listy powyżej.
