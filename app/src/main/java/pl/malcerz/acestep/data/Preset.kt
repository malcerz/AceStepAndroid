package pl.malcerz.acestep.data

import org.json.JSONException
import org.json.JSONObject
import pl.malcerz.acestep.engine.GenerationRequest

/** Próbkowanie kompozytora; wartości domyślne jak w wersji komputerowej. */
data class LmSampling(
    val temperature: Double = 0.85,
    val topP: Double = 0.9,
    val topK: Int = 0,
    val cfgScale: Double = 2.0,
)

/**
 * Ustawienia utworu w formacie JSON wersji komputerowej ACE-Step 1.5: pola GenerationParams,
 * które zapisuje obok każdego utworu i wczytuje w load_metadata().
 */
data class Preset(
    val caption: String,
    val lyrics: String,
    val instrumental: Boolean,
    /** Pusty = niech model wybierze ("unknown" w JSON). */
    val language: String,
    val bpm: Int,
    val keyscale: String,
    /** "2", "3", "4", "6" albo puste. */
    val timesignature: String,
    /** 0 = nie podano. */
    val durationSeconds: Int,
    /** Ujemny = losowy. */
    val seed: Long,
    /** 0 = tyle, ile zaleca model. */
    val steps: Int = 0,
    val sampling: LmSampling = LmSampling(),
    /** Kompozycja zapisana przez kompozytor. Z nią powstaje ten sam utwór, a nie nowa wersja. */
    val audioCodes: List<Int> = emptyList(),
) {
    fun toJson(synth: Synth, composer: Composer): String = JSONObject()
        .put("task_type", "text2music")
        .put("caption", caption)
        .put("lyrics", if (instrumental) GenerationRequest.INSTRUMENTAL else lyrics)
        .put("instrumental", instrumental)
        .put("vocal_language", language.ifBlank { UNKNOWN })
        .put("bpm", if (bpm > 0) bpm else JSONObject.NULL)
        .put("keyscale", keyscale)
        .put("timesignature", timesignature)
        .put("duration", if (durationSeconds > 0) durationSeconds.toDouble() else -1.0)
        .put("seed", seed)
        .put("inference_steps", if (steps > 0) steps else synth.steps)
        .put("guidance_scale", 7.0)
        .put("shift", synth.shift)
        .put("infer_method", "ode")
        .put("thinking", true)
        .put("lm_temperature", sampling.temperature)
        .put("lm_cfg_scale", sampling.cfgScale)
        .put("lm_top_k", sampling.topK)
        .put("lm_top_p", sampling.topP)
        .put("lm_negative_prompt", "NO USER INPUT")
        // Telefon nie zmienia opisu podczas generowania, więc komputer też nie powinien.
        .put("use_cot_metas", true).put("use_cot_caption", false).put("use_cot_language", language.isBlank())
        .put("audio_codes", audioCodes.joinToString("") { "<|audio_code_$it|>" })
        .put("batch_size", 1)
        // Wersja komputerowa pomija nieznane pola.
        .put("acestep_android", JSONObject().put("dit", synth.label).put("lm", composer.label))
        .toString(2)

    companion object {
        private const val UNKNOWN = "unknown"
        private const val CODE_LIMIT = 64_000
        private val code = Regex("audio_code_(\\d+)")

        /** Czyta pliki z telefonu, pliki zapisane przez komputer i jego przykłady. */
        fun fromJson(text: String): Preset {
            val json = try {
                JSONObject(text.trim().removePrefix("\uFEFF"))
            } catch (_: JSONException) {
                throw IllegalArgumentException("To nie jest plik JSON z ustawieniami utworu.")
            }
            fun string(vararg names: String): String = names.firstNotNullOfOrNull { n ->
                if (json.isNull(n)) null else json.optString(n).takeIf { it.isNotBlank() && it != "N/A" }
            }.orEmpty()
            fun number(name: String): Double? = string(name).toDoubleOrNull()?.takeIf(Double::isFinite)

            val caption = string("caption", "prompt")
            val lyrics = string("lyrics")
            require(caption.isNotEmpty() || lyrics.isNotEmpty()) { "W tym pliku nie ma opisu ani tekstu utworu." }
            val task = string("task_type").ifEmpty { "text2music" }
            require(task == "text2music") { "To ustawienia zadania „$task”. Telefon obsługuje tylko tworzenie z opisu i tekstu." }

            val instrumental = json.optBoolean("instrumental") ||
                lyrics.trim().equals(GenerationRequest.INSTRUMENTAL, ignoreCase = true)
            val defaults = LmSampling()
            return Preset(
                caption = caption,
                lyrics = if (instrumental) "" else lyrics,
                instrumental = instrumental,
                language = string("vocal_language", "language").takeIf { it != UNKNOWN }.orEmpty(),
                bpm = number("bpm")?.toInt()?.takeIf { it in 30..300 } ?: 0,
                keyscale = normalizeKey(string("keyscale")),
                timesignature = string("timesignature").substringBefore('/').substringBefore('.')
                    .takeIf { it in setOf("2", "3", "4", "6") }.orEmpty(),
                durationSeconds = number("duration")?.toInt()?.coerceAtLeast(0) ?: 0,
                // Przy kilku wariantach komputer zapisuje seedy po przecinku.
                seed = string("seed").substringBefore(',').trim().toDoubleOrNull()?.toLong()?.takeIf { it in 0..0xFFFFFFFFL } ?: -1,
                steps = number("inference_steps")?.toInt()?.takeIf { it in 1..200 } ?: 0,
                sampling = LmSampling(
                    temperature = number("lm_temperature")?.takeIf { it in 0.0..2.0 } ?: defaults.temperature,
                    topP = number("lm_top_p")?.takeIf { it > 0.0 && it <= 1.0 } ?: defaults.topP,
                    topK = number("lm_top_k")?.toInt()?.coerceAtLeast(0) ?: defaults.topK,
                    cfgScale = number("lm_cfg_scale")?.takeIf { it in 1.0..10.0 } ?: defaults.cfgScale,
                ),
                audioCodes = code.findAll(string("audio_codes")).map { it.groupValues[1].toIntOrNull() ?: -1 }.toList()
                    .takeIf { codes -> codes.all { it in 0 until CODE_LIMIT } }.orEmpty(),
            )
        }

        /** "B♭ Major" -> "Bb major": tak zapisuje tonacje lista na karcie Twórz. */
        fun normalizeKey(key: String): String {
            val parts = key.trim().replace('♭', 'b').replace('♯', '#').split(Regex("\\s+"))
            if (parts.size != 2) return ""
            val mode = parts[1].lowercase()
            val note = parts[0].replaceFirstChar { it.uppercase() }
            return if (mode in setOf("major", "minor") && Regex("[A-G][#b]?").matches(note)) "$note $mode" else ""
        }
    }
}
