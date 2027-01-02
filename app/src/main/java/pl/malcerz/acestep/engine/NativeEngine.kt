package pl.malcerz.acestep.engine

/** Wołane tylko w procesie ":engine". Napisy jako UTF-8, patrz native/acestep_jni.cpp. */
object NativeEngine {
    interface Listener {
        fun onProgress(stage: String, step: Int, total: Int)
    }

    init {
        System.loadLibrary("acestep_jni")
    }

    external fun redirectLogs(path: ByteArray)

    external fun create(
        textEnc: ByteArray, lm: ByteArray, dit: ByteArray, vae: ByteArray,
        backendsDir: ByteArray, backend: ByteArray, threads: Int,
    ): Long

    /** Dla handle = 0 zwraca pustą tablicę, a [cancel] nic nie robi; nie ma wtedy czego dereferencjonować. */
    external fun backendName(handle: Long): ByteArray
    external fun cancel(handle: Long)

    /**
     * Zwraca [opis, tekst, tonacja, język, "bpm|metrum"] albo null. Null znaczy anulowanie albo
     * brak wyniku bez wyjątku; wywołujący rozróżnia to własną flagą anulowania i brak wyniku bez
     * anulowania zgłasza jako błąd, nie jako ciche przerwanie.
     */
    external fun compose(
        handle: Long, caption: ByteArray, lyrics: ByteArray, language: ByteArray, keyscale: ByteArray,
        timesignature: ByteArray, duration: Float, bpm: Int, seed: Long, temperature: Float, topP: Float, topK: Int,
        fromQuery: Boolean, listener: Listener,
    ): Array<ByteArray>?

    /**
     * Zwraca [opis, tekst, tonacja, język, "bpm|metrum|seed|sekundy", kody] albo null. Jak przy
     * [compose]: null po anulowaniu albo przy pustym wyniku (np. pusty PCM), a rozróżnia to
     * wywołujący własną flagą anulowania.
     */
    external fun generate(
        handle: Long, caption: ByteArray, lyrics: ByteArray, language: ByteArray, keyscale: ByteArray,
        timesignature: ByteArray, codes: IntArray, duration: Float, bpm: Int, seed: Long, steps: Int,
        temperature: Float, topP: Float, topK: Int, cfgScale: Float, outPath: ByteArray, listener: Listener,
    ): Array<ByteArray>?
}
