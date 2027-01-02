package pl.malcerz.acestep.assistant

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Rola wiadomości w rozmowie z asystentem; [wire] to nazwa w szablonie czatu i w pliku historii. */
enum class ChatRole(val wire: String) {
    USER("user"),
    ASSISTANT("assistant");

    companion object {
        fun fromWire(wire: String?): ChatRole? = entries.firstOrNull { it.wire == wire }
    }
}

/** Jedna wiadomość rozmowy; [atMs] to czas wysłania (epoch ms), do wyświetlania i porządkowania. */
data class ChatMessage(val role: ChatRole, val text: String, val atMs: Long)

/**
 * Historia rozmowy z asystentem: serializacja do pliku i przycinanie do budżetu
 * kontekstu. Czysty Kotlin (org.json jak w Preset), bez Androida — testowalne
 * w testach jednostkowych.
 *
 * Budżet: kontekst modelu to 4096 tokenów, odpowiedź czatu rezerwuje
 * [CHAT_MAX_TOKENS]. System prompt z bazą wiedzy liczy się osobno (wywołujący
 * odejmuje jego estymację, jeśli chce dokładniej), więc historia dostaje
 * [HISTORY_TOKEN_BUDGET] tokenów; reszta marginesu kryje system i niedokładność
 * estymacji.
 */
object AssistantChat {
    /** Maksymalna długość odpowiedzi w czacie (maxTokens żądania). */
    const val CHAT_MAX_TOKENS = 768

    /** Budżet tokenów na historię rozmowy w prompcie czatu (bez system promptu). */
    const val HISTORY_TOKEN_BUDGET = 2600

    /** Narzut szablonu czatu na wiadomość (<|im_start|>rola\n…<|im_end|>\n), w tokenach. */
    const val MESSAGE_OVERHEAD_TOKENS = 8

    /**
     * Konserwatywna estymacja liczby tokenów: 3 znaki na token. Polski tekst
     * tokenizuje się gorzej niż angielski, więc lepiej przeszacować niż
     * przepełnić kontekst 4096.
     */
    fun estimateTokens(text: String): Int = (text.length + 2) / 3

    fun estimateTokens(messages: List<ChatMessage>): Int =
        messages.sumOf { estimateTokens(it.text) + MESSAGE_OVERHEAD_TOKENS }

    /**
     * Budżet historii po odjęciu system promptu (z bazą wiedzy ~1400 tokenów
     * estymacji) i rezerwy na odpowiedź z kontekstu; nie więcej niż
     * [HISTORY_TOKEN_BUDGET]. Używaj tego zamiast gołej stałej, inaczej
     * system + historia + odpowiedź przekroczą kontekst 4096.
     */
    fun historyBudget(
        system: String,
        maxTokens: Int = CHAT_MAX_TOKENS,
        ctxTokens: Int = 4096,
    ): Int = (ctxTokens - maxTokens - estimateTokens(system) - MESSAGE_OVERHEAD_TOKENS)
        .coerceIn(0, HISTORY_TOKEN_BUDGET)

    /** Historia jako JSON do pliku: {"version":1,"messages":[{"role","text","atMs"},…]}. */
    fun serialize(messages: List<ChatMessage>): String {
        val array = JSONArray()
        for (message in messages) {
            array.put(
                JSONObject()
                    .put("role", message.role.wire)
                    .put("text", message.text)
                    .put("atMs", message.atMs),
            )
        }
        return JSONObject().put("version", 1).put("messages", array).toString()
    }

    /**
     * Czyta historię zapisaną przez [serialize] (przyjmuje też gołą tablicę
     * wiadomości). Uszkodzony plik (nie-JSON, zła struktura) daje pustą listę,
     * a pojedyncze wadliwe wpisy są pomijane — historia czatu nie może
     * wywracać aplikacji.
     */
    fun deserialize(raw: String?): List<ChatMessage> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = try {
            val trimmed = raw.trim()
            if (trimmed.startsWith("[")) {
                JSONArray(trimmed)
            } else {
                JSONObject(trimmed).optJSONArray("messages") ?: return emptyList()
            }
        } catch (_: JSONException) {
            return emptyList()
        }
        val messages = mutableListOf<ChatMessage>()
        for (i in 0 until array.length()) {
            val entry = array.optJSONObject(i) ?: continue
            val role = ChatRole.fromWire(entry.optString("role")) ?: continue
            if (!entry.has("text") || entry.isNull("text")) continue
            messages += ChatMessage(
                role = role,
                text = entry.optString("text"),
                atMs = entry.optLong("atMs", 0),
            )
        }
        return messages
    }

    /** Wynik przycinania: historia mieszcząca się w budżecie i liczba usuniętych tur. */
    data class TrimResult(val messages: List<ChatMessage>, val removedTurns: Int)

    /**
     * Przycina najstarsze tury (para user+assistant) tak, żeby estymacja historii
     * zmieściła się w [budgetTokens]. Ostatniej wiadomości użytkownika nigdy nie
     * usuwa (ani odpowiedzi po niej), nawet gdyby sama przekraczała budżet —
     * wtedy wynik jest ponad budżetem i to wywołujący decyduje, co dalej.
     * [TrimResult.removedTurns] liczy usunięte wiadomości użytkownika (tury);
     * osierocona wiadomość asystenta na początku nie jest turą.
     */
    fun trim(
        messages: List<ChatMessage>,
        budgetTokens: Int = HISTORY_TOKEN_BUDGET,
    ): TrimResult {
        val kept = messages.toMutableList()
        var removedTurns = 0
        while (estimateTokens(kept) > budgetTokens) {
            // Usuwać wolno tylko to, co jest przed ostatnią wiadomością użytkownika;
            // bez użytkownika chroniona jest ostatnia wiadomość.
            val lastUser = kept.indexOfLast { it.role == ChatRole.USER }
            val removable = if (lastUser >= 0) lastUser else kept.size - 1
            if (removable <= 0) break
            val first = kept[0]
            val pair = first.role == ChatRole.USER && removable >= 2 &&
                kept[1].role == ChatRole.ASSISTANT
            if (first.role == ChatRole.USER) removedTurns++
            repeat(if (pair) 2 else 1) { kept.removeAt(0) }
        }
        return TrimResult(kept.toList(), removedTurns)
    }
}
