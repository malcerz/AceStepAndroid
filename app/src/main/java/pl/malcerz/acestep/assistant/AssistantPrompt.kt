package pl.malcerz.acestep.assistant

/** Tryb tekstu piosenki w projekcie utworu. */
enum class LyricsMode {
    /** Własny tekst użytkownika, przepisany słowo w słowo. */
    OWN,

    /** Tekst wymyślony przez asystenta, po polsku. */
    GENERATED_PL,

    /** Tekst wymyślony przez asystenta, po angielsku. */
    GENERATED_EN,

    /** Utwór bez wokalu. */
    INSTRUMENTAL,
}

/**
 * Budowanie promptu z szablonu czatu modelu. Czysty Kotlin: JNI dostaje gotowy tekst,
 * a tokeny specjalne rozpoznaje parse_special=true po stronie natywnej.
 *
 * Bazę wiedzy (assets/assistant_knowledge.md) wczytuje wywołujący i przekazuje
 * jej treść do [chatSystem]/[buildProject] — ten obiekt nie dotyka Androida.
 */
object AssistantPrompt {
    const val SYSTEM_PL =
        "Jesteś asystentem muzycznym w aplikacji Ace-Step na telefonie. Pomagasz wymyślać " +
            "piosenki: opisy stylu, teksty, tempo i tonację. Odpowiadaj po polsku, konkretnie " +
            "i krótko, chyba że użytkownik poprosi o więcej."

    /**
     * Znacznik zadania projektowego w prompcie; atrapa silnika
     * (native/stub/assistant_stub_jni.cpp) po nim rozpoznaje, że ma zwrócić
     * przykładowy JSON projektu. Zmiana wymaga zmiany też w atrapie.
     */
    const val PROJECT_MARKER = "PROJEKT_JSON"

    /**
     * Budżet tokenów na historię rozmowy dołączaną do promptu projektu.
     * Mniejszy niż w czacie, bo prompt projektu niesie jeszcze bazę wiedzy
     * (~1400 tokenów estymacji), instrukcję JSON i (w trybie OWN) tekst
     * użytkownika, a odpowiedź rezerwuje [AssistantProject.MAX_TOKENS]
     * z kontekstu 4096. Przy długim własnym tekście przytnij historię mocniej:
     * AssistantChat.estimateTokens(prompt) + MAX_TOKENS ma być <= 4096.
     */
    const val PROJECT_HISTORY_TOKEN_BUDGET = 900

    fun build(template: ChatTemplate, system: String, user: String): String = when (template) {
        ChatTemplate.CHATML -> buildString {
            append("<|im_start|>system\n").append(system.trim()).append("<|im_end|>\n")
            append("<|im_start|>user\n").append(user.trim()).append("<|im_end|>\n")
            append("<|im_start|>assistant\n")
        }
    }

    /** Prompt testowy spike'a: system asystenta muzycznego + pytanie użytkownika. */
    fun spike(model: AssistantModel, question: String): String =
        build(model.chatTemplate, SYSTEM_PL, question)

    /**
     * System prompt czatu: rola asystenta plus baza wiedzy. Pusta [knowledge]
     * (np. nie udało się wczytać assetu) daje samą rolę — czat działa dalej,
     * tylko bez zasad ACE-Step.
     */
    fun chatSystem(knowledge: String): String = buildString {
        append(SYSTEM_PL)
        append(
            " Pomagasz dopracować pomysł na utwór: gatunek i brzmienie, tekst, tempo, " +
                "tonację i długość. Gdy proponujesz opis stylu (caption), podawaj go po " +
                "angielsku. Trzymaj się zasad z bazy wiedzy poniżej i nie wymyślaj tagów " +
                "ani parametrów spoza niej.",
        )
        if (knowledge.isNotBlank()) {
            append("\n\n--- Baza wiedzy ---\n").append(knowledge.trim())
        }
    }

    /**
     * Wieloturowy prompt czatu. [messages] powinna być już przycięta do budżetu
     * ([AssistantChat.trim]) i kończyć się wiadomością użytkownika.
     */
    fun buildChat(template: ChatTemplate, system: String, messages: List<ChatMessage>): String =
        when (template) {
            ChatTemplate.CHATML -> buildString {
                if (system.isNotBlank()) {
                    append("<|im_start|>system\n").append(system.trim()).append("<|im_end|>\n")
                }
                for (message in messages) {
                    append("<|im_start|>").append(message.role.wire).append('\n')
                        .append(message.text.trim()).append("<|im_end|>\n")
                }
                append("<|im_start|>assistant\n")
            }
        }

