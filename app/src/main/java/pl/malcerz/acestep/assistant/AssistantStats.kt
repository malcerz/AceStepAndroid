package pl.malcerz.acestep.assistant

/**
 * Statystyki asystenta z native/assistant/assistant_stats.h: linie "klucz=wartość".
 * Czysty Kotlin bez Androida, żeby dało się to przetestować jednostkowo.
 * Nieznane klucze są ignorowane, brakujące zostają zerami — format może rosnąć.
 */
data class AssistantStats(
    val devices: String = "",
    val loadMs: Double = 0.0,
    val ttftMs: Double = 0.0,
    val prefillTokPerSec: Double = 0.0,
    val decodeTokPerSec: Double = 0.0,
    val totalMs: Double = 0.0,
    val promptTokens: Long = 0,
    val generatedTokens: Long = 0,
    /** Linie logu ggml wspominające CPU od load; samo "CPU model buffer" występuje zawsze. */
    val cpuLogMentions: Long = 0,
    /** Z tego linie o operacjach przydzielonych CPU zamiast NPU (fallback). */
    val cpuFallbackMentions: Long = 0,
    val cancelled: Boolean = false,
)

/** Odpowiedź NativeAssistant.backendInfo: co faktycznie wczytano i na czym. */
data class AssistantBackendInfo(
    val devices: String = "",
    val model: String = "",
    val layers: Int = 0,
    val ctx: Int = 0,
    val loadMs: Double = 0.0,
    val availableDevices: String = "",
)

private fun parseKeyValues(raw: String): Map<String, String> =
    raw.lineSequence().mapNotNull { line ->
        val eq = line.indexOf('=')
        if (eq <= 0) null else line.substring(0, eq).trim() to line.substring(eq + 1).trim()
    }.toMap()

fun parseAssistantStats(raw: String): AssistantStats {
    val kv = parseKeyValues(raw)
    fun double(key: String) = kv[key]?.toDoubleOrNull() ?: 0.0
    fun long(key: String) = kv[key]?.toLongOrNull() ?: 0L
    return AssistantStats(
        devices = kv["devices"].orEmpty(),
        loadMs = double("loadMs"),
        ttftMs = double("ttftMs"),
        prefillTokPerSec = double("prefillTokPerSec"),
        decodeTokPerSec = double("decodeTokPerSec"),
        totalMs = double("totalMs"),
        promptTokens = long("promptTokens"),
        generatedTokens = long("generatedTokens"),
        cpuLogMentions = long("cpuLogMentions"),
        cpuFallbackMentions = long("cpuFallbackMentions"),
        cancelled = kv["cancelled"] == "1" || kv["cancelled"].equals("true", ignoreCase = true),
    )
}

fun parseAssistantBackendInfo(raw: String): AssistantBackendInfo {
    val kv = parseKeyValues(raw)
    return AssistantBackendInfo(
        devices = kv["devices"].orEmpty(),
        model = kv["model"].orEmpty(),
        layers = kv["layers"]?.toIntOrNull() ?: 0,
        ctx = kv["ctx"]?.toIntOrNull() ?: 0,
        loadMs = kv["loadMs"]?.toDoubleOrNull() ?: 0.0,
        availableDevices = kv["availableDevices"].orEmpty(),
    )
}
