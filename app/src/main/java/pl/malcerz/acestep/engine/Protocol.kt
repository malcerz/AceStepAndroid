package pl.malcerz.acestep.engine

import android.os.Bundle
import pl.malcerz.acestep.data.Composer
import pl.malcerz.acestep.data.LmSampling
import pl.malcerz.acestep.data.Synth

enum class Backend(val id: String, val label: String, val note: String) {
    NPU("hexagon", "NPU (Hexagon)", "Najszybszy, zalecany"),
    GPU("opencl", "GPU (Adreno)", "Gdyby NPU nie ruszyło"),
    CPU("cpu", "CPU", "Najwolniejszy, do porównań"),
}

/** Co kompozytor ma napisać bez generowania dźwięku. Odpowiada przyciskom wersji komputerowej. */
enum class Expand {
    /** Enhance Caption. */
    CAPTION,
    /** Enhance Lyrics. */
    LYRICS,
    /** Create Sample: cała piosenka z krótkiego opisu. */
    SONG,
}

data class Composition(
    val target: Expand, val caption: String, val lyrics: String, val keyscale: String, val language: String,
    val bpm: Int, val timesignature: String,
) {
    fun toBundle() = Bundle().apply {
        putString("target", target.name)
        putString("caption", caption)
        putString("lyrics", lyrics)
        putString("keyscale", keyscale)
        putString("language", language)
        putInt("bpm", bpm)
        putString("timesignature", timesignature)
    }

    companion object {
        fun from(b: Bundle) = Composition(
            Expand.valueOf(b.getString("target").orEmpty()), b.getString("caption").orEmpty(),
            b.getString("lyrics").orEmpty(), b.getString("keyscale").orEmpty(), b.getString("language").orEmpty(),
            b.getInt("bpm"), b.getString("timesignature").orEmpty(),
        )
    }
}

data class GenerationRequest(
    val caption: String,
    val lyrics: String,
    /** Pusty = wybierze model. */
    val language: String,
    val keyscale: String,
    val timesignature: String,
    val durationSeconds: Int,
    val bpm: Int,
    /** Ujemny = losowy. */
    val seed: Long,
    /** 0 = tyle, ile zaleca model. */
    val steps: Int,
    val sampling: LmSampling,
    /** Niepuste = gotowa kompozycja, kompozytor nie jest potrzebny. */
    val audioCodes: List<Int>,
    val backend: Backend,
    val composer: Composer,
    val synth: Synth,
    val keepLoaded: Boolean,
    /** null = generowanie utworu. */
    val expand: Expand? = null,
) {
    /** Zmiana któregokolwiek z tych ustawień wymaga nowego procesu silnika. */
    val config get() = "$backend/$composer/$synth/$keepLoaded"

    fun plan(warm: Boolean) = JobPlan(
        backend = backend, composer = composer, synth = synth,
        audioSeconds = if (audioCodes.isNotEmpty()) audioCodes.size / 5 else durationSeconds,
        steps = if (steps > 0) steps else synth.steps,
        composes = audioCodes.isEmpty(),
        fillsMetadata = bpm <= 0 || keyscale.isEmpty() || timesignature.isEmpty() || language.isEmpty(),
        textOnly = expand != null,
        lyricsLength = lyrics.length,
        warm = warm,
    )

    fun toBundle() = Bundle().apply {
        putString("caption", caption)
        putString("lyrics", lyrics)
        putString("language", language)
        putString("keyscale", keyscale)
        putString("timesignature", timesignature)
        putInt("duration", durationSeconds)
        putInt("bpm", bpm)
        putLong("seed", seed)
        putInt("steps", steps)
        putDouble("temperature", sampling.temperature)
        putDouble("topP", sampling.topP)
        putInt("topK", sampling.topK)
        putDouble("cfg", sampling.cfgScale)
        putIntArray("codes", audioCodes.toIntArray())
        putString("backend", backend.name)
        putString("composer", composer.name)
        putString("synth", synth.name)
        putBoolean("keep", keepLoaded)
        putString("expand", expand?.name)
    }

    companion object {
        const val INSTRUMENTAL = "[Instrumental]"

        fun from(b: Bundle) = GenerationRequest(
            caption = b.getString("caption").orEmpty(),
            lyrics = b.getString("lyrics").orEmpty(),
            language = b.getString("language").orEmpty(),
            keyscale = b.getString("keyscale").orEmpty(),
            timesignature = b.getString("timesignature").orEmpty(),
            durationSeconds = b.getInt("duration"),
            bpm = b.getInt("bpm"),
            seed = b.getLong("seed"),
            steps = b.getInt("steps"),
            sampling = LmSampling(b.getDouble("temperature"), b.getDouble("topP"), b.getInt("topK"), b.getDouble("cfg")),
            audioCodes = b.getIntArray("codes")?.toList().orEmpty(),
            backend = Backend.valueOf(b.getString("backend") ?: Backend.NPU.name),
            composer = Composer.valueOf(b.getString("composer") ?: Composer.MEDIUM.name),
            synth = Synth.valueOf(b.getString("synth") ?: Synth.TURBO.name),
            keepLoaded = b.getBoolean("keep"),
            expand = b.getString("expand")?.let(Expand::valueOf),
        )
    }
}

/** Komunikaty Messengera między procesem UI a procesem silnika. */
object Msg {
    const val REGISTER = 1
    const val START = 2
    const val CANCEL = 3

    const val PROGRESS = 10
    const val DONE = 11
    const val CANCELLED = 12
    const val FAILED = 13
    const val COMPOSED = 14
    const val HELLO = 15

    /** Każda wiadomość od silnika niesie PID jego procesu. */
    const val PID = "pid"
    const val KILLED = "killed"

    /**
     * Numer bieżącego wiązania UI z usługą: klient wysyła go w REGISTER, usługa odsyła w każdej
     * odpowiedzi. Spóźniona wiadomość z poprzedniego wiązania (np. HELLO starego procesu) ma inny
     * numer i klient ją ignoruje, zamiast nadpisać nią PID nowego procesu.
     */
    const val TOKEN = "token"
}

fun JobProgress.toBundle() = Bundle().apply {
    putIntArray("stages", IntArray(stages.size) { stages[it].stage.ordinal })
    putLongArray("stageElapsed", LongArray(stages.size) { stages[it].elapsedMs })
    putLongArray("stageRemaining", LongArray(stages.size) { stages[it].remainingMs })
    putBooleanArray("stageDone", BooleanArray(stages.size) { stages[it].done })
    putLong("elapsed", elapsedMs)
    putLong("remaining", remainingMs)
    putFloat("fraction", fraction)
}

fun jobProgressFrom(b: Bundle): JobProgress? {
    val stages = b.getIntArray("stages") ?: return null
    val elapsed = b.getLongArray("stageElapsed") ?: return null
    val remaining = b.getLongArray("stageRemaining") ?: return null
    val done = b.getBooleanArray("stageDone") ?: return null
    return JobProgress(
        stages.indices.map { StageProgress(Stage.entries[stages[it]], elapsed[it], remaining[it], done[it]) },
        b.getLong("elapsed"), b.getLong("remaining"), b.getFloat("fraction"),
    )
}