    /** System prompt zadania projektowego: rola, zasady JSON-a i baza wiedzy. */
    fun projectSystem(knowledge: String): String = buildString {
        append(
            "Jesteś asystentem muzycznym w aplikacji Ace-Step na telefonie. " +
                "Zadanie: $PROJECT_MARKER — na podstawie rozmowy z użytkownikiem przygotuj " +
                "jeden kompletny projekt utworu i zwróć go wyłącznie jako obiekt JSON, " +
                "bez komentarzy, bez wyjaśnień i bez płotków ```. " +
                "Caption pisz zawsze po angielsku. Trzymaj się zasad z bazy wiedzy " +
                "i nie wymyślaj tagów ani parametrów spoza niej.",
        )
        if (knowledge.isNotBlank()) {
            append("\n\n--- Baza wiedzy ---\n").append(knowledge.trim())
        }
    }

    /**
     * Prompt projektu: osobny system ([projectSystem]) i jedna wiadomość user
     * z transkrypcją rozmowy, trybem tekstu i instrukcją JSON. Odpowiedź należy
     * generować z gramatyką [AssistantProjectJson.GRAMMAR] i limitem
     * [AssistantProject.MAX_TOKENS], a parsować przez [parseProject].
     * [messages] powinna być przycięta do [PROJECT_HISTORY_TOKEN_BUDGET];
     * [ownLyrics] jest używane tylko w trybie [LyricsMode.OWN].
     */
    fun buildProject(
        template: ChatTemplate,
        knowledge: String,
        messages: List<ChatMessage>,
        mode: LyricsMode,
        ownLyrics: String = "",
    ): String {
        val user = buildString {
            if (messages.isEmpty()) {
                append("Rozmowa: (brak wcześniejszej rozmowy)\n")
            } else {
                append("Rozmowa z użytkownikiem:\n")
                for (message in messages) {
                    append(if (message.role == ChatRole.USER) "Użytkownik: " else "Asystent: ")
                        .append(message.text.trim()).append('\n')
                }
            }
            append('\n').append(modeInstruction(mode, ownLyrics))
            append(
                "\n\nZwróć wyłącznie obiekt JSON o dokładnie tych polach, w tej kolejności:\n" +
                    "{\"title\": string, \"caption\": string, \"lyrics\": string, " +
                    "\"vocalLanguage\": string, \"bpm\": int, \"keyscale\": string, " +
                    "\"timeSignature\": string, \"durationSec\": int, \"instrumental\": boolean}\n" +
                    "Zasady pól: title to krótki tytuł utworu; caption to opis stylu po angielsku; " +
                    "lyrics to tekst z tagami sekcji, linie oddzielone znakiem \\n; " +
                    "vocalLanguage to kod języka wokalu (\"pl\", \"en\" albo \"\" = auto); " +
                    "bpm to tempo 30-300 albo 0 = auto; keyscale to tonacja \"C major\"/\"A minor\" " +
                    "albo \"\" = auto; timeSignature to \"2\", \"3\", \"4\", \"6\" albo \"\" = auto; " +
                    "durationSec to długość utworu 10-240 s dopasowana do ilości tekstu; " +
                    "instrumental to true tylko dla utworu bez wokalu.",
            )
        }
        return build(template, projectSystem(knowledge), user)
    }

    private fun modeInstruction(mode: LyricsMode, ownLyrics: String): String = when (mode) {
        LyricsMode.OWN ->
            "Tryb tekstu: własny tekst użytkownika. Przepisz go do pola lyrics słowo " +
                "w słowo — nie zmieniaj, nie dodawaj ani nie usuwaj żadnych słów. Wolno " +
                "Ci jedynie dodać tagi sekcji w nawiasach kwadratowych na początku sekcji " +
                "i zachować podział na linie. vocalLanguage dopasuj do języka tego tekstu, " +
                "a durationSec do jego długości. Tekst użytkownika:\n" +
                ownLyrics.trim()
        LyricsMode.GENERATED_PL ->
            "Tryb tekstu: napisz nowy tekst piosenki po polsku, z tagami sekcji; " +
                "vocalLanguage ustaw na \"pl\", a długość tekstu dopasuj do durationSec."
        LyricsMode.GENERATED_EN ->
            "Tryb tekstu: napisz nowy tekst piosenki po angielsku, z tagami sekcji; " +
                "vocalLanguage ustaw na \"en\", a długość tekstu dopasuj do durationSec."
        LyricsMode.INSTRUMENTAL ->
            "Tryb tekstu: utwór instrumentalny, bez wokalu. Ustaw instrumental na true, " +
                "lyrics na pusty napis, vocalLanguage na \"\", a w caption wyraźnie zaznacz, " +
                "że utwór jest instrumentalny."
    }
}
