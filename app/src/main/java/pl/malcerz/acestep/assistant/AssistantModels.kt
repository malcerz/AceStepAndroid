package pl.malcerz.acestep.assistant

import pl.malcerz.acestep.data.ModelStore

/** Szablon czatu modelu; prompt buduje [AssistantPrompt] i wysyła gotowy tekst do JNI. */
enum class ChatTemplate {
    /** <|im_start|>system/user/assistant<|im_end|> (Qwen3, Bielik — patrz TODO przy Bieliku). */
    CHATML,
}

/** Domyślne próbki modelu; topK <= 0 wyłącza top-k po stronie natywnej. */
data class AssistantSampling(val temperature: Float, val topP: Float, val topK: Int)

/**
 * Model asystenta do wyboru w UI. Plik leży w Modele/LLM, pobierany tylko na żądanie
 * przez DownloadService (postęp, wznawianie i SHA-256 jak modele muzyczne).
 * [kvBytesPerToken] służy strażnikowi RAM przed load: cache KV rośnie z kontekstem.
 */
data class AssistantModel(
    val id: String,
    val label: String,
    val note: String,
    val license: String,
    val spec: ModelStore.Spec,
    val chatTemplate: ChatTemplate,
    val defaultCtx: Int,
    val sampling: AssistantSampling,
    val kvBytesPerToken: Long,
)

object AssistantModels {
    /** Qwen3-4B: 36 warstw × 8 głów KV × 128 × K+V × F16 = 144 KiB na token kontekstu. */
    private const val KV_144_KIB = 144L * 1024

    val QWEN3_4B = AssistantModel(
        id = "qwen3-4b-instruct-2507-q8_0",
        label = "Qwen3-4B-Instruct-2507 Q8_0",
        note = "Domyślny; szybki, dobry polski i angielski caption, kontekst 4096",
        license = "Apache-2.0",
        spec = ModelStore.Spec(
            fileName = "Qwen3-4B-Instruct-2507-Q8_0.gguf",
            label = "Qwen3-4B-Instruct-2507 Q8_0",
            bytes = 4_280_405_600L,
            sha256 = "391c1e410fd9f4cf2de2b510273b56a84c19ce18f4fa3bfb3774031dac4ef068",
            folder = ModelStore.LLM_FOLDER,
            downloadUrl = "https://huggingface.co/unsloth/Qwen3-4B-Instruct-2507-GGUF/resolve/" +
                "a06e946bb6b655725eafa393f4a9745d460374c9/Qwen3-4B-Instruct-2507-Q8_0.gguf",
        ),
        chatTemplate = ChatTemplate.CHATML,
        defaultCtx = 4096,
        // Zalecenia Qwen3 dla trybu bez myślenia (Instruct-2507 nie ma trybu thinking).
        sampling = AssistantSampling(temperature = 0.7f, topP = 0.8f, topK = 20),
        kvBytesPerToken = KV_144_KIB,
    )

    val BIELIK_45B = AssistantModel(
        id = "bielik-4.5b-v3.0-instruct-q8_0",
        label = "Bielik-4.5B-v3.0-Instruct Q8_0",
        note = "Polski model (architektura llama, słownik ~32k), kontekst do 8192",
        license = "Apache-2.0",
        spec = ModelStore.Spec(
            fileName = "Bielik-4.5B-v3.0-Instruct.Q8_0.gguf",
            label = "Bielik-4.5B-v3.0-Instruct Q8_0",
            bytes = 5_061_215_424L,
            sha256 = "77eafc61197b394566939c7963c66861bb284eec6b183c56f5e531116b724aa6",
            folder = ModelStore.LLM_FOLDER,
            downloadUrl = "https://huggingface.co/speakleash/Bielik-4.5B-v3.0-Instruct-GGUF/resolve/" +
                "f9b3ef0abcc8c37136800c6c66b46d8d9ea60830/Bielik-4.5B-v3.0-Instruct.Q8_0.gguf",
        ),
        // TODO: potwierdzić szablon czatu Bielika w dokumentacji modelu (tokenizer_config /
        // chat_template w repozytorium speakleash). Z pamięci format jest ChatML-owy
        // (<|im_start|>/<|im_end|>), więc spike używa CHATML; jeśli odpowiedź będzie
        // zaczynać się od śmieci albo model nie będzie kończył, to pierwsze miejsce do sprawdzenia.
        chatTemplate = ChatTemplate.CHATML,
        defaultCtx = 4096,
        // Temperatura z dokumentacji zadania; topP zachowawcze, top-k wyłączone.
        sampling = AssistantSampling(temperature = 0.7f, topP = 0.9f, topK = 0),
        // TODO: rozmiar KV Bielika nie jest tu wyliczony z architektury; 144 KiB/token
        // to oszacowanie jak dla Qwena, strażnik RAM ma dodatkowy margines.
        kvBytesPerToken = KV_144_KIB,
    )

    val ALL = listOf(QWEN3_4B, BIELIK_45B)

    fun byId(id: String?): AssistantModel = ALL.firstOrNull { it.id == id } ?: QWEN3_4B
}
