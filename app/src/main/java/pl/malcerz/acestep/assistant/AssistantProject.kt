package pl.malcerz.acestep.assistant

import org.json.JSONException
import org.json.JSONObject
import pl.malcerz.acestep.data.Preset

/**
 * Projekt utworu przygotowany przez asystenta, gotowy do przeniesienia na kartę
 * Twórz. Pola odpowiadają metadanym ACE-Step (patrz Preset); wartości puste/0
 * znaczą "model muzyczny wybierze sam", poza [durationSec], które zawsze ma
 * konkretną wartość.
 */
data class AssistantProject(
    val title: String = "",
    /** Opis stylu, zawsze po angielsku. */
    val caption: String = "",
    /** Tekst piosenki z tagami sekcji; pusty dla utworu instrumentalnego. */
    val lyrics: String = "",
    /** Kod języka wokalu, np. "pl"/"en"; pusty = auto. */
    val vocalLanguage: String = "",
    /** Tempo 30..300; 0 = auto. */
    val bpm: Int = 0,
    /** Tonacja w formacie "C major"/"A minor"; pusta = auto. */
    val keyscale: String = "",
    /** Metrum "2"/"3"/"4"/"6"; puste = auto. */
    val timeSignature: String = "",
    /** Długość utworu w sekundach, 10..240. */
    val durationSec: Int = DEFAULT_DURATION_SEC,
    val instrumental: Boolean = false,
) {
    /** Błędy walidacji po polsku, do pokazania użytkownikowi; pusta lista = projekt poprawny. */
    fun validationErrors(): List<String> = buildList {
        if (caption.isBlank()) add("Brak opisu stylu (caption).")
        if (!instrumental && lyrics.isBlank()) {
            add("Brak tekstu piosenki (lyrics) przy utworze wokalnym.")
        }
        if (bpm != 0 && bpm !in 30..300) {
            add("Tempo (bpm) musi być 0 (auto) albo w zakresie 30–300.")
        }
        if (durationSec !in 10..240) {
            add("Długość utworu musi być w zakresie 10–240 s.")
        }
        if (vocalLanguage.isNotEmpty() &&
            !(vocalLanguage.length in 2..3 && vocalLanguage.all { it.isLetter() })
        ) {
            add("Język wokalu musi być kodem 2–3 liter (np. pl, en) albo pusty.")
        }
        if (timeSignature.isNotEmpty() && timeSignature !in setOf("2", "3", "4", "6")) {
            add("Metrum musi być 2, 3, 4, 6 albo puste (auto).")
        }
        if (keyscale.isNotEmpty() && Preset.normalizeKey(keyscale) != keyscale) {
            add("Tonacja musi mieć format „C major” / „A minor” albo być pusta (auto).")
        }
    }

    companion object {
        const val DEFAULT_DURATION_SEC = 180

        /** Limit odpowiedzi modelu dla projektu (JSON z tekstem piosenki bywa długi). */
        const val MAX_TOKENS = 1024
    }
}

/** Wynik parsowania odpowiedzi modelu na [AssistantProject]. */
sealed interface ProjectParseResult {
    /** JSON odczytany; [errors] to walidacja projektu (pusta = gotowy do użycia). */
    data class Ok(val project: AssistantProject, val errors: List<String>) : ProjectParseResult

    /** W odpowiedzi nie ma czytelnego obiektu JSON; [message] po polsku, do UI/logu. */
    data class Failed(val message: String) : ProjectParseResult
}

/**
 * Gramatyka GBNF i parser JSON-a projektu. Gramatyka wymusza na modelu dokładnie
 * ten schemat (kolejność pól jak w [AssistantProject]), więc parser jest głównie
 * zabezpieczeniem na wypadek generowania bez gramatyki albo jej obejścia:
 * wyciąga obiekt z płotków ```json i tekstu wokół oraz naprawia typowe błędy.
 */
