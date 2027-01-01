package pl.malcerz.acestep.engine

import android.os.Bundle

enum class Backend(val id: String, val label: String, val note: String) {
    NPU("hexagon", "NPU (Hexagon)", "Najszybszy, zalecany"),
    GPU("opencl", "GPU (Adreno)", "Gdyby NPU nie ruszyło"),
    CPU("cpu", "CPU", "Najwolniejszy, do porównań"),
}

data class GenerationRequest(
    val caption: String,
    /** Puste w trybie prostym: tekst pisze wtedy model językowy. */
    val lyrics: String,
    val language: String,
    val keyscale: String,
    val durationSeconds: Int,
    val bpm: Int,
    /** Ujemny = losowy. */
    val seed: Long,
    val simpleMode: Boolean,
    val backend: Backend,
    val largeLm: Boolean,
    val xlDit: Boolean,
    val keepLoaded: Boolean,
) {
    fun toBundle() = Bundle().apply {
        putString("caption", caption)
        putString("lyrics", lyrics)
        putString("language", language)
        putString("keyscale", keyscale)
        putInt("duration", durationSeconds)
        putInt("bpm", bpm)
        putLong("seed", seed)
        putBoolean("simple", simpleMode)
        putString("backend", backend.name)
        putBoolean("largeLm", largeLm)
        putBoolean("xlDit", xlDit)
        putBoolean("keep", keepLoaded)
    }

    companion object {
        const val INSTRUMENTAL = "[Instrumental]"

        fun from(b: Bundle) = GenerationRequest(
            caption = b.getString("caption").orEmpty(),
            lyrics = b.getString("lyrics").orEmpty(),
            language = b.getString("language").orEmpty(),
            keyscale = b.getString("keyscale").orEmpty(),
            durationSeconds = b.getInt("duration"),
            bpm = b.getInt("bpm"),
            seed = b.getLong("seed"),
            simpleMode = b.getBoolean("simple"),
            backend = Backend.valueOf(b.getString("backend") ?: Backend.NPU.name),
            largeLm = b.getBoolean("largeLm"),
            xlDit = b.getBoolean("xlDit"),
            keepLoaded = b.getBoolean("keep"),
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
}
