package pl.malcerz.acestep.assistant

import android.os.Bundle

/** Komunikaty Messengera między procesem UI a procesem asystenta (":assistant"). */
object AssistantMsg {
    const val REGISTER = 1
    const val LOAD = 2
    const val GENERATE = 3
    const val CANCEL = 4
    const val RELEASE = 5
    const val STATS = 6

    const val HELLO = 10
    const val LOADED = 11
    const val TOKEN = 12
    const val DONE = 13
    const val CANCELLED = 14
    const val FAILED = 15
    const val RELEASED = 16
    const val STATS_RESULT = 17
    /** Podpięcie do trwającego wczytywania modelu (odpowiedź na REGISTER). */
    const val LOADING = 18

    /** Każda wiadomość od asystenta niesie PID jego procesu. */
    const val PID = "pid"
    const val KILLED = "killed"

    /**
     * Numer bieżącego wiązania UI z usługą, jak Msg.TOKEN silnika muzycznego: klient
     * wysyła go w REGISTER, usługa odsyła w każdej odpowiedzi, a spóźnione wiadomości
     * z poprzedniego wiązania klient ignoruje.
     */
    const val BINDING = "token"

    /** Klucze Bundle odpowiedzi. */
    const val MODEL_ID = "modelId"
    const val BACKEND_INFO = "backendInfo"
    const val STATS_TEXT = "stats"
    const val TEXT = "text"
    /** Kawałek streamingu TOKEN jako ByteArray UTF-8 (może dzielić znak). */
    const val PIECE = "piece"
    const val ERROR = "error"
    /** TOKEN z całą odpowiedzią od początku (podpięcie do trwającego generowania). */
    const val REPLACE = "replace"
    const val GENERATING = "generating"
}

/** Wczytanie modelu; zmiana któregokolwiek pola wymaga nowego procesu (urządzenia HTP). */
data class AssistantLoadRequest(
    val modelId: String,
    val modelPath: String,
    val devices: String = DEFAULT_DEVICES,
    val nCtx: Int,
    val nThreads: Int = DEFAULT_THREADS,
) {
    val config get() = "$modelId/$devices/$nCtx/$nThreads"

    fun toBundle() = Bundle().apply {
        putString("modelId", modelId)
        putString("modelPath", modelPath)
        putString("devices", devices)
        putInt("nCtx", nCtx)
        putInt("nThreads", nThreads)
    }

    companion object {
        const val DEFAULT_DEVICES = "HTP0:0,HTP0:1"
        const val DEFAULT_THREADS = 4

        fun from(b: Bundle) = AssistantLoadRequest(
            modelId = b.getString("modelId").orEmpty(),
            modelPath = b.getString("modelPath").orEmpty(),
            devices = b.getString("devices") ?: DEFAULT_DEVICES,
            nCtx = b.getInt("nCtx"),
            nThreads = b.getInt("nThreads", DEFAULT_THREADS),
        )
    }
}

/** Jedno pytanie; [prompt] ma już szablon czatu modelu (patrz [AssistantPrompt]). */
data class AssistantGenerateRequest(
    val prompt: String,
    val maxTokens: Int = 512,
    val temperature: Float,
    val topP: Float,
    val topK: Int,
    /** Ujemny = losowy (klient losuje przed wysłaniem). */
    val seed: Long = -1,
    /**
     * Gramatyka GBNF wymuszająca kształt odpowiedzi (root "root"), np.
     * [AssistantProjectJson.GRAMMAR] dla projektu utworu; pusta = brak ograniczeń.
     */
    val grammar: String = "",
) {
    fun toBundle() = Bundle().apply {
        putString("prompt", prompt)
        putInt("maxTokens", maxTokens)
        putFloat("temperature", temperature)
        putFloat("topP", topP)
        putInt("topK", topK)
        putLong("seed", seed)
        putString("grammar", grammar)
    }

    companion object {
        fun from(b: Bundle) = AssistantGenerateRequest(
            prompt = b.getString("prompt").orEmpty(),
            maxTokens = b.getInt("maxTokens", 512),
            temperature = b.getFloat("temperature"),
            topP = b.getFloat("topP"),
            topK = b.getInt("topK"),
            seed = b.getLong("seed", -1),
            grammar = b.getString("grammar").orEmpty(),
        )
    }
}