object AssistantProjectJson {
    /**
     * GBNF dla llama_sampler_init_grammar (root "root"). Zakresy bpm (0 albo
     * 30..300), durationSec (10..240), metrum, tonacji i kodu języka są wpisane
     * w gramatykę, więc model nie może wygenerować wartości spoza nich.
     */
    val GRAMMAR: String = """
        root ::= ws "{" ws
          "\"title\"" ws ":" ws string "," ws
          "\"caption\"" ws ":" ws string "," ws
          "\"lyrics\"" ws ":" ws string "," ws
          "\"vocalLanguage\"" ws ":" ws language "," ws
          "\"bpm\"" ws ":" ws bpm "," ws
          "\"keyscale\"" ws ":" ws keyscale "," ws
          "\"timeSignature\"" ws ":" ws timesignature "," ws
          "\"durationSec\"" ws ":" ws duration "," ws
          "\"instrumental\"" ws ":" ws boolean
          ws "}" ws
        ws ::= [ \t\n]*
        string ::= "\"" (
          [^"\\\x7F\x00-\x1F] |
          "\\" (["\\bfnrt/] | "u" [0-9a-fA-F] [0-9a-fA-F] [0-9a-fA-F] [0-9a-fA-F])
        )* "\""
        language ::= "\"" ([a-z] [a-z] [a-z]?)? "\""
        bpm ::= "0" | [3-9] [0-9] | [12] [0-9] [0-9] | "300"
        keyscale ::= "\"" ([A-G] [#b]? " " ("major" | "minor"))? "\""
        timesignature ::= "\"2\"" | "\"3\"" | "\"4\"" | "\"6\"" | "\"\""
        duration ::= [1-9] [0-9] | "1" [0-9] [0-9] | "2" [0-3] [0-9] | "240"
        boolean ::= "true" | "false"
    """.trimIndent()

    /**
     * Parsuje odpowiedź modelu. Brakujące pola dostają wartości domyślne
     * [AssistantProject], bpm/duration przyjmowane są też jako napisy i liczby
     * zmiennoprzecinkowe, tonacja jest normalizowana jak w Preset, a metrum
     * "4/4" skracane do "4". Wartości spoza zakresów nie są po cichu poprawiane —
     * zgłasza je walidacja w [ProjectParseResult.Ok.errors].
     */
    fun parse(raw: String): ProjectParseResult {
        val jsonText = extractObject(raw)
            ?: return ProjectParseResult.Failed("Odpowiedź asystenta nie zawiera obiektu JSON projektu.")
        val json = parseObject(jsonText)
            ?: return ProjectParseResult.Failed("Nie udało się odczytać JSON-a projektu z odpowiedzi asystenta.")

        fun text(vararg names: String): String = names.firstNotNullOfOrNull { name ->
            if (json.isNull(name)) null
            else (json.opt(name) as? String)?.trim()?.takeIf { it.isNotEmpty() }
        }.orEmpty()

        fun number(vararg names: String): Double? = names.firstNotNullOfOrNull { name ->
            when (val value = if (json.isNull(name)) null else json.opt(name)) {
                is Number -> value.toDouble().takeIf(Double::isFinite)
                is String -> value.trim().replace(',', '.').toDoubleOrNull()?.takeIf(Double::isFinite)
                else -> null
            }
        }

        fun bool(vararg names: String): Boolean = names.firstNotNullOfOrNull { name ->
            when (val value = if (json.isNull(name)) null else json.opt(name)) {
                is Boolean -> value
                is String -> when (value.trim().lowercase()) {
                    "true", "1", "tak" -> true
                    "false", "0", "nie" -> false
                    else -> null
                }
                is Number -> value.toInt() != 0
                else -> null
            }
        } ?: false

        var lyrics = text("lyrics")
        var instrumental = bool("instrumental")
        if (lyrics.equals("[Instrumental]", ignoreCase = true)) {
            // Jak w Preset: sam tag [Instrumental] znaczy utwór bez wokalu.
            instrumental = true
            lyrics = ""
        }

        val project = AssistantProject(
            title = text("title"),
            caption = text("caption", "prompt"),
            lyrics = lyrics,
            vocalLanguage = normalizeLanguage(text("vocalLanguage", "vocal_language", "language")),
            bpm = number("bpm")?.let { kotlin.math.round(it).toInt() } ?: 0,
            keyscale = Preset.normalizeKey(text("keyscale", "key_scale", "key")),
            timeSignature = text("timeSignature", "timesignature", "time_signature")
                .substringBefore('/').substringBefore('.').trim()
                .takeIf { it in setOf("2", "3", "4", "6") }.orEmpty(),
            durationSec = number("durationSec", "duration", "durationSeconds")
                ?.let { kotlin.math.round(it).toInt() }
                ?: AssistantProject.DEFAULT_DURATION_SEC,
            instrumental = instrumental,
        )
        return ProjectParseResult.Ok(project, project.validationErrors())
    }

    private fun normalizeLanguage(raw: String): String =
        when (val language = raw.trim().lowercase()) {
            "", "unknown", "auto" -> ""
            "polish", "polski", "pol" -> "pl"
            "english", "angielski", "eng" -> "en"
            else -> language
        }

    /**
     * Pierwszy zbilansowany obiekt {...} w tekście, z pominięciem nawiasów
     * w napisach; usuwa płotki ```json i komentarze wokół. Null, gdy obiektu
     * nie ma albo jest niedomknięty (np. ucięta odpowiedź).
     */
    private fun extractObject(raw: String): String? {
        val start = raw.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until raw.length) {
            val c = raw[i]
            when {
                escaped -> escaped = false
                inString && c == '\\' -> escaped = true
                c == '"' -> inString = !inString
                !inString && c == '{' -> depth++
                !inString && c == '}' -> if (--depth == 0) return raw.substring(start, i + 1)
            }
        }
        return null
    }

    private fun parseObject(text: String): JSONObject? {
        try {
            return JSONObject(text)
        } catch (_: JSONException) {
            // Typowy błąd modelu: przecinek przed zamykającym nawiasem.
        }
        return try {
            JSONObject(removeTrailingCommas(text))
        } catch (_: JSONException) {
            null
        }
    }

    /** Usuwa przecinki stojące bezpośrednio przed } albo ] (poza napisami). */
    private fun removeTrailingCommas(text: String): String {
        val out = StringBuilder(text.length)
        var inString = false
        var escaped = false
        for (i in text.indices) {
            val c = text[i]
            when {
                escaped -> escaped = false
                inString && c == '\\' -> escaped = true
                c == '"' -> inString = !inString
                !inString && c == ',' -> {
                    val next = (i + 1 until text.length).firstOrNull { !text[it].isWhitespace() }
                    if (next != null && (text[next] == '}' || text[next] == ']')) continue
                }
            }
            out.append(c)
        }
        return out.toString()
    }
}

/** Skrót do [AssistantProjectJson.parse]. */
fun parseProject(raw: String): ProjectParseResult = AssistantProjectJson.parse(raw)

/**
 * Czy tekst projektu zachowuje słowa własnego tekstu użytkownika (tryb OWN):
 * porównuje sekwencje słów po usunięciu tagów sekcji [...] z obu stron, bez
 * względu na wielkość liter i interpunkcję na brzegach słów. Dodane tagi
 * i podział na linie są więc dozwolone, zmienione/dopisane/usunięte słowa nie.
 * Pusty własny tekst jest zachowany tylko przy pustym tekście projektu —
 * dopisanie słów do pustego tekstu użytkownika to też zmiana.
 */
fun ownLyricsPreserved(ownLyrics: String, projectLyrics: String): Boolean =
    lyricWords(ownLyrics) == lyricWords(projectLyrics)

private val SECTION_TAG = Regex("""\[[^\]]*]""")

private fun lyricWords(lyrics: String): List<String> =
    SECTION_TAG.replace(lyrics, " ")
        .split(Regex("""\s+"""))
        .map { word ->
            word.trim { !it.isLetterOrDigit() }.lowercase()
        }
        .filter { it.isNotEmpty() }
